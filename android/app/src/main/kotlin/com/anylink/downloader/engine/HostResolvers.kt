package com.anylink.downloader.engine

import android.content.Context
import android.util.Base64
import android.webkit.MimeTypeMap
import com.anylink.downloader.model.DownloadMode
import com.anylink.downloader.model.PlaylistEntry
import com.anylink.downloader.model.ProbeFormat
import com.anylink.downloader.model.ProbeResult
import com.anylink.downloader.scanner.InstagramWebResolver
import com.anylink.downloader.scanner.TeraBoxWebResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object HostResolvers {
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val ALT_USER_AGENT =
        "Mozilla/5.0 (compatible; AnyLink/2.0; +https://anylink.local)"

    class MemoryCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val list = store.getOrPut(url.host) { mutableListOf() }
            synchronized(list) {
                for (c in cookies) {
                    list.removeAll { it.name == c.name }
                    list.add(c)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            return store[url.host]?.toList() ?: emptyList()
        }

        fun cookieValue(name: String): String? {
            for ((_, list) in store) {
                val hit = list.firstOrNull { it.name.equals(name, ignoreCase = true) }
                if (hit != null && hit.value.isNotBlank()) return hit.value
            }
            return null
        }

        fun cookieHeaderFor(urlStr: String, extraNdus: String = ""): String {
            val merged = linkedMapOf<String, String>()
            for ((_, list) in store) {
                for (c in list) merged[c.name] = c.value
            }
            if (extraNdus.isNotBlank()) {
                merged["ndus"] = extraNdus
            }
            return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }
    }

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return runCatching {
                Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
            }.getOrElse { Dns.SYSTEM.lookup(hostname) }
        }
    }

    // Cookie-persistent OkHttpClient shared across ExoPlayer inline streaming & resolvers
    val streamingCookieJar = MemoryCookieJar()

    val httpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(ipv4FirstDns)
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .cookieJar(streamingCookieJar)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    internal val fastHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Dedicated HTTP/1.1 parallel-socket client for Turbo Range & HLS segment downloads.
     * Avoids HTTP/2 single-socket multiplexing bottlenecks on Cloudflare and file-host CDNs.
     */
    val turboHttpClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 96
            maxRequestsPerHost = 48
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(ipv4FirstDns)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(48, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    enum class StreamKind { HLS, DASH, MEDIA, HTML, DEAD }

    data class StreamInspection(
        val kind: StreamKind,
        val finalUrl: String,
        val contentType: String = "",
        val httpCode: Int = 0,
    )

    internal fun withOriginIfNeeded(
        headers: Map<String, String>,
        refererFallback: String? = null,
    ): Map<String, String> {
        val out = linkedMapOf<String, String>()
        headers.forEach { (k, v) -> if (v.isNotBlank()) out[k] = v }
        if (out.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            out["User-Agent"] = USER_AGENT
        }
        val ref = out.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            ?: refererFallback?.takeIf { it.startsWith("http") }?.also { out["Referer"] = it }
        if (!ref.isNullOrBlank() && out.keys.none { it.equals("Origin", ignoreCase = true) }) {
            ref.toHttpUrlOrNull()?.let { u ->
                val defaultPort = (u.scheme == "https" && u.port == 443) || (u.scheme == "http" && u.port == 80)
                val origin = if (defaultPort) "${u.scheme}://${u.host}" else "${u.scheme}://${u.host}:${u.port}"
                out["Origin"] = origin
            }
        }
        return out
    }

    internal fun classifyStreamPayload(
        url: String,
        contentType: String?,
        sampleBytes: ByteArray,
    ): StreamKind {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val lowerUrl = url.lowercase()
        val textHead = if (sampleBytes.isNotEmpty()) {
            sampleBytes.decodeToString(
                startIndex = 0,
                endIndex = minOf(sampleBytes.size, 512),
                throwOnInvalidSequence = false,
            ).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        } else {
            ""
        }
        val textLower = textHead.lowercase()

        // Content magic always wins over misleading CDN extensions/headers
        if (textHead.startsWith("#EXTM3U", ignoreCase = true) ||
            ("#EXT-X-" in textHead && "TARGETDURATION" in textHead)
        ) {
            return StreamKind.HLS
        }
        if (textLower.startsWith("<mpd") || (textLower.startsWith("<?xml") && "<mpd" in textLower) || "urn:mpeg:dash:schema:mpd" in textLower) {
            return StreamKind.DASH
        }
        if (textLower.startsWith("<!doctype html") || textLower.startsWith("<html") ||
            textLower.startsWith("<head") || textLower.startsWith("<body") ||
            textLower.startsWith("<script") || ("<html" in textLower && "</html>" in textLower)
        ) {
            return StreamKind.HTML
        }

        if ("mpegurl" in mime) return StreamKind.HLS
        if ("dash+xml" in mime) return StreamKind.DASH
        if (mime == "text/html" || mime == "application/xhtml+xml") return StreamKind.HTML

        // Binary container signatures
        if (sampleBytes.size >= 8 &&
            sampleBytes[4] == 'f'.code.toByte() && sampleBytes[5] == 't'.code.toByte() &&
            sampleBytes[6] == 'y'.code.toByte() && sampleBytes[7] == 'p'.code.toByte()
        ) {
            return StreamKind.MEDIA
        }
        if (sampleBytes.size >= 4 &&
            sampleBytes[0] == 0x1A.toByte() && sampleBytes[1] == 0x45.toByte() &&
            sampleBytes[2] == 0xDF.toByte() && sampleBytes[3] == 0xA3.toByte()
        ) {
            return StreamKind.MEDIA // MKV / WebM (EBML)
        }
        if (sampleBytes.size >= 3 &&
            sampleBytes[0] == 'F'.code.toByte() && sampleBytes[1] == 'L'.code.toByte() &&
            sampleBytes[2] == 'V'.code.toByte()
        ) {
            return StreamKind.MEDIA
        }
        if (sampleBytes.size >= 3 &&
            sampleBytes[0] == 'I'.code.toByte() && sampleBytes[1] == 'D'.code.toByte() &&
            sampleBytes[2] == '3'.code.toByte()
        ) {
            return StreamKind.MEDIA
        }
        if (sampleBytes.size >= 189 && sampleBytes[0] == 0x47.toByte() && sampleBytes[188] == 0x47.toByte()) {
            return StreamKind.MEDIA // MPEG-TS
        }
        if (mime.startsWith("video/") || mime.startsWith("audio/")) {
            return StreamKind.MEDIA
        }

        // Fall back to explicit manifest extension only when body wasn't HTML/JSON
        val pathLower = lowerUrl.substringBefore('?').substringBefore('#')
        if (pathLower.endsWith(".m3u8") || "type=m3u8" in lowerUrl || "mime=m3u8" in lowerUrl) {
            return StreamKind.HLS
        }
        if (pathLower.endsWith(".mpd")) {
            return StreamKind.DASH
        }
        if (textHead.startsWith("{") && ("error" in textLower || "message" in textLower || "status" in textLower)) {
            return StreamKind.HTML
        }
        return StreamKind.MEDIA
    }

    fun inspectStreamUrl(rawUrl: String, headers: Map<String, String> = emptyMap()): StreamInspection {
        val hdrs = withOriginIfNeeded(headers)
        return runCatching {
            val reqB = Request.Builder()
                .url(rawUrl)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-1023")
            hdrs.forEach { (k, v) -> if (v.isNotBlank()) reqB.header(k, v) }
            fastHttpClient.newCall(reqB.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val ct = resp.header("Content-Type").orEmpty()
                if (resp.code >= 400 && resp.code != 416) {
                    return@use StreamInspection(StreamKind.DEAD, finalUrl, ct, resp.code)
                }
                val buf = ByteArray(1024)
                var readTotal = 0
                val inp = resp.body?.byteStream()
                if (inp != null) {
                    while (readTotal < buf.size) {
                        val n = inp.read(buf, readTotal, buf.size - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                }
                val sample = if (readTotal == buf.size) buf else buf.copyOf(readTotal)
                val kind = classifyStreamPayload(finalUrl, ct, sample)
                StreamInspection(kind, finalUrl, ct, resp.code)
            }
        }.getOrElse {
            StreamInspection(StreamKind.DEAD, rawUrl, "", 0)
        }
    }

    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val invalidFileChars = Regex("""[<>:"/\\|?*\x00-\x1F]""")
    private val mediaAndArchiveExts = setOf(
        "mp4", "mkv", "webm", "mov", "avi", "m4v", "ts",
        "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz",
        "apk", "pdf", "iso", "exe", "msi", "dmg", "epub", "doc", "docx",
        "bin",
    )
    private val allDirectExts = mediaAndArchiveExts + setOf("jpg", "jpeg", "png", "webp", "gif")

    private val teraboxHosts = listOf(
        "terabox.com", "1024terabox.com", "1024-terabox.com", "1024tera.com", "1024tera.co",
        "dm.1024tera.com", "teraboxapp.com", "terabox.app", "terabox.fun", "terabox.club",
        "terabox1.com", "terabox1024.com", "1024terabox.app", "freeterabox.com", "mirrobox.com",
        "nephobox.com", "gibibox.com", "4funbox.com", "4funbox.co", "teraboxlink.com",
        "terasharelink.com", "terasharefile.com", "terafileshare.com", "teraboxshare.com",
        "teraboxsharefile.com", "teraboxfileshare.com", "teraboxurl.com", "teraboxurl1.com",
        "terashare.app", "terashare.me", "momerybox.com", "tibibox.com", "dubox.com",
    )

    private val teraboxMirrors = listOf(
        "https://dm.1024tera.com",
        "https://www.1024terabox.com",
        "https://www.terabox.app",
        "https://dm.terabox.app",
        "https://www.1024tera.com",
    )

    const val TERABOX_DOWNLOAD_UA = "netdisk;P2SP;3.0.10.22;netdisk"

    fun sanitizeFilename(name: String, fallback: String = "download"): String {
        val cleaned = invalidFileChars.replace(name, "_").replace(Regex("\\s+"), " ").trim().trim('.')
        if (cleaned.isEmpty()) return fallback
        val dotIdx = cleaned.lastIndexOf('.')
        return if (dotIdx > 0) {
            val stem = cleaned.substring(0, dotIdx).take(120).trimEnd()
            val ext = cleaned.substring(dotIdx)
            "$stem$ext"
        } else {
            cleaned.take(120)
        }
    }

    internal fun isPixeldrainHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "pixeldrain.com" || h.endsWith(".pixeldrain.com") ||
            h == "pixeldrain.dev" || h.endsWith(".pixeldrain.dev") ||
            h == "pixeldrain.net" || h.endsWith(".pixeldrain.net")
    }

    fun rewriteShareUrl(rawUrl: String): String {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return rawUrl.trim()
        val host = parsed.host.lowercase()
        val path = parsed.encodedPath

        if ("dropbox.com" in host) {
            return parsed.newBuilder().setQueryParameter("dl", "1").build().toString()
        }
        if (isPixeldrainHost(host)) {
            val m = Regex("""^/u/([A-Za-z0-9_-]+)""").find(path)
            if (m != null) {
                return "${parsed.scheme}://${parsed.host}/api/file/${m.groupValues[1]}?download"
            }
        }
        if ("drive.google.com" in host && "/uc" !in path) {
            val id = Regex("""^/file/d/([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)
                ?: parsed.queryParameter("id")
            if (!id.isNullOrBlank()) {
                return "https://drive.google.com/uc?export=download&id=$id"
            }
        }
        if (host == "github.com" && "/blob/" in path) {
            return parsed.newBuilder().setQueryParameter("raw", "1").build().toString()
        }
        if ("onedrive.live.com" in host && "/download" !in path) {
            return parsed.newBuilder().setQueryParameter("download", "1").build().toString()
        }
        if (host == "tmpfiles.org" && !path.startsWith("/dl/")) {
            val m = Regex("""^/(\d+/[^/?#]+)""").find(path)
            if (m != null) {
                return "https://tmpfiles.org/dl/${m.groupValues[1]}"
            }
        }
        return rawUrl.trim()
    }

    fun extractFilenameFromHeaders(url: String, contentDisposition: String?, contentType: String?): String {
        if (!contentDisposition.isNullOrBlank()) {
            val starMatch = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;\r\n]+)""")
                .find(contentDisposition)
            val starRaw = starMatch?.groupValues?.getOrNull(1)?.trim()?.trim('"', '\'')
            if (!starRaw.isNullOrBlank()) {
                val decoded = runCatching { URLDecoder.decode(starRaw, "UTF-8") }.getOrDefault(starRaw)
                val base = decoded.substringAfterLast('/').substringAfterLast('\\')
                if (base.isNotBlank()) return sanitizeFilename(base)
            }
            val plainMatch = Regex("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\r\n]+)""")
                .find(contentDisposition)
            val plainRaw = (plainMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: plainMatch?.groupValues?.getOrNull(2))?.trim()
            if (!plainRaw.isNullOrBlank()) {
                val decoded = runCatching { URLDecoder.decode(plainRaw, "UTF-8") }.getOrDefault(plainRaw)
                val base = decoded.substringAfterLast('/').substringAfterLast('\\')
                if (base.isNotBlank()) return sanitizeFilename(base)
            }
        }

        val cleanPath = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val pathName = cleanPath.substringAfterLast('/', "")
        val decodedPath = runCatching { URLDecoder.decode(pathName, "UTF-8") }.getOrDefault(pathName)
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (decodedPath.isNotBlank() && decodedPath.contains('.')) {
            return sanitizeFilename(decodedPath)
        }
        val ext = runCatching { MimeTypeMap.getSingleton()?.getExtensionFromMimeType(mime) }.getOrNull()
            ?: when (mime) {
                "video/mp4" -> "mp4"
                "video/webm" -> "webm"
                "video/x-matroska" -> "mkv"
                "audio/mpeg" -> "mp3"
                "audio/mp4" -> "m4a"
                "application/zip" -> "zip"
                "application/pdf" -> "pdf"
                else -> null
            }
        val stem = decodedPath.takeIf { it.isNotBlank() } ?: "download"
        return if (!ext.isNullOrBlank()) sanitizeFilename("$stem.$ext") else sanitizeFilename(stem)
    }

    fun isDirectFileCandidate(url: String, contentType: String?, contentDisposition: String?): Boolean {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (!contentDisposition.isNullOrBlank() && contentDisposition.contains("attachment", ignoreCase = true)) {
            return true
        }
        if (mime.isNotEmpty() && !mime.contains("html") && !mime.contains("text/plain") &&
            !mime.contains("mpegurl") && !mime.contains("dash+xml")
        ) {
            if (mime.startsWith("video/") || mime.startsWith("audio/") || mime.startsWith("image/") ||
                mime.startsWith("application/octet-stream") || mime.contains("zip") || mime.contains("pdf") ||
                mime.contains("android.package-archive") || mime.contains("rar") || mime.contains("7z") ||
                mime.contains("x-msdownload") || mime.contains("epub")
            ) {
                return true
            }
        }
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return ext in allDirectExts && mime !in setOf("text/html", "application/xhtml+xml")
    }

    fun isTeraBoxUrl(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return teraboxHosts.any { d -> host == d || host.endsWith(".$d") }
    }

    suspend fun probeSpecialHost(
        url: String,
        teraboxNdus: String = "",
        context: Context? = null,
    ): ProbeResult? = withContext(Dispatchers.IO) {
        val normalized = rewriteShareUrl(url)
        val parsed = normalized.toHttpUrlOrNull()
        val host = parsed?.host?.lowercase().orEmpty()
        val lower = normalized.lowercase()
        when {
            MegaEngine.isMegaUrl(normalized) -> MegaEngine.resolveMega(normalized)
            isTeraBoxUrl(normalized) -> resolveTeraBox(normalized, teraboxNdus, context)
            isXTwitterUrl(normalized) -> resolveXTwitter(normalized)
            "pinterest." in host || "pin.it" in host || "pinimg.com" in host -> resolvePinterest(normalized)
            "vimeo.com" in host -> resolveVimeoFast(normalized)
            "dailymotion.com" in host || "dai.ly" in host -> resolveDailymotionFast(normalized)
            "mediafire.com" in host || "mfire.cc" in host -> resolveMediaFire(normalized)
            "gofile.io/d/" in lower -> resolveGoFile(normalized)
            "yadi.sk" in host || "disk.yandex." in host || "cloud-api.yandex.net/v1/disk/public/resources/download" in lower -> resolveYandexDisk(normalized)
            "we.tl" in host || "wetransfer.com" in host -> resolveWeTransfer(normalized)
            "swisstransfer.com" in host -> resolveSwissTransfer(normalized)
            isPixeldrainHost(host) && ("/l/" in lower || "/u/" in lower || "/api/file/" in lower) -> resolvePixeldrain(normalized)
            "workupload.com/file/" in lower -> resolveWorkupload(normalized)
            "filebin.net/" in lower -> resolveFilebin(normalized)
            "upload.ee/files/" in lower -> resolveUploadEe(normalized)
            "fileditch" in host -> resolveFileditch(normalized)
            "vikingfile.com" in host -> resolveVikingFile(normalized)
            "akirabox.com" in host -> resolveAkiraBox(normalized)
            "bunkr." in host || "bunkrr." in host -> resolveBunkr(normalized)
            "cyberdrop." in host -> resolveCyberdrop(normalized)
            "qiwi.gg/file/" in lower -> resolveQiwi(normalized)
            "send.cm/" in lower || "send.now/" in lower -> resolveSendCm(normalized)
            "sendspace.com/file/" in lower -> resolveSendspace(normalized)
            "streamtape." in host || "stape.fun" in host -> resolveStreamtape(normalized)
            "mixdrop." in host || "mdbekjwqa.pw" in host || "m1xdrop." in host || "mdfx9dc8n." in host -> resolveMixDrop(normalized)
            "voe.sx" in host || "voe-network." in host || "voeunblock." in host || "launchreliantcleaverriver." in host -> resolveVoe(normalized)
            "1fichier.com/" in lower -> resolveOneFichier(normalized)
            "buzzheavier.com/" in lower || "bzzhr.co/" in lower || "fuckingfast.co/" in lower -> resolveBuzzheavier(normalized)
            "krakenfiles.com/view/" in lower -> resolveKrakenfiles(normalized)
            else -> null
        }
    }

    fun isXTwitterUrl(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return listOf(
            "x.com", "twitter.com", "mobile.twitter.com",
            "fxtwitter.com", "vxtwitter.com", "fixupx.com", "twittpr.com", "t.co",
        ).any { d -> host == d || host.endsWith(".$d") }
    }

    internal fun parseFxTwitterJson(rawJson: String, sourceUrl: String): ProbeResult? {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val tweet = root["tweet"]?.jsonObject ?: return null
        val authorHandle = tweet["author"]?.jsonObject?.get("screen_name")?.jsonPrimitive?.contentOrNull.orEmpty()
        val rawText = tweet["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            .replace(Regex("""https?://t\.co/\S+"""), "")
            .trim()
        val titleStem = sanitizeFilename(
            rawText.takeIf { it.isNotBlank() }?.take(60)
                ?: if (authorHandle.isNotBlank()) "x_${authorHandle}_${tweet["id"]?.jsonPrimitive?.contentOrNull ?: ""}" else "x_video",
            "x_video",
        )
        val media = tweet["media"]?.jsonObject ?: return null
        val allItems = media["all"]?.jsonArray.orEmpty().mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        val videos = media["videos"]?.jsonArray.orEmpty().mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        val photos = media["photos"]?.jsonArray.orEmpty().mapNotNull { runCatching { it.jsonObject }.getOrNull() }

        val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://x.com/")
        fun pickBestMp4AndVariants(vObj: JsonObject): Triple<String?, List<ProbeFormat>, String?> {
            val mp4List = mutableListOf<Triple<Int, String, ProbeFormat>>()
            var m3u8Url: String? = null
            val variants = vObj["variants"]?.jsonArray.orEmpty().ifEmpty { vObj["formats"]?.jsonArray.orEmpty() }
            for (vEl in variants) {
                val vo = runCatching { vEl.jsonObject }.getOrNull() ?: continue
                val u = vo["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") } ?: continue
                val ct = vo["content_type"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val container = vo["container"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                if ("m3u8" in container || "mpegurl" in ct || ".m3u8" in u.lowercase()) {
                    if (m3u8Url == null) m3u8Url = u
                    continue
                }
                if (container == "mp4" || "mp4" in ct || ".mp4" in u.lowercase()) {
                    val br = vo["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
                    val resMatch = Regex("""/(\d+)x(\d+)/""").find(u)
                    val h = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    val label = if (h != null) "${h}p" else if (br > 0) "${(br / 1000)}k" else "MP4"
                    mp4List.add(
                        Triple(
                            br,
                            u,
                            ProbeFormat(formatId = u, label = label, ext = "mp4", height = h),
                        )
                    )
                }
            }
            val directTop = vObj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
            val sortedMp4s = mp4List.sortedByDescending { it.first }.distinctBy { it.second }
            val bestMp4 = sortedMp4s.firstOrNull()?.second ?: directTop
            val formats = sortedMp4s.map { it.third }
            return Triple(bestMp4, formats, m3u8Url)
        }

        val mediaCandidates = allItems.ifEmpty { videos + photos }
        if (mediaCandidates.size > 1) {
            val entries = mediaCandidates.mapIndexedNotNull { idx, item ->
                val type = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val isVid = type == "video" || type == "gif" || item["variants"] != null || item["formats"] != null
                if (isVid) {
                    val (bestMp4, _, m3u8) = pickBestMp4AndVariants(item)
                    val u = bestMp4 ?: m3u8 ?: return@mapIndexedNotNull null
                    val isDirect = bestMp4 != null
                    PlaylistEntry(
                        id = item["id"]?.jsonPrimitive?.contentOrNull ?: "vid_$idx",
                        title = "${titleStem}_${idx + 1}.mp4",
                        url = u,
                        duration = item["duration"]?.jsonPrimitive?.doubleOrNull,
                        thumbnail = item["thumbnail_url"]?.jsonPrimitive?.contentOrNull,
                        alternateStreamUrl = m3u8,
                        requestHeaders = headers,
                        isDirect = isDirect,
                    )
                } else {
                    val imgUrl = item["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") } ?: return@mapIndexedNotNull null
                    val ext = imgUrl.substringBefore('?').substringAfterLast('.', "jpg")
                    PlaylistEntry(
                        id = item["id"]?.jsonPrimitive?.contentOrNull ?: "img_$idx",
                        title = "${titleStem}_${idx + 1}.$ext",
                        url = imgUrl,
                        thumbnail = imgUrl,
                        requestHeaders = headers,
                        isDirect = true,
                    )
                }
            }
            if (entries.isNotEmpty()) {
                val first = entries.first()
                return ProbeResult(
                    kind = if (first.isDirect) "direct" else "video",
                    url = first.url,
                    sourceUrl = sourceUrl,
                    title = "$titleStem (${entries.size} files)",
                    filename = first.title,
                    thumbnail = first.thumbnail,
                    extractor = "x",
                    isPlaylist = true,
                    playlistEntries = entries,
                    supportsResume = first.isDirect,
                    directUrl = if (first.isDirect) first.url else null,
                    alternateStreamUrl = first.alternateStreamUrl,
                    requestHeaders = headers,
                )
            }
        }

        val singleVid = videos.firstOrNull() ?: allItems.firstOrNull {
            val t = it["type"]?.jsonPrimitive?.contentOrNull?.lowercase()
            t == "video" || t == "gif" || it["variants"] != null
        }
        if (singleVid != null) {
            val (bestMp4, formats, m3u8Url) = pickBestMp4AndVariants(singleVid)
            val playUrl = bestMp4 ?: m3u8Url ?: return null
            val isDirect = bestMp4 != null
            return ProbeResult(
                kind = if (isDirect) "direct" else "video",
                url = playUrl,
                sourceUrl = sourceUrl,
                title = titleStem,
                filename = "$titleStem.mp4",
                duration = singleVid["duration"]?.jsonPrimitive?.doubleOrNull,
                thumbnail = singleVid["thumbnail_url"]?.jsonPrimitive?.contentOrNull,
                extractor = "x",
                formats = formats,
                supportsResume = isDirect,
                directUrl = bestMp4,
                alternateStreamUrl = m3u8Url,
                requestHeaders = headers,
            )
        }

        val singlePhoto = photos.firstOrNull() ?: allItems.firstOrNull {
            it["type"]?.jsonPrimitive?.contentOrNull?.equals("photo", ignoreCase = true) == true
        }
        val photoUrl = singlePhoto?.get("url")?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
        if (photoUrl != null) {
            val ext = photoUrl.substringBefore('?').substringAfterLast('.', "jpg")
            return ProbeResult(
                kind = "direct",
                url = photoUrl,
                sourceUrl = sourceUrl,
                title = titleStem,
                filename = "$titleStem.$ext",
                thumbnail = photoUrl,
                extractor = "x",
                supportsResume = true,
                directUrl = photoUrl,
                requestHeaders = headers,
            )
        }
        return null
    }

    private fun resolveXTwitter(rawUrl: String): ProbeResult? {
        var workingUrl = rawUrl
        val host = workingUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        if (host == "t.co" || host.endsWith(".t.co")) {
            runCatching {
                httpClient.newCall(Request.Builder().url(workingUrl).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
                    workingUrl = resp.request.url.toString()
                }
            }
        }
        val statusId = Regex("""/(?:status|statuses)/(\d+)""").find(workingUrl)?.groupValues?.getOrNull(1)
            ?: return null

        val apiUrls = listOf(
            "https://api.fxtwitter.com/i/status/$statusId",
            "https://api.vxtwitter.com/i/status/$statusId",
        )
        for (apiUrl in apiUrls) {
            val body = runCatching {
                fastHttpClient.newCall(
                    Request.Builder()
                        .url(apiUrl)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json")
                        .build()
                ).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            if (body.isNotBlank()) {
                parseFxTwitterJson(body, rawUrl)?.let { return it }
            }
        }
        return null
    }

    private fun resolveVimeoFast(url: String): ProbeResult? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath
        val match = Regex("""/(?:video/)?(\d{5,})(?:/([A-Za-z0-9]{6,}))?""").find(path) ?: return null
        val vid = match.groupValues[1]
        val hashParam = match.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
            ?: parsed.queryParameter("h")?.takeIf { it.isNotBlank() }
        val configUrl = if (hashParam != null) {
            "https://player.vimeo.com/video/$vid/config?h=$hashParam"
        } else {
            "https://player.vimeo.com/video/$vid/config"
        }
        return runCatching {
            val req = Request.Builder()
                .url(configUrl)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://vimeo.com/")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val cfg = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val title = sanitizeFilename(
                    cfg["video"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull ?: "vimeo_$vid"
                )
                val files = cfg["request"]?.jsonObject?.get("files")?.jsonObject
                val progList = files?.get("progressive")?.jsonArray.orEmpty()
                    .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                    .sortedByDescending { it["height"]?.jsonPrimitive?.intOrNull ?: 0 }
                val bestProg = progList.firstOrNull()
                val progUrl = bestProg?.get("url")?.jsonPrimitive?.contentOrNull
                if (!progUrl.isNullOrBlank()) {
                    val formats = progList.mapNotNull { f ->
                        val u = f["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val h = f["height"]?.jsonPrimitive?.intOrNull
                        ProbeFormat(formatId = u, label = h?.let { "${it}p" } ?: "MP4", ext = "mp4", height = h)
                    }
                    return@use ProbeResult(
                        kind = "direct",
                        url = progUrl,
                        sourceUrl = url,
                        title = title,
                        filename = "$title.mp4",
                        extractor = "vimeo",
                        formats = formats,
                        supportsResume = true,
                        directUrl = progUrl,
                        requestHeaders = mapOf("Referer" to "https://player.vimeo.com/", "User-Agent" to USER_AGENT),
                    )
                }
                val cdns = files?.get("hls")?.jsonObject?.get("cdns")?.jsonObject
                val hlsUrl = cdns?.values?.firstNotNullOfOrNull {
                    runCatching { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                }
                if (!hlsUrl.isNullOrBlank()) {
                    ProbeResult(
                        kind = "video",
                        url = hlsUrl,
                        sourceUrl = url,
                        title = title,
                        filename = "$title.mp4",
                        extractor = "vimeo",
                        supportsResume = true,
                        requestHeaders = mapOf("Referer" to "https://player.vimeo.com/", "User-Agent" to USER_AGENT),
                    )
                } else null
            }
        }.getOrNull()
    }

    private fun resolveDailymotionFast(url: String): ProbeResult? {
        var dmUrl = url
        val host = url.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        if ("dai.ly" in host) {
            runCatching {
                httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use {
                    dmUrl = it.request.url.toString()
                }
            }
        }
        val vid = Regex("""(?:/video/|dai\.ly/)([A-Za-z0-9]+)""").find(dmUrl)?.groupValues?.getOrNull(1) ?: return null
        return runCatching {
            val req = Request.Builder()
                .url("https://www.dailymotion.com/player/metadata/video/$vid")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.dailymotion.com/")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val md = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val title = sanitizeFilename(md["title"]?.jsonPrimitive?.contentOrNull ?: "dailymotion_$vid")
                val quals = md["qualities"]?.jsonObject
                for (qk in listOf("1080", "720", "480", "380", "auto")) {
                    val u = quals?.get(qk)?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    if (!u.isNullOrBlank()) {
                        return@use ProbeResult(
                            kind = "video",
                            url = u,
                            sourceUrl = url,
                            title = title,
                            filename = "$title.mp4",
                            extractor = "dailymotion",
                            supportsResume = true,
                            requestHeaders = mapOf("Referer" to "https://www.dailymotion.com/", "User-Agent" to USER_AGENT),
                        )
                    }
                }
                null
            }
        }.getOrNull()
    }

    internal fun extractPinterestItemsFromPinData(
        data: JsonObject,
        pageUrl: String,
    ): Pair<String, List<PlaylistEntry>> {
        val rawTitle = data["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: data["grid_title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: data["seo_title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: data["description"]?.jsonPrimitive?.contentOrNull?.take(80)?.takeIf { it.isNotBlank() }
            ?: "pinterest_${data["id"]?.jsonPrimitive?.contentOrNull ?: "pin"}"
        val cleanTitle = sanitizeFilename(rawTitle, "pinterest_pin")
        val headers = mapOf("Referer" to pageUrl, "User-Agent" to USER_AGENT)

        fun pickVideo(videoListObj: JsonObject?): Triple<String, Boolean, Double?>? {
            if (videoListObj == null || videoListObj.isEmpty()) return null
            val mp4s = mutableListOf<Triple<Int, String, Double?>>()
            val hlsList = mutableListOf<Triple<Int, String, Double?>>()
            for ((k, vElem) in videoListObj) {
                val vo = runCatching { vElem.jsonObject }.getOrNull() ?: continue
                val vu = vo["url"]?.jsonPrimitive?.contentOrNull?.trim() ?: continue
                if (!vu.startsWith("http")) continue
                val w = vo["width"]?.jsonPrimitive?.intOrNull ?: 0
                val h = vo["height"]?.jsonPrimitive?.intOrNull ?: 0
                val keyRes = Regex("""(\d{3,4})""").find(k)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val score = maxOf(w, h, keyRes)
                val durRaw = vo["duration"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val dur = if (durRaw != null && durRaw > 1000.0) durRaw / 1000.0 else durRaw
                if (".m3u8" in vu.lowercase() || "hls" in k.lowercase()) {
                    hlsList.add(Triple(score, vu, dur))
                } else {
                    mp4s.add(Triple(score, vu, dur))
                }
            }
            mp4s.maxByOrNull { it.first }?.let { return Triple(it.second, false, it.third) }
            hlsList.maxByOrNull { it.first }?.let { return Triple(it.second, true, it.third) }
            return null
        }

        fun pickImage(imgMap: JsonObject?): String? {
            if (imgMap == null || imgMap.isEmpty()) return null
            for (k in listOf("orig", "1200x", "736x", "564x", "474x")) {
                val u = runCatching { imgMap[k]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull }.getOrNull()
                if (!u.isNullOrBlank()) return u
            }
            return imgMap.values.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                .maxByOrNull { (it["width"]?.jsonPrimitive?.intOrNull ?: 0) * (it["height"]?.jsonPrimitive?.intOrNull ?: 0) }
                ?.get("url")?.jsonPrimitive?.contentOrNull
        }

        // 1. Standard video pin
        val topVid = pickVideo(runCatching { data["videos"]?.jsonObject?.get("video_list")?.jsonObject }.getOrNull())
        if (topVid != null) {
            return cleanTitle to listOf(
                PlaylistEntry(
                    id = data["id"]?.jsonPrimitive?.contentOrNull ?: "pin_vid",
                    title = cleanTitle,
                    url = topVid.first,
                    duration = topVid.third,
                    requestHeaders = headers,
                    isDirect = !topVid.second,
                )
            )
        }

        // 2. Story / Idea Pins
        val out = mutableListOf<PlaylistEntry>()
        val pages = runCatching { data["story_pin_data"]?.jsonObject?.get("pages")?.jsonArray }.getOrNull().orEmpty()
        pages.forEachIndexed { pIdx, pElem ->
            val pObj = runCatching { pElem.jsonObject }.getOrNull() ?: return@forEachIndexed
            val blocks = runCatching { pObj["blocks"]?.jsonArray }.getOrNull().orEmpty()
            for (bElem in blocks) {
                val bObj = runCatching { bElem.jsonObject }.getOrNull() ?: continue
                val bv = pickVideo(runCatching { bObj["video"]?.jsonObject?.get("video_list")?.jsonObject }.getOrNull())
                val suffix = if (pages.size > 1) "_${pIdx + 1}" else ""
                if (bv != null) {
                    out.add(
                        PlaylistEntry(
                            id = "story_v_${pIdx + 1}",
                            title = "$cleanTitle$suffix",
                            url = bv.first,
                            duration = bv.third,
                            requestHeaders = headers,
                            isDirect = !bv.second,
                        )
                    )
                } else {
                    val bi = pickImage(runCatching { bObj["image"]?.jsonObject?.get("images")?.jsonObject }.getOrNull())
                    if (!bi.isNullOrBlank()) {
                        out.add(
                            PlaylistEntry(
                                id = "story_i_${pIdx + 1}",
                                title = "$cleanTitle$suffix",
                                url = bi,
                                requestHeaders = headers,
                                isDirect = true,
                            )
                        )
                    }
                }
            }
        }
        if (out.isNotEmpty()) return cleanTitle to out

        // 3. Carousel pin
        val slots = runCatching { data["carousel_data"]?.jsonObject?.get("carousel_slots")?.jsonArray }.getOrNull().orEmpty()
        slots.forEachIndexed { idx, sElem ->
            val ci = pickImage(runCatching { sElem.jsonObject["images"]?.jsonObject }.getOrNull())
            if (!ci.isNullOrBlank()) {
                out.add(
                    PlaylistEntry(
                        id = "carousel_${idx + 1}",
                        title = "${cleanTitle}_${idx + 1}",
                        url = ci,
                        requestHeaders = headers,
                        isDirect = true,
                    )
                )
            }
        }
        if (out.isNotEmpty()) return cleanTitle to out

        // 4. Single image / GIF pin
        val bestImg = pickImage(runCatching { data["images"]?.jsonObject }.getOrNull())
        if (!bestImg.isNullOrBlank()) {
            out.add(
                PlaylistEntry(
                    id = data["id"]?.jsonPrimitive?.contentOrNull ?: "pin_img",
                    title = cleanTitle,
                    url = bestImg,
                    requestHeaders = headers,
                    isDirect = true,
                )
            )
        }
        return cleanTitle to out
    }

    private fun resolvePinterest(url: String): ProbeResult? {
        var pageUrl = url
        var pageText = ""
        runCatching {
            httpClient.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .build()
            ).execute().use { resp ->
                pageUrl = resp.request.url.toString()
                if (resp.isSuccessful) pageText = resp.body?.string().orEmpty()
            }
        }

        val pinId = Regex("""/pin/(?:[^/?#"']+--)?(\d{6,})""").find(pageUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""/pin/(?:[^/?#"']+--)?(\d{6,})""").find(url)?.groupValues?.getOrNull(1)
            ?: Regex("""/pin/(?:[^/?#"']+--)?(\d{6,})""").find(pageText)?.groupValues?.getOrNull(1)

        if (pinId != null) {
            val apiData = runCatching {
                val optionsJson = """{"options":{"id":"$pinId","field_set_key":"detailed"}}"""
                val apiUrl = "https://www.pinterest.com/resource/PinResource/get/?data=" +
                    URLEncoder.encode(optionsJson, "UTF-8")
                httpClient.newCall(
                    Request.Builder()
                        .url(apiUrl)
                        .header("User-Agent", USER_AGENT)
                        .header("Referer", "https://www.pinterest.com/")
                        .header("X-Pinterest-PWS-Handler", "www/pin/[id].js")
                        .header("Accept", "application/json, text/javascript, */*; q=0.01")
                        .build()
                ).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val obj = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    obj["resource_response"]?.jsonObject?.get("data")?.jsonObject
                }
            }.getOrNull()

            if (apiData != null) {
                val embedSrc = runCatching { apiData["embed"]?.jsonObject?.get("src")?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
                val domainS = apiData["domain"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                if (embedSrc.isNotBlank() && domainS.isNotBlank() && domainS != "uploaded by user") {
                    return null // External video embed handled by yt-dlp
                }
                val (cleanTitle, items) = extractPinterestItemsFromPinData(apiData, pageUrl)
                if (items.isNotEmpty()) {
                    val first = items.first()
                    val isVideo = ".mp4" in first.url.lowercase() || ".m3u8" in first.url.lowercase()
                    val thumb = runCatching {
                        val imgs = apiData["images"]?.jsonObject
                        imgs?.get("736x")?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                            ?: imgs?.get("orig")?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    }.getOrNull()
                    if (items.size > 1) {
                        val namedEntries = items.map { it.copy(title = it.title.ifBlank { cleanTitle }) }
                        val firstExt = first.url.substringBefore('?').substringAfterLast('.', if (isVideo) "mp4" else "jpg")
                        return ProbeResult(
                            kind = if (first.isDirect) "direct" else "video",
                            url = first.url,
                            sourceUrl = url,
                            title = "Pinterest (${items.size} items)",
                            filename = sanitizeFilename("${first.title}.$firstExt"),
                            thumbnail = thumb ?: first.url,
                            extractor = "pinterest",
                            isPlaylist = true,
                            playlistEntries = namedEntries,
                            supportsResume = first.isDirect,
                            directUrl = if (first.isDirect) first.url else null,
                            requestHeaders = first.requestHeaders,
                        )
                    }
                    val ext = if (isVideo) "mp4" else first.url.substringBefore('?').substringAfterLast('.', "jpg").takeIf { it.lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif") } ?: "jpg"
                    val probedDirect = if (first.isDirect) probeDirectUrlSync(first.url, first.requestHeaders) else null
                    return ProbeResult(
                        kind = if (first.isDirect) "direct" else "video",
                        url = first.url,
                        sourceUrl = url,
                        title = cleanTitle,
                        filename = sanitizeFilename("$cleanTitle.$ext"),
                        filesize = probedDirect?.filesize,
                        duration = first.duration,
                        thumbnail = thumb ?: (if (!isVideo) first.url else null),
                        extractor = "pinterest",
                        supportsResume = probedDirect?.supportsResume ?: first.isDirect,
                        directUrl = if (first.isDirect) first.url else null,
                        requestHeaders = probedDirect?.requestHeaders ?: first.requestHeaders,
                    )
                }
            }
        }

        // Fallback: parse hydrated HTML / __PWS_DATA__ / meta tags
        if (pageText.isNotBlank()) {
            val txt = pageText
                .replace("\\/", "/")
                .replace("\\u002F", "/")
                .replace("\\u002f", "/")
                .replace("\\u0026", "&")
            val title = extractCleanTitle(txt) ?: "pinterest_${pinId ?: "pin"}"
            val vidUrl = Regex(""""url"\s*:\s*"(https?://v\d*\.pinimg\.com/videos/[^"]+\.mp4[^"]*)"""").find(txt)?.groupValues?.getOrNull(1)
                ?: Regex("""(https?://v\d*\.pinimg\.com/videos/[^\s"'\\<>]+\.mp4(?:\?[^\s"'\\<>]*)?)""").find(txt)?.groupValues?.getOrNull(1)
                ?: Regex(""""url"\s*:\s*"(https?://v\d*\.pinimg\.com/videos/[^"]+\.m3u8[^"]*)"""").find(txt)?.groupValues?.getOrNull(1)
                ?: Regex("""<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.getOrNull(1)
                ?: Regex("""<video[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.getOrNull(1)
            if (!vidUrl.isNullOrBlank()) {
                val isHls = ".m3u8" in vidUrl.lowercase()
                val hdrs = mapOf("Referer" to pageUrl, "User-Agent" to USER_AGENT)
                val probedDirect = if (!isHls) probeDirectUrlSync(vidUrl, hdrs) else null
                return ProbeResult(
                    kind = if (isHls) "video" else "direct",
                    url = vidUrl,
                    sourceUrl = url,
                    title = title,
                    filename = sanitizeFilename("$title.mp4"),
                    filesize = probedDirect?.filesize,
                    extractor = "pinterest",
                    supportsResume = probedDirect?.supportsResume ?: !isHls,
                    directUrl = if (isHls) null else vidUrl,
                    requestHeaders = probedDirect?.requestHeaders ?: hdrs,
                )
            }
            val imgUrl = Regex(""""orig"\s*:\s*\{[^}]*"url"\s*:\s*"(https?://i\.pinimg\.com/originals/[^"]+)"""").find(txt)?.groupValues?.getOrNull(1)
                ?: Regex("""(https?://i\.pinimg\.com/originals/[^\s"'\\<>]+\.(?:jpg|jpeg|png|webp|gif))""").find(txt)?.groupValues?.getOrNull(1)
                ?: Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.getOrNull(1)
            if (!imgUrl.isNullOrBlank()) {
                val ext = imgUrl.substringBefore('?').substringAfterLast('.', "jpg")
                val hdrs = mapOf("Referer" to pageUrl, "User-Agent" to USER_AGENT)
                val probedDirect = probeDirectUrlSync(imgUrl, hdrs)
                return ProbeResult(
                    kind = "direct",
                    url = imgUrl,
                    sourceUrl = url,
                    title = title,
                    filename = sanitizeFilename("$title.$ext"),
                    filesize = probedDirect?.filesize,
                    thumbnail = imgUrl,
                    extractor = "pinterest",
                    supportsResume = probedDirect?.supportsResume ?: true,
                    directUrl = imgUrl,
                    requestHeaders = probedDirect?.requestHeaders ?: hdrs,
                )
            }
        }
        return null
    }

    private const val IG_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    internal fun instagramShortcodeToPk(shortcode: String): String? {
        val sc = shortcode.trim()
        if (sc.isEmpty()) return null
        var pk = java.math.BigInteger.ZERO
        val base = java.math.BigInteger.valueOf(64L)
        for (ch in sc) {
            val idx = IG_ALPHABET.indexOf(ch)
            if (idx < 0) return null
            pk = pk.multiply(base).add(java.math.BigInteger.valueOf(idx.toLong()))
        }
        return pk.toString()
    }

    private fun findXigPolarisMedia(node: JsonElement?): JsonObject? {
        return when (node) {
            is JsonObject -> {
                node["xig_polaris_media"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    ?: node.values.firstNotNullOfOrNull { findXigPolarisMedia(it) }
            }
            is JsonArray -> node.firstNotNullOfOrNull { findXigPolarisMedia(it) }
            else -> null
        }
    }

    internal fun parseInstagramPolarisJson(rawJson: String, sourceUrl: String): ProbeResult? {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson) }.getOrNull() ?: return null
        val xig = findXigPolarisMedia(root) ?: return null
        val product = xig["if_not_gated_logged_out"]?.let { runCatching { it.jsonObject }.getOrNull() } ?: return null
        val code = product["code"]?.jsonPrimitive?.contentOrNull
            ?: xig["code"]?.jsonPrimitive?.contentOrNull
            ?: "media"
        val capRaw = product["caption"]?.let { el ->
            when (el) {
                is JsonObject -> el["text"]?.jsonPrimitive?.contentOrNull
                else -> el.jsonPrimitive.contentOrNull
            }
        }.orEmpty()
        val firstLine = capRaw.trim().lineSequence().firstOrNull()?.take(80).orEmpty()
        val baseTitle = sanitizeFilename(firstLine.ifBlank { "instagram_$code" }, "instagram_media")
        val hdrs = mapOf("Referer" to "https://www.instagram.com/", "User-Agent" to USER_AGENT)

        fun itemFromNode(node: JsonObject, idx: Int): PlaylistEntry? {
            val vvs = node["video_versions"]?.jsonArray.orEmpty()
                .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                .filter { !it["url"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }
            val imgs = node["image_versions2"]?.jsonObject?.get("candidates")?.jsonArray.orEmpty()
                .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                .filter { !it["url"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }
            val thumb = imgs.firstOrNull()?.get("url")?.jsonPrimitive?.contentOrNull
                ?: node["display_uri"]?.jsonPrimitive?.contentOrNull
            if (vvs.isNotEmpty()) {
                val bestV = vvs.maxWithOrNull(
                    compareBy<JsonObject>(
                        { (it["width"]?.jsonPrimitive?.intOrNull ?: 0) * (it["height"]?.jsonPrimitive?.intOrNull ?: 0) },
                        { it["type"]?.jsonPrimitive?.intOrNull ?: 0 },
                    )
                ) ?: return null
                val u = bestV["url"]?.jsonPrimitive?.contentOrNull ?: return null
                val fn = sanitizeFilename(if (idx >= 0) "${baseTitle}_${idx + 1}.mp4" else "$baseTitle.mp4")
                return PlaylistEntry(
                    id = node["pk"]?.jsonPrimitive?.contentOrNull ?: "ig_$idx",
                    title = fn,
                    url = u,
                    thumbnail = thumb,
                    requestHeaders = hdrs,
                    isDirect = true,
                )
            }
            if (imgs.isNotEmpty()) {
                val bestI = imgs.maxByOrNull {
                    (it["width"]?.jsonPrimitive?.intOrNull ?: 0) * (it["height"]?.jsonPrimitive?.intOrNull ?: 0)
                } ?: return null
                val u = bestI["url"]?.jsonPrimitive?.contentOrNull ?: return null
                val fn = sanitizeFilename(if (idx >= 0) "${baseTitle}_${idx + 1}.jpg" else "$baseTitle.jpg")
                return PlaylistEntry(
                    id = node["pk"]?.jsonPrimitive?.contentOrNull ?: "ig_img_$idx",
                    title = fn,
                    url = u,
                    thumbnail = u,
                    requestHeaders = hdrs,
                    isDirect = true,
                )
            }
            return null
        }

        val carousel = product["carousel_media"]?.jsonArray.orEmpty()
            .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        val entries = if (carousel.isNotEmpty()) {
            carousel.mapIndexedNotNull { idx, node -> itemFromNode(node, idx) }
        } else {
            listOfNotNull(itemFromNode(product, -1))
        }
        if (entries.isEmpty()) return null
        val first = entries.first()
        val isSingleVideo = entries.size == 1 && first.title.endsWith(".mp4", ignoreCase = true)
        return ProbeResult(
            kind = if (isSingleVideo) "direct" else "direct",
            url = first.url,
            sourceUrl = sourceUrl,
            title = if (entries.size > 1) "$baseTitle (${entries.size} files)" else baseTitle,
            filename = first.title,
            thumbnail = first.thumbnail,
            extractor = "instagram",
            isPlaylist = entries.size > 1,
            playlistEntries = entries,
            supportsResume = true,
            directUrl = first.url,
            requestHeaders = hdrs,
        )
    }

    suspend fun resolveSocialFallback(url: String, context: Context? = null): ProbeResult? = withContext(Dispatchers.IO) {
        val parsed = url.toHttpUrlOrNull() ?: return@withContext null
        val host = parsed.host.lowercase()

        // 1. Vimeo player config
        if ("vimeo.com" in host) {
            val vid = Regex("""/(?:video/)?(\d{5,})""").find(parsed.encodedPath)?.groupValues?.getOrNull(1)
            if (vid != null) {
                runCatching {
                    val req = Request.Builder()
                        .url("https://player.vimeo.com/video/$vid/config")
                        .header("User-Agent", USER_AGENT)
                        .header("Referer", "https://vimeo.com/")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val cfg = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                            val title = sanitizeFilename(
                                cfg["video"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull ?: "vimeo_$vid"
                            )
                            val files = cfg["request"]?.jsonObject?.get("files")?.jsonObject
                            val prog = files?.get("progressive")?.jsonArray.orEmpty()
                                .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                                .maxByOrNull { it["height"]?.jsonPrimitive?.intOrNull ?: 0 }
                            val progUrl = prog?.get("url")?.jsonPrimitive?.contentOrNull
                            if (!progUrl.isNullOrBlank()) {
                                return@withContext ProbeResult(
                                    kind = "direct",
                                    url = progUrl,
                                    sourceUrl = url,
                                    title = title,
                                    filename = "$title.mp4",
                                    extractor = "vimeo",
                                    supportsResume = true,
                                    directUrl = progUrl,
                                    requestHeaders = mapOf("Referer" to "https://player.vimeo.com/", "User-Agent" to USER_AGENT),
                                )
                            }
                            val cdns = files?.get("hls")?.jsonObject?.get("cdns")?.jsonObject
                            val hlsUrl = cdns?.values?.firstNotNullOfOrNull {
                                runCatching { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                            }
                            if (!hlsUrl.isNullOrBlank()) {
                                return@withContext ProbeResult(
                                    kind = "video",
                                    url = hlsUrl,
                                    sourceUrl = url,
                                    title = title,
                                    filename = "$title.mp4",
                                    extractor = "vimeo",
                                    supportsResume = true,
                                    requestHeaders = mapOf("Referer" to "https://player.vimeo.com/", "User-Agent" to USER_AGENT),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Dailymotion metadata endpoint
        if ("dailymotion.com" in host || "dai.ly" in host) {
            var dmUrl = url
            if ("dai.ly" in host) {
                runCatching {
                    httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use {
                        dmUrl = it.request.url.toString()
                    }
                }
            }
            val vid = Regex("""(?:/video/|dai\.ly/)([A-Za-z0-9]+)""").find(dmUrl)?.groupValues?.getOrNull(1)
            if (vid != null) {
                runCatching {
                    val req = Request.Builder()
                        .url("https://www.dailymotion.com/player/metadata/video/$vid")
                        .header("User-Agent", USER_AGENT)
                        .header("Referer", "https://www.dailymotion.com/")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val md = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                            val title = sanitizeFilename(md["title"]?.jsonPrimitive?.contentOrNull ?: "dailymotion_$vid")
                            val quals = md["qualities"]?.jsonObject
                            for (qk in listOf("1080", "720", "480", "380", "auto")) {
                                val u = quals?.get(qk)?.jsonArray?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                                if (!u.isNullOrBlank()) {
                                    return@withContext ProbeResult(
                                        kind = "video",
                                        url = u,
                                        sourceUrl = url,
                                        title = title,
                                        filename = "$title.mp4",
                                        extractor = "dailymotion",
                                        supportsResume = true,
                                        requestHeaders = mapOf("Referer" to "https://www.dailymotion.com/", "User-Agent" to USER_AGENT),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Instagram & Threads WebView Polaris + embed/mobile video fallback
        if (listOf("instagram.com", "instagr.am", "threads.net", "threads.com").any { it in host }) {
            if (context != null && ("instagram.com" in host || "instagr.am" in host)) {
                runCatching { InstagramWebResolver.resolvePublicMedia(context, url) }
                    .getOrNull()?.let { return@withContext it }
            }
            val targets = buildList {
                val code = Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""").find(parsed.encodedPath)?.groupValues?.getOrNull(1)
                if (code != null) add("https://www.instagram.com/reel/$code/embed/captioned/")
                add(url)
            }
            for (tgt in targets) {
                runCatching {
                    httpClient.newCall(
                        Request.Builder().url(tgt).header("User-Agent", MOBILE_USER_AGENT).build()
                    ).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val raw = resp.body?.string().orEmpty().replace("\\/", "/").replace("\\u0026", "&")
                        val title = extractCleanTitle(raw) ?: "instagram_reel"
                        val pats = listOf(
                            Regex(""""video_url"\s*:\s*"(https?://[^"]+)""""),
                            Regex(""""url"\s*:\s*"(https?://[^"]+\.mp4[^"]*)""""),
                            Regex("""<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                            Regex("""<video[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                        )
                        for (p in pats) {
                            val v = p.find(raw)?.groupValues?.getOrNull(1)
                            if (!v.isNullOrBlank()) {
                                return@withContext ProbeResult(
                                    kind = "direct",
                                    url = v,
                                    sourceUrl = url,
                                    title = title,
                                    filename = "$title.mp4",
                                    extractor = "instagram",
                                    supportsResume = true,
                                    directUrl = v,
                                    requestHeaders = mapOf("Referer" to tgt, "User-Agent" to MOBILE_USER_AGENT),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. Pinterest / pin.it
        if ("pinterest." in host || "pin.it" in host || "pinimg.com" in host) {
            resolvePinterest(url)?.let { return@withContext it }
        }

        // 4.5. Facebook public Watch / Reel / Video fallback when yt-dlp misses a redirect format
        if (listOf("facebook.com", "fb.watch", "fb.com", "fb.gg").any { it in host }) {
            runCatching {
                httpClient.newCall(
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .header("Sec-Fetch-Dest", "document")
                        .header("Sec-Fetch-Mode", "navigate")
                        .build()
                ).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val fu = resp.request.url.toString()
                    val bodyText = resp.body?.string().orEmpty()
                    val raw = bodyText
                        .replace("\\/", "/")
                        .replace("\\u0025", "%")
                        .replace("\\u0026", "&")
                        .replace("&amp;", "&")
                    val title = extractCleanTitle(raw) ?: "facebook_video"
                    val pats = listOf(
                        Regex(""""browser_native_hd_url"\s*:\s*"(https?://[^"]+)""""),
                        Regex(""""playable_url_quality_hd"\s*:\s*"(https?://[^"]+)""""),
                        Regex(""""browser_native_sd_url"\s*:\s*"(https?://[^"]+)""""),
                        Regex(""""playable_url"\s*:\s*"(https?://[^"]+)""""),
                        Regex("""<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                    )
                    for (p in pats) {
                        val v = p.find(raw)?.groupValues?.getOrNull(1)
                        if (!v.isNullOrBlank() && ("fbcdn.net" in v.lowercase() || ".mp4" in v.lowercase())) {
                            return@withContext ProbeResult(
                                kind = "direct",
                                url = v,
                                sourceUrl = url,
                                title = title,
                                filename = "$title.mp4",
                                extractor = "facebook",
                                supportsResume = true,
                                directUrl = v,
                                requestHeaders = mapOf("Referer" to fu, "User-Agent" to USER_AGENT),
                            )
                        }
                    }
                }
            }
        }

        // 5. Chinese Media: Bilibili, Douyin, Kuaishou
        if (listOf("douyin.com", "iesdouyin.com", "kuaishou.com", "bilibili.com", "b23.tv").any { it in host }) {
            runCatching {
                val iphoneUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
                httpClient.newCall(Request.Builder().url(url).header("User-Agent", iphoneUa).build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val fu = resp.request.url.toString()
                        val bodyText = resp.body?.string().orEmpty()
                        val raw = bodyText
                            .replace("\\/", "/")
                            .replace("\\u002F", "/")
                            .replace("\\u002f", "/")
                            .replace("\\u0026", "&")
                        val title = extractCleanTitle(raw) ?: "social_video"
                        val v = Regex(""""playAddr"\s*:\s*\[\s*\{\s*"src"\s*:\s*"(https?://[^"]+)"""").find(raw)?.groupValues?.getOrNull(1)
                            ?: Regex(""""videoUrl"\s*:\s*"(https?://[^"]+)"""").find(raw)?.groupValues?.getOrNull(1)
                            ?: Regex(""""play_url"\s*:\s*"(https?://[^"]+)"""").find(raw)?.groupValues?.getOrNull(1)
                            ?: Regex("""<video[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.getOrNull(1)
                        if (!v.isNullOrBlank()) {
                            return@withContext ProbeResult(
                                kind = "direct",
                                url = v,
                                sourceUrl = url,
                                title = title,
                                filename = "$title.mp4",
                                extractor = host,
                                supportsResume = true,
                                directUrl = v,
                                requestHeaders = mapOf("Referer" to fu, "User-Agent" to iphoneUa),
                            )
                        }
                    }
                }
            }
        }

        null
    }

    private fun extractCleanTitle(html: String): String? {
        val bad = setOf("embed", "player", "video", "index", "watch", "stream", "download", "untitled", "just a moment...")
        val pats = listOf(
            Regex("""<meta[^>]+(?:property|name)=["'](?:og:title|twitter:title)["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<h1[^>]*>(.*?)</h1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
            Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        )
        for (p in pats) {
            val raw = p.find(html)?.groupValues?.getOrNull(1) ?: continue
            val clean = Regex("""<[^>]+>""").replace(raw, " ").replace(Regex("\\s+"), " ").trim()
            if (clean.isNotBlank() && clean.lowercase() !in bad) {
                return sanitizeFilename(clean, "media")
            }
        }
        return null
    }

    private fun extractTeraBoxSurl(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        Regex("""/s/([A-Za-z0-9_-]+)""").find(parsed.encodedPath)?.groupValues?.getOrNull(1)?.let { return it }
        parsed.queryParameter("surl")?.takeIf { it.isNotBlank() }?.let { return it }
        Regex("""^/([A-Za-z0-9_-]{12,})/?$""").find(parsed.encodedPath)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    internal fun rc4SignDownload(s1: String, s2: String): String {
        if (s1.isEmpty() || s2.isEmpty()) return ""
        val p = IntArray(256) { it }
        val a = IntArray(256) { s1[it % s1.length].code and 0xFF }
        var j = 0
        for (i in 0 until 256) {
            j = (j + p[i] + a[i]) and 0xFF
            val tmp = p[i]
            p[i] = p[j]
            p[j] = tmp
        }
        val out = ByteArray(s2.length)
        var i = 0
        j = 0
        for (q in s2.indices) {
            i = (i + 1) and 0xFF
            j = (j + p[i]) and 0xFF
            val tmp = p[i]
            p[i] = p[j]
            p[j] = tmp
            val k = p[(p[i] + p[j]) and 0xFF]
            out[q] = ((s2[q].code xor k) and 0xFF).toByte()
        }
        return java.util.Base64.getEncoder().encodeToString(out)
    }

    internal fun extractTeraBoxTokens(body: String): Triple<String, String, Map<String, String>> {
        var jsToken = ""
        val hexFixed = Regex("""\\x([0-9a-fA-F]{2})""").replace(body) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        val tokenPats = listOf(
            Regex("""fn%28%22([A-Za-z0-9_-]{16,})%22%29"""),
            Regex("""fn%28%27([A-Za-z0-9_-]{16,})%27%29"""),
            Regex("""fn\("([A-Za-z0-9_-]{16,})"\)"""),
            Regex("""fn\('([A-Za-z0-9_-]{16,})'\)"""),
            Regex("""window\.jsToken\s*=\s*["']([A-Za-z0-9_-]{16,})["']"""),
            Regex("""jsToken\\?["']?\s*[:=]\s*\\?["']([A-Za-z0-9_-]{16,})\\?["']"""),
        )
        for (txt in listOf(body, hexFixed)) {
            if (jsToken.isNotEmpty()) break
            for (pat in tokenPats) {
                val m = pat.find(txt)?.groupValues?.getOrNull(1)
                if (!m.isNullOrBlank()) {
                    jsToken = m
                    break
                }
            }
        }
        val logid = Regex("""dp-logid=([0-9]+)""").find(body)?.groupValues?.getOrNull(1)
            ?: Regex(""""dp-logid"\s*:\s*"([0-9]+)"""").find(body)?.groupValues?.getOrNull(1)
            ?: Random.nextLong(1_000_000_000_000_000L, 9_999_999_999_999_999L).toString()

        val meta = mutableMapOf<String, String>()
        for (key in listOf("sign", "sign1", "sign3", "timestamp", "shareid", "share_id", "uk")) {
            val pat = Regex("""\\?["']?$key\\?["']?\s*[:=]\s*\\?["']?([A-Za-z0-9+/=_-]+)\\?["']?""")
            val v = pat.find(body)?.groupValues?.getOrNull(1)
                ?: pat.find(hexFixed)?.groupValues?.getOrNull(1)
            if (!v.isNullOrBlank() && v !in setOf("undefined", "null", "false", "true")) {
                meta[key] = v
            }
        }
        if (meta["shareid"].isNullOrBlank() && !meta["share_id"].isNullOrBlank()) {
            meta["shareid"] = meta["share_id"]!!
        }
        if (meta["sign"].isNullOrBlank() && !meta["sign1"].isNullOrBlank() && !meta["sign3"].isNullOrBlank()) {
            val computed = rc4SignDownload(meta["sign3"]!!, meta["sign1"]!!)
            if (computed.isNotBlank()) meta["sign"] = computed
        }
        return Triple(jsToken, logid, meta)
    }

    /**
     * Walks TeraBox redirect hops manually without forwarding TeraBox session cookies
     * to external CDN download hosts, then verifies Range readiness cleanly.
     */
    fun resolveTeraBoxDownloadSource(
        dlinkOrCdn: String,
        baseHeaders: Map<String, String>,
    ): Pair<String, Map<String, String>> {
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        var curUrl = dlinkOrCdn
        for (hop in 0 until 6) {
            val onTb = isTeraBoxUrl(curUrl)
            val rb = Request.Builder()
                .url(curUrl)
                .header("User-Agent", if (onTb) USER_AGENT else TERABOX_DOWNLOAD_UA)
                .header("Accept", "*/*")
                .header("Range", "bytes=0-127")
            if (onTb) {
                baseHeaders.forEach { (k, v) ->
                    if (v.isNotBlank() && !k.equals("User-Agent", ignoreCase = true)) {
                        rb.header(k, v)
                    }
                }
            }
            val nextLoc = runCatching {
                noRedirectClient.newCall(rb.build()).execute().use { resp ->
                    val loc = resp.header("Location")
                    if (resp.code in listOf(301, 302, 303, 307, 308) && !loc.isNullOrBlank()) {
                        resp.request.url.resolve(loc)?.toString() ?: loc
                    } else {
                        null
                    }
                }
            }.getOrNull() ?: runCatching {
                val headB = Request.Builder()
                    .url(curUrl)
                    .head()
                    .header("User-Agent", if (onTb) USER_AGENT else TERABOX_DOWNLOAD_UA)
                    .header("Accept", "*/*")
                if (onTb) {
                    baseHeaders.forEach { (k, v) ->
                        if (v.isNotBlank() && !k.equals("User-Agent", ignoreCase = true)) {
                            headB.header(k, v)
                        }
                    }
                }
                noRedirectClient.newCall(headB.build()).execute().use { resp ->
                    val loc = resp.header("Location")
                    if (resp.code in listOf(301, 302, 303, 307, 308) && !loc.isNullOrBlank()) {
                        resp.request.url.resolve(loc)?.toString() ?: loc
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (nextLoc.isNullOrBlank() || nextLoc == curUrl) break
            curUrl = nextLoc
        }

        val cookieVal = baseHeaders["Cookie"].orEmpty()
        val cdnHeaderVariants = buildList {
            add(mapOf("User-Agent" to TERABOX_DOWNLOAD_UA, "Accept" to "*/*"))
            add(mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*"))
            if (cookieVal.isNotBlank()) {
                add(mapOf("User-Agent" to TERABOX_DOWNLOAD_UA, "Accept" to "*/*", "Cookie" to cookieVal))
                add(mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Cookie" to cookieVal))
            }
        }
        val candidatesToVerify = if (curUrl != dlinkOrCdn) listOf(curUrl, dlinkOrCdn) else listOf(dlinkOrCdn)
        for (cand in candidatesToVerify) {
            for (hdrs in cdnHeaderVariants) {
                if (isTeraBoxUrl(cand) && !hdrs.containsKey("Cookie") && cookieVal.isNotBlank()) continue
                val resolvedHit = runCatching {
                    val reqB = Request.Builder().url(cand).header("Range", "bytes=0-127")
                    hdrs.forEach { (k, v) -> if (v.isNotBlank()) reqB.header(k, v) }
                    httpClient.newCall(reqB.build()).execute().use { dr ->
                        val ct = dr.header("Content-Type").orEmpty().lowercase()
                        val bytes = dr.body?.bytes() ?: ByteArray(0)
                        val head = String(bytes, Charsets.UTF_8).trimStart()
                        val finalCand = dr.request.url.toString()
                        val isBin = (dr.isSuccessful || dr.code == 206) &&
                            bytes.isNotEmpty() &&
                            "html" !in ct &&
                            "json" !in ct &&
                            !head.startsWith("{") &&
                            !head.startsWith("<") &&
                            !head.startsWith("#EXTM3U")
                        if (isBin) {
                            val outHdrs = if (!isTeraBoxUrl(finalCand)) {
                                mapOf("User-Agent" to (hdrs["User-Agent"] ?: TERABOX_DOWNLOAD_UA), "Accept" to "*/*")
                            } else {
                                hdrs
                            }
                            finalCand to outHdrs
                        } else null
                    }
                }.getOrNull()
                if (resolvedHit != null) return resolvedHit
            }
        }
        return dlinkOrCdn to baseHeaders
    }

    private data class TeraBoxAuthTransferResult(
        val apiOrigin: String,
        val dlinks: Map<String, String>,
        val m3u8Urls: Map<String, String>,
    )

    private fun resolveTeraBoxAuthenticatedViaTransfer(
        tbClient: OkHttpClient,
        buildReq: (String, String?) -> Request.Builder,
        mirrorOrigins: List<String>,
        refererUrl: String,
        uk: String,
        shareid: String,
        jsToken: String,
        logid: String,
        rawItems: List<JsonObject>,
        initialBdstoken: String,
    ): TeraBoxAuthTransferResult? {
        val apiOrigins = (listOf(
            "https://www.terabox.com",
            "https://dm.1024tera.com",
            "https://www.1024terabox.com",
            "https://www.1024tera.com",
        ) + mirrorOrigins).distinct()

        var winOrigin = ""
        var bdstoken = initialBdstoken
        for (orig in apiOrigins) {
            val tvUrl = "$orig/api/gettemplatevariable?fields=${URLEncoder.encode("""["bdstoken","token","uk","isdocuser","servertime"]""", "UTF-8")}&app_id=250528&web=1&channel=dubox&clienttype=0"
            val found = runCatching {
                tbClient.newCall(buildReq(tvUrl, "$orig/main").get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val obj = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    val resObj = obj["result"]?.jsonObject ?: obj
                    resObj["bdstoken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (!found.isNullOrBlank()) {
                winOrigin = orig
                bdstoken = found
                break
            }
        }
        if (winOrigin.isBlank() || bdstoken.isBlank()) return null

        val tmpDir = "/AnyLinkTmp"
        val encTmpDir = URLEncoder.encode(tmpDir, "UTF-8")
        val encBds = URLEncoder.encode(bdstoken, "UTF-8")

        // Clear prior AnyLink temporary transfers so drive quota does not accumulate
        runCatching {
            val listUrl = "$winOrigin/api/list?dir=$encTmpDir&order=time&desc=1&num=100&web=1&app_id=250528&channel=dubox&clienttype=0"
            val oldPaths = tbClient.newCall(buildReq(listUrl, "$winOrigin/main").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["list"]?.jsonArray
                    ?: return@use emptyList()
                arr.mapNotNull { el -> runCatching { el.jsonObject["path"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                    .filter { it.isNotBlank() }
            }
            if (oldPaths.isNotEmpty()) {
                val delListJson = oldPaths.joinToString(prefix = "[", postfix = "]") { "\"${it.replace("\"", "\\\"")}\"" }
                val delUrl = "$winOrigin/api/filemanager?opera=delete&async=2&onnest=fail&channel=dubox&web=1&app_id=250528&clienttype=0&bdstoken=$encBds"
                val delBody = FormBody.Builder().add("filelist", delListJson).build()
                tbClient.newCall(buildReq(delUrl, "$winOrigin/main").header("Origin", winOrigin).post(delBody).build()).execute().close()
            }
        }

        // Ensure /AnyLinkTmp exists
        runCatching {
            val createUrl = "$winOrigin/api/create?a=commit&channel=dubox&web=1&app_id=250528&clienttype=0&bdstoken=$encBds"
            val cBody = FormBody.Builder()
                .add("path", tmpDir)
                .add("isdir", "1")
                .add("block_list", "[]")
                .build()
            tbClient.newCall(buildReq(createUrl, "$winOrigin/main").header("Origin", winOrigin).post(cBody).build()).execute().close()
        }

        val itemMeta = rawItems.take(50).mapNotNull { entry ->
            val fsId = entry["fs_id"]?.jsonPrimitive?.contentOrNull
                ?: entry["fs_id"]?.jsonPrimitive?.longOrNull?.toString()
            val fname = entry["server_filename"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (fsId.isNullOrBlank()) null else fsId to fname
        }
        if (itemMeta.isEmpty() || shareid.isBlank() || uk.isBlank()) return null

        val fsidListParam = "[${itemMeta.joinToString(",") { it.first }}]"
        val transferUrl = buildString {
            append("$winOrigin/share/transfer?shareid=$shareid&from=$uk&ondup=newcopy&async=1")
            append("&channel=dubox&web=1&app_id=250528&clienttype=0&bdstoken=$encBds")
            if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
            if (logid.isNotBlank()) append("&dp-logid=$logid")
        }
        val trBody = FormBody.Builder()
            .add("fsidlist", fsidListParam)
            .add("path", tmpDir)
            .build()

        var transferOk = false
        var taskId: String? = null
        runCatching {
            tbClient.newCall(buildReq(transferUrl, refererUrl).header("Origin", winOrigin).post(trBody).build()).execute().use { tr ->
                val obj = jsonParser.parseToJsonElement(tr.body?.string().orEmpty()).jsonObject
                val errno = obj["errno"]?.jsonPrimitive?.intOrNull ?: -1
                taskId = obj["taskid"]?.jsonPrimitive?.contentOrNull
                    ?: obj["taskid"]?.jsonPrimitive?.longOrNull?.toString()
                transferOk = errno == 0 || errno == 12
            }
        }
        if (!transferOk) return null

        if (!taskId.isNullOrBlank()) {
            val pollUrl = "$winOrigin/share/taskquery?taskid=$taskId&app_id=250528&web=1&channel=dubox&clienttype=0&bdstoken=$encBds"
            for (attempt in 0 until 8) {
                val status = runCatching {
                    tbClient.newCall(buildReq(pollUrl, "$winOrigin/main").get().build()).execute().use { pr ->
                        jsonParser.parseToJsonElement(pr.body?.string().orEmpty()).jsonObject["status"]?.jsonPrimitive?.contentOrNull
                    }
                }.getOrNull()
                if (status == "success") break
                if (status == "failed") return null
                Thread.sleep(500)
            }
        }

        // List transferred items to obtain owner fs_id & owner path
        val ownFiles = runCatching {
            val listUrl = "$winOrigin/api/list?dir=$encTmpDir&order=time&desc=1&num=100&web=1&app_id=250528&channel=dubox&clienttype=0"
            tbClient.newCall(buildReq(listUrl, "$winOrigin/main").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["list"]?.jsonArray
                    ?: return@use emptyList()
                arr.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                    .filter { (it["isdir"]?.jsonPrimitive?.intOrNull ?: 0) == 0 }
            }
        }.getOrDefault(emptyList())
        if (ownFiles.isEmpty()) return null

        val paired = linkedMapOf<String, Pair<String, String>>() // origFsId -> (ownFsId, ownPath)
        val usedOwnIds = HashSet<String>()
        for ((origFsId, origName) in itemMeta) {
            val cleanBase = origName.substringBeforeLast('.')
            val match = ownFiles.firstOrNull { cand ->
                val oId = cand["fs_id"]?.jsonPrimitive?.contentOrNull
                    ?: cand["fs_id"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
                val oName = cand["server_filename"]?.jsonPrimitive?.contentOrNull.orEmpty()
                oId.isNotBlank() && oId !in usedOwnIds && (
                    oName.equals(origName, ignoreCase = true) ||
                        (cleanBase.isNotBlank() && oName.startsWith(cleanBase, ignoreCase = true))
                    )
            } ?: if (itemMeta.size == 1 && ownFiles.size == 1) ownFiles.firstOrNull() else null
            if (match != null) {
                val oId = match["fs_id"]?.jsonPrimitive?.contentOrNull
                    ?: match["fs_id"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
                val oPath = match["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (oId.isNotBlank() && oPath.isNotBlank()) {
                    usedOwnIds.add(oId)
                    paired[origFsId] = oId to oPath
                }
            }
        }
        if (paired.isEmpty()) return null

        val ownIdToDlink = mutableMapOf<String, String>()
        val ownIds = paired.values.map { it.first }.distinct()
        for (batch in ownIds.chunked(50)) {
            val metaUrl = "$winOrigin/api/filemetas?fsids=${URLEncoder.encode("[${batch.joinToString(",")}]", "UTF-8")}&dlink=1&thumb=1&extra=1&needmedia=1&detail=1&app_id=250528&web=1&channel=dubox&clienttype=0"
            runCatching {
                tbClient.newCall(buildReq(metaUrl, "$winOrigin/main").get().build()).execute().use { mr ->
                    val infoArr = jsonParser.parseToJsonElement(mr.body?.string().orEmpty()).jsonObject["info"]?.jsonArray
                        ?: return@use
                    for (el in infoArr) {
                        val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                        val fId = obj["fs_id"]?.jsonPrimitive?.contentOrNull
                            ?: obj["fs_id"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
                        val dl = obj["dlink"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (fId.isNotBlank() && dl.isNotBlank()) {
                            ownIdToDlink[fId] = dl
                        }
                    }
                }
            }
        }

        val dlinks = mutableMapOf<String, String>()
        val m3u8Urls = mutableMapOf<String, String>()
        val entries = paired.entries.toList()
        entries.forEachIndexed { idx, (origFsId, ownPair) ->
            val (ownFsId, ownPath) = ownPair
            var bestDl = ownIdToDlink[ownFsId].orEmpty()
            if (idx < 2) {
                val encPath = URLEncoder.encode(ownPath, "UTF-8")
                val locateUrl = "$winOrigin/rest/2.0/pcs/file?method=locatedownload&path=$encPath&ver=2&dtype=0&esl=0&ehps=0&app_id=250528&web=1&channel=dubox&clienttype=0"
                val locateFirstUrl = runCatching {
                    tbClient.newCall(buildReq(locateUrl, "$winOrigin/main").get().build()).execute().use { lr ->
                        val lObj = jsonParser.parseToJsonElement(lr.body?.string().orEmpty()).jsonObject
                        val urlsArr = lObj["urls"]?.jsonArray
                        urlsArr?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    }
                }.getOrNull()
                if (!locateFirstUrl.isNullOrBlank()) {
                    bestDl = locateFirstUrl
                }
                for (q in listOf("M3U8_AUTO_1080", "M3U8_AUTO_720", "M3U8_AUTO_480", "M3U8_AUTO_360")) {
                    var streamUrl = "$winOrigin/api/streaming?path=$encPath&type=$q&app_id=250528&web=1&channel=dubox&clienttype=0&vip=2"
                    val hit = runCatching {
                        tbClient.newCall(buildReq(streamUrl, "$winOrigin/main").header("Origin", winOrigin).get().build()).execute().use { sr ->
                            val raw = sr.body?.string().orEmpty()
                            if (sr.isSuccessful && raw.trimStart().startsWith("#EXTM3U")) {
                                true
                            } else {
                                val adToken = runCatching {
                                    jsonParser.parseToJsonElement(raw).jsonObject["adToken"]?.jsonPrimitive?.contentOrNull
                                }.getOrNull()
                                if (!adToken.isNullOrBlank()) {
                                    val withAd = "$streamUrl&adToken=${URLEncoder.encode(adToken, "UTF-8")}"
                                    tbClient.newCall(buildReq(withAd, "$winOrigin/main").header("Origin", winOrigin).get().build()).execute().use { ar ->
                                        if (ar.isSuccessful && ar.body?.string().orEmpty().trimStart().startsWith("#EXTM3U")) {
                                            streamUrl = withAd
                                            true
                                        } else false
                                    }
                                } else false
                            }
                        }
                    }.getOrDefault(false)
                    if (hit) {
                        m3u8Urls[origFsId] = streamUrl
                        break
                    }
                }
            } else {
                val encPath = URLEncoder.encode(ownPath, "UTF-8")
                m3u8Urls[origFsId] = "$winOrigin/api/streaming?path=$encPath&type=M3U8_AUTO_720&app_id=250528&web=1&channel=dubox&clienttype=0&vip=2"
            }
            if (bestDl.isNotBlank()) {
                dlinks[origFsId] = bestDl
            }
        }
        if (dlinks.isEmpty() && m3u8Urls.isEmpty()) return null
        return TeraBoxAuthTransferResult(winOrigin, dlinks, m3u8Urls)
    }

    private fun resolveTeraBox(url: String, ndusCookie: String, context: Context? = null): ProbeResult {
        val cleanNdus = ndusCookie.trim().removePrefix("ndus=").removePrefix("NDUS=").trim()
        val jar = MemoryCookieJar()
        val importedCookies = linkedMapOf<String, String>()
        if (context != null) {
            importedCookies.putAll(TeraBoxWebResolver.collectWebViewCookies())
        }
        if (importedCookies["browserid"].isNullOrBlank()) {
            val rndBytes = ByteArray(44).also { java.security.SecureRandom().nextBytes(it) }
            importedCookies["browserid"] = java.util.Base64.getEncoder().encodeToString(rndBytes)
        }
        if (importedCookies["lang"].isNullOrBlank()) {
            importedCookies["lang"] = "en"
        }
        if (cleanNdus.isNotBlank()) {
            importedCookies["ndus"] = cleanNdus
        }

        val tbClient = httpClient.newBuilder()
            .cookieJar(jar)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()

        fun buildReq(targetUrl: String, referer: String? = null): Request.Builder {
            val mergedCookies = linkedMapOf<String, String>()
            mergedCookies.putAll(importedCookies)
            val jarStr = jar.cookieHeaderFor(targetUrl, cleanNdus)
            if (jarStr.isNotBlank()) {
                jarStr.split(";").forEach { part ->
                    val eq = part.indexOf('=')
                    if (eq > 0) {
                        val k = part.substring(0, eq).trim()
                        val v = part.substring(eq + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) mergedCookies[k] = v
                    }
                }
            }
            val b = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, text/html, text/plain, */*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", mergedCookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            if (!referer.isNullOrBlank()) b.header("Referer", referer)
            return b
        }

        var finalUrl = url
        var body = ""
        runCatching {
            tbClient.newCall(buildReq(url).get().build()).execute().use { resp ->
                finalUrl = resp.request.url.toString()
                body = resp.body?.string().orEmpty()
            }
        }

        val parsedFinal = finalUrl.toHttpUrlOrNull() ?: url.toHttpUrlOrNull()
        var origin = parsedFinal?.let { "${it.scheme}://${it.host}" } ?: "https://dm.1024tera.com"
        var surl = extractTeraBoxSurl(finalUrl) ?: extractTeraBoxSurl(url)
        if (surl == null && body.isNotBlank()) {
            surl = Regex("""(?:surl=|/s/)([A-Za-z0-9_-]{8,})""").find(body)?.groupValues?.getOrNull(1)
        }
        if (surl.isNullOrBlank()) {
            throw IllegalStateException("Could not extract TeraBox share ID (surl) from link")
        }

        var (jsToken, logid, yunMeta) = extractTeraBoxTokens(body)
        val mirrorOrigins = if (body.isBlank()) {
            teraboxMirrors
        } else {
            (listOf(origin) + teraboxMirrors).distinct()
        }
        if (body.isBlank()) {
            origin = mirrorOrigins.first()
            finalUrl = "$origin/s/$surl"
        }
        val mutableMeta = yunMeta.toMutableMap()
        val wapShort = if (surl.startsWith("1") && surl.length > 8) surl.drop(1) else surl

        fun warmMirrorTokens(mOrig: String): Boolean {
            val urls = listOf(
                "$mOrig/wap/share/filelist?surl=${URLEncoder.encode(wapShort, "UTF-8")}&clearCache=1",
                "$mOrig/sharing/link?surl=${URLEncoder.encode(surl, "UTF-8")}&clearCache=1",
            )
            for (u in urls) {
                runCatching {
                    tbClient.newCall(buildReq(u, finalUrl).get().build()).execute().use { wr ->
                        if (wr.isSuccessful) {
                            val wBody = wr.body?.string().orEmpty()
                            val (wt, wlog, wym) = extractTeraBoxTokens(wBody)
                            if (wt.isNotBlank()) jsToken = wt
                            if (wlog.isNotBlank()) logid = wlog
                            wym.forEach { (k, v) -> mutableMeta.putIfAbsent(k, v) }
                            if (body.isBlank() && wBody.isNotBlank()) {
                                origin = mOrig
                                finalUrl = wr.request.url.toString()
                            }
                        }
                    }
                }
                if (jsToken.isNotBlank()) return true
            }
            return false
        }

        if (jsToken.isBlank() || body.isBlank()) {
            for (wOrig in mirrorOrigins.take(2)) {
                if (warmMirrorTokens(wOrig)) break
            }
        }

        val surlVariants = buildList {
            add(surl)
            if (surl.startsWith("1") && surl.length > 8) add(surl.drop(1))
            else if (!surl.startsWith("1")) add("1$surl")
        }

        var sign = mutableMeta["sign"].orEmpty()
        var timestamp = mutableMeta["timestamp"].orEmpty()
        var uk = mutableMeta["uk"].orEmpty()
        var shareid = mutableMeta["shareid"].orEmpty()
        val rawItems = mutableListOf<JsonObject>()
        var lastErrno: Int? = null
        val seenDirs = HashSet<String>()

        fun absorbTokensFromJson(obj: JsonObject) {
            if (sign.isBlank()) sign = obj["sign"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (timestamp.isBlank()) timestamp = obj["timestamp"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (uk.isBlank()) uk = obj["uk"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (shareid.isBlank()) {
                shareid = obj["share_id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["shareid"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val jt = obj["jsToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (jsToken.isBlank() && jt.isNotBlank()) jsToken = jt
        }

        fun fetchDir(tOrig: String, sk: String, dirPath: String = "", root: String = "1"): JsonObject? {
            val qp = buildString {
                append("app_id=250528&web=1&channel=dubox&clienttype=0")
                append("&shorturl=${URLEncoder.encode(sk, "UTF-8")}")
                append("&by=name&order=asc&site_referer=${URLEncoder.encode(finalUrl, "UTF-8")}")
                append("&root=$root&page=1&num=100&dp-logid=$logid")
                if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
                if (dirPath.isNotBlank()) append("&dir=${URLEncoder.encode(dirPath, "UTF-8")}")
            }
            val r = buildReq("$tOrig/share/list?$qp", finalUrl)
                .header("Origin", tOrig)
                .header("X-Requested-With", "XMLHttpRequest")
                .get()
                .build()
            return runCatching {
                tbClient.newCall(r).execute().use { resp ->
                    jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                }
            }.getOrNull()
        }

        fun collectItemsRecursive(tOrig: String, sk: String, arr: JsonArray, depth: Int = 0) {
            for (entryEl in arr) {
                if (rawItems.size >= 500) return
                val entry = runCatching { entryEl.jsonObject }.getOrNull() ?: continue
                val isDir = entry["isdir"]?.jsonPrimitive?.contentOrNull == "1" ||
                    entry["isdir"]?.jsonPrimitive?.intOrNull == 1
                val subPath = entry["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (isDir && subPath.isNotBlank()) {
                    if (depth < 8 && seenDirs.size < 100 && seenDirs.add(subPath)) {
                        val sub = fetchDir(tOrig, sk, dirPath = subPath, root = "0")
                        val subArr = sub?.get("list")?.jsonArray
                        if (sub?.get("errno")?.jsonPrimitive?.intOrNull == 0 && subArr != null) {
                            collectItemsRecursive(tOrig, sk, subArr, depth + 1)
                        }
                    }
                } else {
                    rawItems.add(entry)
                }
            }
        }

        fun tryDirectApis() {
            for (candOrig in mirrorOrigins) {
                if (jsToken.isBlank()) warmMirrorTokens(candOrig)
                for (sk in surlVariants) {
                    val data = fetchDir(candOrig, sk, root = "1") ?: continue
                    val errno = data["errno"]?.jsonPrimitive?.intOrNull
                    val listArr = data["list"]?.jsonArray
                    if (errno == 0 && listArr != null && listArr.isNotEmpty()) {
                        origin = candOrig
                        if (body.isBlank()) finalUrl = "$candOrig/s/$surl"
                        absorbTokensFromJson(data)
                        collectItemsRecursive(candOrig, sk, listArr)
                        if (rawItems.isNotEmpty()) break
                    }
                    lastErrno = errno ?: lastErrno
                }
                if (rawItems.isNotEmpty()) break
            }

            // Enrich tokens / items via /share/tplconfig
            if (sign.isBlank() || timestamp.isBlank() || shareid.isBlank() || uk.isBlank()) {
                for (sk in surlVariants) {
                    val tUrl = buildString {
                        append("$origin/share/tplconfig?app_id=250528&shorturl=${URLEncoder.encode(sk, "UTF-8")}")
                        append("&web=1&channel=dubox&clienttype=0&dp-logid=$logid")
                        if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
                    }
                    val tObj = runCatching {
                        tbClient.newCall(buildReq(tUrl, finalUrl).header("Origin", origin).get().build())
                            .execute().use { tr ->
                                jsonParser.parseToJsonElement(tr.body?.string().orEmpty()).jsonObject
                            }
                    }.getOrNull() ?: continue
                    val infoNode = runCatching { tObj["data"]?.jsonObject }.getOrNull() ?: tObj
                    absorbTokensFromJson(infoNode)
                    if (sign.isNotBlank() && timestamp.isNotBlank() && shareid.isNotBlank() && uk.isNotBlank()) break
                }
            }

            // Fallback or token enrichment via /api/shorturlinfo
            if (rawItems.isEmpty() || sign.isBlank() || timestamp.isBlank() || shareid.isBlank() || uk.isBlank()) {
                for (iOrig in mirrorOrigins) {
                    for (sk in surlVariants) {
                        val infoUrl = buildString {
                            append("$iOrig/api/shorturlinfo?app_id=250528&shorturl=${URLEncoder.encode(sk, "UTF-8")}")
                            append("&root=1&web=1&channel=dubox&clienttype=0&t=${System.currentTimeMillis() / 1000}&dp-logid=$logid")
                            if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
                        }
                        val d2 = runCatching {
                            tbClient.newCall(buildReq(infoUrl, finalUrl).header("Origin", iOrig).get().build())
                                .execute().use { resp ->
                                    jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                                }
                        }.getOrNull() ?: continue
                        if (d2["errno"]?.jsonPrimitive?.intOrNull == 0) {
                            origin = iOrig
                            absorbTokensFromJson(d2)
                            if (rawItems.isEmpty()) {
                                d2["list"]?.jsonArray?.let { collectItemsRecursive(iOrig, sk, it) }
                            }
                            if (rawItems.isNotEmpty() && sign.isNotBlank() && timestamp.isNotBlank()) break
                        } else {
                            lastErrno = d2["errno"]?.jsonPrimitive?.intOrNull ?: lastErrno
                        }
                    }
                    if (rawItems.isNotEmpty() && sign.isNotBlank() && timestamp.isNotBlank()) break
                }
            }
        }

        tryDirectApis()

        // WebView Chromium fallback when anonymous HTTP requests hit verification or Cloudflare
        if (rawItems.isEmpty() && context != null) {
            val capture = runCatching {
                runBlocking { TeraBoxWebResolver.solveSharePage(context, url, surl) }
            }.getOrNull()
            if (capture != null) {
                capture.cookies.forEach { (k, v) -> importedCookies[k] = v }
                if (capture.finalUrl.startsWith("http")) {
                    finalUrl = capture.finalUrl
                    capture.finalUrl.toHttpUrlOrNull()?.let { origin = "${it.scheme}://${it.host}" }
                }
                if (capture.html.isNotBlank()) {
                    val (wt, wlog, wym) = extractTeraBoxTokens(capture.html)
                    if (wt.isNotBlank()) jsToken = wt
                    if (wlog.isNotBlank()) logid = wlog
                    if (sign.isBlank()) sign = wym["sign"].orEmpty()
                    if (timestamp.isBlank()) timestamp = wym["timestamp"].orEmpty()
                    if (uk.isBlank()) uk = wym["uk"].orEmpty()
                    if (shareid.isBlank()) shareid = wym["shareid"].orEmpty()
                }
                for (rawPayload in capture.apiPayloads) {
                    val pObj = runCatching { jsonParser.parseToJsonElement(rawPayload).jsonObject }.getOrNull() ?: continue
                    absorbTokensFromJson(pObj)
                    val pList = pObj["list"]?.jsonArray ?: pObj["file_list"]?.jsonArray
                    if (rawItems.isEmpty() && pList != null && pList.isNotEmpty()) {
                        pList.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                            .filter {
                                it["isdir"]?.jsonPrimitive?.contentOrNull != "1" &&
                                    (it["isdir"]?.jsonPrimitive?.intOrNull ?: 0) == 0 &&
                                    !it["server_filename"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
                            }
                            .forEach { rawItems.add(it) }
                    }
                }
                if (rawItems.isEmpty()) {
                    tryDirectApis()
                }
            }
        }

        if (rawItems.isEmpty()) {
            val codeText = lastErrno?.toString() ?: "verify"
            throw IllegalStateException(
                "TeraBox blocked anonymous access for this link (code=$codeText). Try opening it in the Site Video Scanner tab or retry shortly."
            )
        }

        val mergedFinalCookies = linkedMapOf<String, String>().apply {
            putAll(importedCookies)
            jar.cookieHeaderFor(finalUrl, cleanNdus).split(";").forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val k = part.substring(0, eq).trim()
                    val v = part.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) put(k, v)
                }
            }
        }
        val randskVal = mergedFinalCookies["randsk"]?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        } ?: finalUrl.toHttpUrlOrNull()?.queryParameter("randsk").orEmpty()

        val cookieHdr = mergedFinalCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val reqHeaders = buildMap {
            put("Referer", finalUrl)
            put("User-Agent", USER_AGENT)
            if (cookieHdr.isNotBlank()) put("Cookie", cookieHdr)
        }

        // Batch /share/download across mirrors for all discovered fs_ids cleanly
        val dlinkMap = mutableMapOf<String, String>()
        if (sign.isNotBlank() && timestamp.isNotBlank() && shareid.isNotBlank() && uk.isNotBlank()) {
            val extraParam = if (randskVal.isNotBlank()) {
                "&extra=${URLEncoder.encode("""{"sekey":"$randskVal"}""", "UTF-8")}"
            } else ""
            val allIds = rawItems.mapNotNull {
                it["fs_id"]?.jsonPrimitive?.contentOrNull
                    ?: it["fs_id"]?.jsonPrimitive?.longOrNull?.toString()
            }.filter { it.isNotBlank() }.distinct()
            for (batch in allIds.chunked(50)) {
                val fidParam = "[${batch.joinToString(",")}]"
                var batchDone = false
                for (dlOrig in mirrorOrigins.take(2)) {
                    val dlUrl = buildString {
                        append("$dlOrig/share/download?app_id=250528&web=1&channel=dubox&clienttype=0&product=share")
                        if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
                        append("&dp-logid=$logid&primaryid=$shareid&uk=$uk&sign=$sign&timestamp=$timestamp&fid_list=${URLEncoder.encode(fidParam, "UTF-8")}$extraParam")
                    }
                    for (usePost in listOf(true, false)) {
                        val reqB = buildReq(dlUrl, finalUrl).header("Origin", dlOrig)
                        val req = if (usePost) {
                            reqB.post(FormBody.Builder().add("fid_list", fidParam).build()).build()
                        } else {
                            reqB.get().build()
                        }
                        val ok = runCatching {
                            tbClient.newCall(req).execute().use { dr ->
                                val dObj = jsonParser.parseToJsonElement(dr.body?.string().orEmpty()).jsonObject
                                val singleDlink = dObj["dlink"]?.jsonPrimitive?.contentOrNull
                                val arr = dObj["list"]?.jsonArray
                                if (arr != null && arr.isNotEmpty()) {
                                    for (el in arr) {
                                        val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                                        val fId = obj["fs_id"]?.jsonPrimitive?.contentOrNull
                                            ?: obj["fs_id"]?.jsonPrimitive?.longOrNull?.toString()
                                            ?: batch.firstOrNull()
                                        val dl = obj["dlink"]?.jsonPrimitive?.contentOrNull
                                        if (!fId.isNullOrBlank() && !dl.isNullOrBlank()) {
                                            dlinkMap[fId] = dl
                                        }
                                    }
                                    if (dlinkMap.isNotEmpty()) {
                                        origin = dlOrig
                                        true
                                    } else false
                                } else if (!singleDlink.isNullOrBlank() && batch.size == 1) {
                                    dlinkMap[batch.first()] = singleDlink
                                    origin = dlOrig
                                    true
                                } else false
                            }
                        }.getOrDefault(false)
                        if (ok) {
                            batchDone = true
                            break
                        }
                    }
                    if (batchDone) break
                }
            }
        }

        // When an authenticated session is available and share download failed (or to unlock full-length streams),
        // transfer via TeraBox drive tmp directory and resolve full locatedownload + /api/streaming URLs.
        val hasNdusAuth = !mergedFinalCookies["ndus"].isNullOrBlank()
        var authTransfer: TeraBoxAuthTransferResult? = null
        if (hasNdusAuth && (dlinkMap.isEmpty() || rawItems.isNotEmpty())) {
            val initBds = mutableMeta["bdstoken"].orEmpty()
            val needsTransfer = dlinkMap.isEmpty() || run {
                val firstFid = rawItems.firstOrNull()?.let {
                    it["fs_id"]?.jsonPrimitive?.contentOrNull ?: it["fs_id"]?.jsonPrimitive?.longOrNull?.toString()
                }.orEmpty()
                val dl0 = dlinkMap[firstFid].orEmpty()
                if (dl0.isBlank()) true else {
                    val (testCdn, testHdrs) = resolveTeraBoxDownloadSource(dl0, reqHeaders)
                    !runCatching {
                        val rb = Request.Builder().url(testCdn).header("Range", "bytes=0-127")
                        testHdrs.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                        httpClient.newCall(rb.build()).execute().use { dr ->
                            val ct = dr.header("Content-Type").orEmpty().lowercase()
                            val bytes = dr.body?.bytes() ?: ByteArray(0)
                            val head = String(bytes, Charsets.UTF_8).trimStart()
                            (dr.isSuccessful || dr.code == 206) &&
                                bytes.isNotEmpty() &&
                                "html" !in ct &&
                                "json" !in ct &&
                                !head.startsWith("{") &&
                                !head.startsWith("<") &&
                                !head.startsWith("#EXTM3U")
                        }
                    }.getOrDefault(false)
                }
            }
            if (needsTransfer) {
                authTransfer = resolveTeraBoxAuthenticatedViaTransfer(
                    tbClient = tbClient,
                    buildReq = ::buildReq,
                    mirrorOrigins = mirrorOrigins,
                    refererUrl = finalUrl,
                    uk = uk,
                    shareid = shareid,
                    jsToken = jsToken,
                    logid = logid,
                    rawItems = rawItems,
                    initialBdstoken = initBds,
                )
                authTransfer?.dlinks?.forEach { (k, v) ->
                    if (v.isNotBlank()) dlinkMap.putIfAbsent(k, v)
                }
            }
        }

        val resolved = mutableListOf<PlaylistEntry>()
        var firstUrl = ""
        var firstName = "terabox_file"
        var firstSize: Long? = null
        var firstThumb: String? = null
        var firstDirect = false
        var firstAltStream: String? = null
        var firstHeaders: Map<String, String> = reqHeaders

        val videoExts = setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "flv", "ts", "3gp", "")
        rawItems.forEachIndexed { idx, entry ->
            val fsId = entry["fs_id"]?.jsonPrimitive?.contentOrNull
                ?: entry["fs_id"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
            var dlink = dlinkMap[fsId].orEmpty().ifBlank {
                entry["dlink"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val fname = sanitizeFilename(entry["server_filename"]?.jsonPrimitive?.contentOrNull ?: "terabox_file")
            val sz = entry["size"]?.jsonPrimitive?.longOrNull
            val thumb = entry["thumbs"]?.jsonObject?.let { th ->
                th["url3"]?.jsonPrimitive?.contentOrNull
                    ?: th["url2"]?.jsonPrimitive?.contentOrNull
                    ?: th["url1"]?.jsonPrimitive?.contentOrNull
            }
            val extLower = fname.substringAfterLast('.', "").lowercase()
            val canStreamM3u8 = extLower in videoExts &&
                fsId.isNotBlank() && sign.isNotBlank() && timestamp.isNotBlank() && shareid.isNotBlank() && uk.isNotBlank()

            val deterministicM3u8 = authTransfer?.m3u8Urls?.get(fsId) ?: if (canStreamM3u8) {
                buildString {
                    append("$origin/share/streaming?uk=$uk&shareid=$shareid&type=M3U8_AUTO_720&fid=$fsId")
                    append("&sign=$sign&timestamp=$timestamp")
                    if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
                    append("&esl=1&isplayer=1&ehps=1&clienttype=0&app_id=250528&web=1&channel=dubox&dp-logid=$logid")
                }
            } else null

            var itemUrl = ""
            var isItemDirect = false
            var itemHdrs: Map<String, String> = reqHeaders
            if (dlink.isNotBlank() && "share/streaming" !in dlink.lowercase() && "m3u8_auto" !in dlink.lowercase()) {
                if (idx < 2) {
                    val (cdnUrl, cdnHdrs) = resolveTeraBoxDownloadSource(dlink, reqHeaders)
                    val validDirect = runCatching {
                        val rb = Request.Builder().url(cdnUrl).header("Range", "bytes=0-127")
                        cdnHdrs.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                        httpClient.newCall(rb.build()).execute().use { dr ->
                            val ct = dr.header("Content-Type").orEmpty().lowercase()
                            val bytes = dr.body?.bytes() ?: ByteArray(0)
                            val head = String(bytes, Charsets.UTF_8).trimStart()
                            (dr.isSuccessful || dr.code == 206) &&
                                bytes.isNotEmpty() &&
                                "html" !in ct &&
                                "json" !in ct &&
                                !head.startsWith("{") &&
                                !head.startsWith("<") &&
                                !head.startsWith("#EXTM3U")
                        }
                    }.getOrDefault(false)
                    if (validDirect) {
                        dlink = cdnUrl
                        itemUrl = cdnUrl
                        itemHdrs = cdnHdrs
                        isItemDirect = true
                    }
                } else {
                    itemUrl = dlink
                    isItemDirect = true
                }
            }

            var verifiedM3u8: String? = deterministicM3u8
            val authStreamHit = authTransfer?.m3u8Urls?.get(fsId)
            if (!authStreamHit.isNullOrBlank()) {
                verifiedM3u8 = authStreamHit
                if (!isItemDirect) {
                    itemUrl = authStreamHit
                    isItemDirect = false
                }
            } else if (!isItemDirect && canStreamM3u8 && idx < 2) {
                outer@ for (sOrig in mirrorOrigins.take(2)) {
                    for (q in listOf("M3U8_AUTO_720", "M3U8_AUTO_480", "M3U8_AUTO_360")) {
                        val sUrl = buildString {
                            append("$sOrig/share/streaming?uk=$uk&shareid=$shareid&type=$q&fid=$fsId")
                            append("&sign=$sign&timestamp=$timestamp")
                            if (jsToken.isNotBlank()) append("&jsToken=${URLEncoder.encode(jsToken, "UTF-8")}")
                            append("&esl=1&isplayer=1&ehps=1&clienttype=0&app_id=250528&web=1&channel=dubox&dp-logid=$logid")
                        }
                        val ok = runCatching {
                            tbClient.newCall(buildReq(sUrl, finalUrl).header("Origin", sOrig).get().build()).execute().use { sr ->
                                sr.isSuccessful && sr.body?.string().orEmpty().trimStart().startsWith("#EXTM3U")
                            }
                        }.getOrDefault(false)
                        if (ok) {
                            origin = sOrig
                            verifiedM3u8 = sUrl
                            itemUrl = sUrl
                            isItemDirect = false
                            break@outer
                        }
                    }
                }
            }

            if (itemUrl.isBlank() && dlink.isNotBlank()) {
                itemUrl = dlink
                isItemDirect = "share/streaming" !in dlink.lowercase() && "m3u8_auto" !in dlink.lowercase()
            } else if (itemUrl.isBlank() && !verifiedM3u8.isNullOrBlank()) {
                itemUrl = verifiedM3u8
                isItemDirect = false
            }

            if (itemUrl.isNotBlank()) {
                val outName = if (!isItemDirect && extLower in videoExts && !fname.endsWith(".mp4", ignoreCase = true)) {
                    "${fname.substringBeforeLast('.')}.mp4"
                } else {
                    fname
                }
                if (firstUrl.isBlank()) {
                    firstUrl = itemUrl
                    firstName = outName
                    firstSize = sz
                    firstThumb = thumb
                    firstDirect = isItemDirect
                    firstAltStream = verifiedM3u8
                    firstHeaders = itemHdrs
                }
                val rawPath = entry["path"]?.jsonPrimitive?.contentOrNull.orEmpty().trim('/')
                val relFolder = rawPath.substringBeforeLast('/', "")
                    .split('/')
                    .filter { it.isNotBlank() && it != "." && it != ".." }
                    .joinToString("/")
                resolved.add(
                    PlaylistEntry(
                        id = fsId.ifBlank { outName },
                        title = outName,
                        url = itemUrl,
                        filesize = sz,
                        thumbnail = thumb,
                        alternateStreamUrl = verifiedM3u8,
                        requestHeaders = itemHdrs,
                        isDirect = isItemDirect,
                        folderPath = relFolder,
                    )
                )
            }
        }

        if (resolved.isEmpty()) {
            throw IllegalStateException(
                "Could not resolve a direct download or stream link for this TeraBox file. Try Site Video Scanner for verification-gated links."
            )
        }

        return ProbeResult(
            kind = if (firstDirect) "direct" else "video",
            url = firstUrl,
            sourceUrl = url,
            title = if (resolved.size > 1) "TeraBox (${resolved.size} files)" else firstName.substringBeforeLast('.'),
            filename = firstName,
            filesize = firstSize,
            thumbnail = firstThumb,
            extractor = "TeraBox",
            isPlaylist = resolved.size > 1,
            playlistEntries = resolved,
            supportsResume = firstDirect,
            directUrl = if (firstDirect) firstUrl else null,
            alternateStreamUrl = firstAltStream,
            requestHeaders = firstHeaders,
        )
    }

    private val gofileWtSalts = listOf("12af056dacea0b", "gf2026x")
    private const val GOFILE_TOKEN_TTL_MS = 6L * 60L * 60L * 1000L
    @Volatile
    private var cachedGofileToken: String? = null
    @Volatile
    private var cachedGofileTokenMs: Long = 0L

    @Synchronized
    private fun obtainGofileToken(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        val existing = cachedGofileToken
        if (!forceRefresh && !existing.isNullOrBlank() && (now - cachedGofileTokenMs) < GOFILE_TOKEN_TTL_MS) {
            return existing
        }
        val accReq = Request.Builder()
            .url("https://api.gofile.io/accounts")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .header("User-Agent", USER_AGENT)
            .header("Content-Type", "application/json")
            .build()
        httpClient.newCall(accReq).execute().use { resp ->
            if (resp.code == 429) {
                if (!existing.isNullOrBlank()) return existing
                throw IllegalStateException("Gofile rate limit reached — please wait a few seconds and retry.")
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("Gofile API unavailable (HTTP ${resp.code}). Please try again shortly.")
            }
            val root = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val tok = root["data"]?.jsonObject?.get("token")?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("Could not initialize Gofile session.")
            cachedGofileToken = tok
            cachedGofileTokenMs = now
            return tok
        }
    }

    internal fun computeGofileWebsiteToken(
        userAgent: String,
        accountToken: String,
        epochSeconds: Long = System.currentTimeMillis() / 1000L,
        salt: String = gofileWtSalts.first(),
        language: String = "en-US",
    ): String {
        val timeSlot = epochSeconds / 14400L
        val raw = "$userAgent::$language::$accountToken::$timeSlot::$salt"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    internal fun naturalSortKey(text: String): String {
        return Regex("""\d+""").replace(text.lowercase()) { m ->
            m.value.padStart(10, '0')
        }
    }

    private fun resolveGoFile(url: String): ProbeResult {
        val contentId = Regex("""gofile\.io/d/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.getOrNull(1)
            ?: throw IllegalStateException("Invalid Gofile share link.")

        var token = obtainGofileToken(forceRefresh = false)
        var reqHdrs = mapOf(
            "Cookie" to "accountToken=$token",
            "Referer" to "https://gofile.io/",
            "User-Agent" to USER_AGENT,
        )
        var activeSalt = gofileWtSalts.first()
        var rootError: String? = null
        var tokenRefreshed = false
        val collected = mutableListOf<PlaylistEntry>()
        val visitedFolders = HashSet<String>()
        var rootName = "Gofile"

        fun fetchGofileFolderPage(folderId: String, page: Int): JsonObject? {
            val saltsToTry = (listOf(activeSalt) + gofileWtSalts).distinct()
            for (salt in saltsToTry) {
                var rateRetried = false
                while (true) {
                    val wt = computeGofileWebsiteToken(USER_AGENT, token, salt = salt)
                    val apiUrl = "https://api.gofile.io/contents/$folderId?page=$page&pageSize=1000&sortField=name&sortDirection=1"
                    val req = Request.Builder()
                        .url(apiUrl)
                        .header("Authorization", "Bearer $token")
                        .header("User-Agent", USER_AGENT)
                        .header("X-Website-Token", wt)
                        .header("X-BL", "en-US")
                        .header("Referer", "https://gofile.io/")
                        .header("Origin", "https://gofile.io")
                        .build()
                    var httpCode = 0
                    val obj = runCatching {
                        httpClient.newCall(req).execute().use { resp ->
                            httpCode = resp.code
                            val raw = resp.body?.string().orEmpty()
                            if (raw.isBlank()) return@use null
                            jsonParser.parseToJsonElement(raw).jsonObject
                        }
                    }.getOrNull()
                    if (httpCode == 429 && !rateRetried) {
                        rateRetried = true
                        Thread.sleep(750)
                        continue
                    }
                    if (httpCode == 429) {
                        rootError = "error-rateLimit"
                        return null
                    }
                    if (httpCode == 401 && !tokenRefreshed && obj?.get("status")?.jsonPrimitive?.contentOrNull == "error-notAuthorized") {
                        tokenRefreshed = true
                        token = obtainGofileToken(forceRefresh = true)
                        reqHdrs = mapOf(
                            "Cookie" to "accountToken=$token",
                            "Referer" to "https://gofile.io/",
                            "User-Agent" to USER_AGENT,
                        )
                        continue
                    }
                    val status = obj?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (status == "ok") {
                        activeSalt = salt
                        return obj?.get("data")?.jsonObject
                    }
                    if (status == "error-notFound" || status == "error-passwordRequired") {
                        rootError = status
                        return null
                    }
                    if (status == "error-notPremium") {
                        rootError = status
                        break
                    }
                    if (status == "error-rateLimit" && !rateRetried) {
                        rateRetried = true
                        Thread.sleep(750)
                        continue
                    }
                    if (status.isNotBlank()) {
                        rootError = status
                    } else if (httpCode >= 500) {
                        rootError = "http-$httpCode"
                    }
                    break
                }
            }
            return null
        }

        fun walkGoFileFolder(folderId: String, relPath: String, depth: Int) {
            if (depth > 6 || collected.size >= 500 || !visitedFolders.add(folderId)) return
            var page = 1
            var totalChildrenSeen = 0
            while (page <= 10 && collected.size < 500) {
                val dataObj = fetchGofileFolderPage(folderId, page) ?: break
                if (depth == 0 && page == 1) {
                    dataObj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { rootName = it }
                    if (dataObj["passwordStatus"]?.jsonPrimitive?.contentOrNull == "passwordRequired") {
                        rootError = "error-passwordRequired"
                        return
                    }
                    if (dataObj["type"]?.jsonPrimitive?.contentOrNull == "file") {
                        val link = dataObj["link"]?.jsonPrimitive?.contentOrNull
                        if (!link.isNullOrBlank()) {
                            val fn = sanitizeFilename(dataObj["name"]?.jsonPrimitive?.contentOrNull ?: "gofile_file")
                            collected.add(
                                PlaylistEntry(
                                    id = dataObj["id"]?.jsonPrimitive?.contentOrNull ?: fn,
                                    title = fn,
                                    url = link,
                                    filesize = dataObj["size"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L },
                                    thumbnail = dataObj["thumbnail"]?.jsonPrimitive?.contentOrNull,
                                    requestHeaders = reqHdrs,
                                    isDirect = true,
                                    folderPath = relPath,
                                )
                            )
                        }
                        return
                    }
                }
                val children = dataObj["children"]?.jsonObject ?: break
                if (children.isEmpty()) break
                totalChildrenSeen += children.size
                val subFolders = mutableListOf<Pair<String, String>>()
                for (el in children.values) {
                    if (collected.size >= 500) break
                    val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                    val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val childName = sanitizeFilename(obj["name"]?.jsonPrimitive?.contentOrNull ?: "file")
                    if (type == "folder") {
                        val subId = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                        val nextPath = if (relPath.isBlank()) childName else "$relPath/$childName"
                        subFolders.add(subId to nextPath)
                    } else if (type == "file") {
                        val link = obj["link"]?.jsonPrimitive?.contentOrNull ?: continue
                        val sz = obj["size"]?.jsonPrimitive?.longOrNull
                        val thumb = obj["thumbnail"]?.jsonPrimitive?.contentOrNull
                        collected.add(
                            PlaylistEntry(
                                id = obj["id"]?.jsonPrimitive?.contentOrNull ?: childName,
                                title = childName,
                                url = link,
                                filesize = sz?.takeIf { it > 0L },
                                thumbnail = thumb,
                                requestHeaders = reqHdrs,
                                isDirect = true,
                                folderPath = relPath,
                            )
                        )
                    }
                }
                subFolders.sortedBy { naturalSortKey(it.second) }.forEach { (subId, nextPath) ->
                    walkGoFileFolder(subId, nextPath, depth + 1)
                }
                val reportedCount = dataObj["childrenCount"]?.jsonPrimitive?.intOrNull ?: totalChildrenSeen
                val hasNext = dataObj["hasNextPage"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
                if (!hasNext && totalChildrenSeen >= reportedCount) break
                page++
            }
        }

        walkGoFileFolder(contentId, "", 0)
        if (collected.isEmpty()) {
            val msg = when {
                rootError == "error-passwordRequired" -> "This Gofile share is password-protected."
                rootError == "error-notFound" -> "Gofile folder or file was deleted or does not exist (verify the share link)."
                rootError == "error-rateLimit" -> "Gofile rate limit reached — please wait a few seconds and retry."
                rootError == "error-notPremium" -> "Gofile rejected the session token — please retry shortly."
                rootError != null -> "Could not load Gofile share ($rootError)."
                else -> "No downloadable files found in this Gofile share."
            }
            throw IllegalStateException(msg)
        }
        val sorted = collected.sortedWith(compareBy({ naturalSortKey(it.folderPath) }, { naturalSortKey(it.title) }))
        val first = sorted.first()
        val totalSize = sorted.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum()
        val folderCount = sorted.map { it.folderPath }.filter { it.isNotBlank() }.distinct().size
        val summaryTitle = when {
            sorted.size == 1 -> first.title.substringBeforeLast('.')
            folderCount > 0 -> "$rootName ($folderCount folders · ${sorted.size} files)"
            else -> "$rootName (${sorted.size} files)"
        }
        return ProbeResult(
            kind = if (sorted.size == 1 && first.title.substringAfterLast('.', "").lowercase() in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "mp3", "m4a")) "video" else "direct",
            url = first.url,
            sourceUrl = url,
            title = summaryTitle,
            filename = first.title,
            filesize = totalSize ?: first.filesize,
            thumbnail = first.thumbnail,
            extractor = "gofile",
            isPlaylist = sorted.size > 1,
            playlistEntries = sorted,
            supportsResume = true,
            directUrl = first.url,
            requestHeaders = reqHdrs,
        )
    }

    private fun resolveMediaFire(url: String): ProbeResult? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath
        // 1. Folder share: https://www.mediafire.com/folder/<folderKey>[/...]
        val folderKey = Regex("""/folder/([A-Za-z0-9]+)""").find(path)?.groupValues?.getOrNull(1)
        if (!folderKey.isNullOrBlank()) {
            return resolveMediaFireFolder(url, folderKey)
        }
        // 2. Single file share
        return resolveMediaFireFile(url)
    }

    private fun resolveMediaFireFolder(sourceUrl: String, rootKey: String): ProbeResult? {
        val entries = mutableListOf<PlaylistEntry>()
        val visited = HashSet<String>()
        var rootName = "MediaFire Folder"

        fun fetchFolderName(key: String): String? = runCatching {
            val infoUrl = "https://www.mediafire.com/api/1.5/folder/get_info.php?folder_key=$key&response_format=json"
            fastHttpClient.newCall(Request.Builder().url(infoUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val obj = jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                obj["response"]?.jsonObject?.get("folder_info")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
            }
        }.getOrNull()

        fun walkFolder(key: String, relPath: String, depth: Int) {
            if (depth > 5 || entries.size >= 250 || !visited.add(key)) return
            // Files (paginated)
            var chunk = 1
            while (chunk <= 5 && entries.size < 250) {
                val apiUrl = "https://www.mediafire.com/api/1.5/folder/get_content.php?folder_key=$key&content_type=files&chunk=$chunk&chunk_size=100&response_format=json"
                val content = runCatching {
                    fastHttpClient.newCall(Request.Builder().url(apiUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                        if (!r.isSuccessful) return@use null
                        jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["response"]
                            ?.jsonObject?.get("folder_content")?.jsonObject
                    }
                }.getOrNull() ?: break
                val files = content["files"]?.jsonArray.orEmpty()
                if (files.isEmpty()) break
                for (el in files) {
                    if (entries.size >= 250) break
                    val fo = runCatching { el.jsonObject }.getOrNull() ?: continue
                    val qk = fo["quickkey"]?.jsonPrimitive?.contentOrNull ?: continue
                    val fn = sanitizeFilename(fo["filename"]?.jsonPrimitive?.contentOrNull ?: "mediafire_$qk")
                    val sz = fo["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                        ?: fo["size"]?.jsonPrimitive?.longOrNull
                    val filePage = fo["links"]?.jsonObject?.get("normal_download")?.jsonPrimitive?.contentOrNull
                        ?: "https://www.mediafire.com/file/$qk/${URLEncoder.encode(fn, "UTF-8")}/file"
                    entries.add(
                        PlaylistEntry(
                            id = qk,
                            title = fn,
                            url = filePage,
                            filesize = sz?.takeIf { it > 0L },
                            isDirect = false,
                            folderPath = relPath,
                        )
                    )
                }
                val moreChunks = content["more_chunks"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (!moreChunks.equals("yes", ignoreCase = true)) break
                chunk++
            }
            // Subfolders
            var fChunk = 1
            while (fChunk <= 3 && entries.size < 250) {
                val subApiUrl = "https://www.mediafire.com/api/1.5/folder/get_content.php?folder_key=$key&content_type=folders&chunk=$fChunk&chunk_size=100&response_format=json"
                val content = runCatching {
                    fastHttpClient.newCall(Request.Builder().url(subApiUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                        if (!r.isSuccessful) return@use null
                        jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["response"]
                            ?.jsonObject?.get("folder_content")?.jsonObject
                    }
                }.getOrNull() ?: break
                val folders = content["folders"]?.jsonArray.orEmpty()
                if (folders.isEmpty()) break
                for (el in folders) {
                    val fo = runCatching { el.jsonObject }.getOrNull() ?: continue
                    val subKey = fo["folderkey"]?.jsonPrimitive?.contentOrNull ?: continue
                    val subName = sanitizeFilename(fo["name"]?.jsonPrimitive?.contentOrNull ?: "Folder")
                    val nextPath = if (relPath.isBlank()) subName else "$relPath/$subName"
                    walkFolder(subKey, nextPath, depth + 1)
                }
                val moreChunks = content["more_chunks"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (!moreChunks.equals("yes", ignoreCase = true)) break
                fChunk++
            }
        }

        fetchFolderName(rootKey)?.takeIf { it.isNotBlank() }?.let { rootName = it }
        walkFolder(rootKey, "", 0)
        if (entries.isEmpty()) return null
        val sorted = entries.sortedWith(compareBy({ naturalSortKey(it.folderPath) }, { naturalSortKey(it.title) }))
        val first = sorted.first()
        val totalSize = sorted.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum()
        val folderCount = sorted.map { it.folderPath }.filter { it.isNotBlank() }.distinct().size
        val summaryTitle = when {
            sorted.size == 1 -> first.title.substringBeforeLast('.')
            folderCount > 0 -> "$rootName ($folderCount folders · ${sorted.size} files)"
            else -> "$rootName (${sorted.size} files)"
        }
        return ProbeResult(
            kind = "direct",
            url = sourceUrl,
            sourceUrl = sourceUrl,
            title = summaryTitle,
            filename = first.title,
            filesize = totalSize ?: first.filesize,
            extractor = "mediafire",
            isPlaylist = sorted.size > 1,
            playlistEntries = sorted,
            supportsResume = true,
            directUrl = null,
        )
    }

    private fun resolveMediaFireFile(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(
            Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            resp.body?.string().orEmpty()
        }
        val dlCandidates = buildList {
            Regex("""<a[^>]+id=["']downloadButton["'][^>]+data-scrambled-url=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { b64 ->
                    runCatching { String(Base64.decode(b64, Base64.DEFAULT)).trim() }
                        .getOrNull()?.takeIf { it.startsWith("http") }?.let { add(it) }
                }
            Regex("""<a[^>]+id=["']downloadButton["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("http") }?.let { add(it) }
            Regex("""https?://download\d*\.mediafire\.com/[^\s"'<>]+""", RegexOption.IGNORE_CASE)
                .findAll(html).forEach { add(it.value) }
        }.distinct()

        for (cand in dlCandidates) {
            probeDirectUrlSync(cand, mapOf("Referer" to url, "User-Agent" to USER_AGENT))?.let { hit ->
                return@runCatching hit.copy(sourceUrl = url, extractor = "mediafire")
            }
        }
        null
    }.getOrNull()

    private fun resolvePixeldrain(url: String): ProbeResult? = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: return@runCatching null
        val path = parsed.encodedPath
        val hostsToTry = listOf(parsed.host, "pixeldrain.dev", "pixeldrain.com").distinct()

        // List / album: https://pixeldrain.{com,dev,net}/l/<listId>
        Regex("""/l/([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)?.let { listId ->
            for (pdHost in hostsToTry) {
                val apiUrl = "https://$pdHost/api/list/$listId"
                val root = runCatching {
                    fastHttpClient.newCall(Request.Builder().url(apiUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                        if (!r.isSuccessful) null
                        else jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                    }
                }.getOrNull() ?: continue
                val title = sanitizeFilename(root["title"]?.jsonPrimitive?.contentOrNull ?: "Pixeldrain_$listId")
                val files = root["files"]?.jsonArray.orEmpty().mapNotNull { el ->
                    val fo = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                    val id = fo["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val fn = sanitizeFilename(fo["name"]?.jsonPrimitive?.contentOrNull ?: "file_$id")
                    val sz = fo["size"]?.jsonPrimitive?.longOrNull
                    PlaylistEntry(
                        id = id,
                        title = fn,
                        url = "https://$pdHost/api/file/$id?download",
                        filesize = sz?.takeIf { it > 0L },
                        thumbnail = "https://$pdHost/api/file/$id/thumbnail",
                        isDirect = true,
                    )
                }
                if (files.isNotEmpty()) {
                    val first = files.first()
                    return@runCatching ProbeResult(
                        kind = "direct",
                        url = first.url,
                        sourceUrl = url,
                        title = if (files.size > 1) "$title (${files.size} files)" else first.title.substringBeforeLast('.'),
                        filename = first.title,
                        filesize = files.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum(),
                        thumbnail = first.thumbnail,
                        extractor = "pixeldrain",
                        isPlaylist = files.size > 1,
                        playlistEntries = files,
                        supportsResume = true,
                        directUrl = first.url,
                    )
                }
            }
            return@runCatching null
        }

        // Single file: /u/<id> or /api/file/<id>
        val fileId = Regex("""/(?:u|api/file)/([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)
            ?: return@runCatching null
        for (pdHost in hostsToTry) {
            val infoObj = runCatching {
                fastHttpClient.newCall(
                    Request.Builder().url("https://$pdHost/api/file/$fileId/info").header("User-Agent", USER_AGENT).build()
                ).execute().use { r ->
                    if (r.isSuccessful) jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject else null
                }
            }.getOrNull()
            val dlUrl = "https://$pdHost/api/file/$fileId?download"
            if (infoObj != null) {
                val fn = sanitizeFilename(infoObj["name"]?.jsonPrimitive?.contentOrNull ?: "pixeldrain_$fileId")
                val sz = infoObj["size"]?.jsonPrimitive?.longOrNull
                return@runCatching ProbeResult(
                    kind = "direct",
                    url = dlUrl,
                    sourceUrl = url,
                    title = fn.substringBeforeLast('.'),
                    filename = fn,
                    filesize = sz?.takeIf { it > 0L },
                    thumbnail = "https://$pdHost/api/file/$fileId/thumbnail",
                    extractor = "pixeldrain",
                    supportsResume = true,
                    directUrl = dlUrl,
                    requestHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://$pdHost/u/$fileId"),
                )
            }
            probeDirectUrlSync(dlUrl, mapOf("User-Agent" to USER_AGENT, "Referer" to "https://$pdHost/u/$fileId"))?.let {
                return@runCatching it.copy(sourceUrl = url, extractor = "pixeldrain")
            }
        }
        null
    }.getOrNull()

    internal fun parseCineJoyRoute(url: String): Triple<String, String, Pair<Int, Int>?>? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val host = parsed.host.lowercase()
        if ("cinejoy." !in host) return null
        val path = parsed.encodedPath
        Regex("""^/(?:stream|watch)/movie/(\d+)""").find(path)?.groupValues?.getOrNull(1)?.let { id ->
            return Triple("movie", id, null)
        }
        Regex("""^/stream/tv-show/(\d+)/season/(\d+)/episode/(\d+)""").find(path)?.let { m ->
            return Triple("tv", m.groupValues[1], m.groupValues[2].toInt() to m.groupValues[3].toInt())
        }
        Regex("""^/watch/tv/(\d+)/(\d+)/(\d+)""").find(path)?.let { m ->
            return Triple("tv", m.groupValues[1], m.groupValues[2].toInt() to m.groupValues[3].toInt())
        }
        return null
    }

    internal fun resolveCineJoyEmbedCandidates(url: String): List<Pair<String, String>> {
        val (type, tmdbId, se) = parseCineJoyRoute(url) ?: return emptyList()
        val ref = "https://cinejoy.stream/"
        val rawEmbeds = if (type == "movie") {
            listOf(
                "https://vidsrc.sh/embed/movie/$tmdbId" to ref,
                "https://vidlink.pro/movie/$tmdbId" to ref,
                "https://vidfast.pro/movie/$tmdbId" to ref,
                "https://cinesrc.st/embed/movie/$tmdbId" to ref,
                "https://vidcore.io/movie/$tmdbId?autoPlay=true" to ref,
            )
        } else {
            val s = se?.first ?: 1
            val e = se?.second ?: 1
            listOf(
                "https://vidsrc.sh/embed/tv/$tmdbId/$s/$e" to ref,
                "https://vidlink.pro/tv/$tmdbId/$s/$e" to ref,
                "https://vidfast.pro/tv/$tmdbId/$s/$e" to ref,
                "https://cinesrc.st/embed/tv/$tmdbId?s=$s&e=$e" to ref,
                "https://vidcore.io/tv/$tmdbId/$s/$e?autoPlay=true" to ref,
            )
        }
        val out = mutableListOf<Pair<String, String>>()
        // Unwrap vidsrc.sh's own data-api JSON to jump straight to its inner player iframe
        val vsEmbed = rawEmbeds.first().first
        runCatching {
            val html = fastHttpClient.newCall(
                Request.Builder().url(vsEmbed).header("User-Agent", USER_AGENT).header("Referer", ref).build()
            ).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
            val dataApi = Regex("""data-api=["']([^"']+)["']""").find(html)?.groupValues?.getOrNull(1)
                ?.replace("&amp;", "&")
            if (!dataApi.isNullOrBlank()) {
                val apiAbs = vsEmbed.toHttpUrlOrNull()?.resolve(dataApi)?.toString() ?: dataApi
                val srcJson = fastHttpClient.newCall(
                    Request.Builder().url(apiAbs)
                        .header("User-Agent", USER_AGENT)
                        .header("Referer", vsEmbed)
                        .header("X-Requested-With", "XMLHttpRequest")
                        .build()
                ).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
                val innerSrc = runCatching {
                    jsonParser.parseToJsonElement(srcJson).jsonObject["src"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (!innerSrc.isNullOrBlank() && innerSrc.startsWith("http")) {
                    out.add(innerSrc to vsEmbed)
                }
            }
        }
        out.addAll(rawEmbeds)
        return out.distinctBy { it.first }
    }

    private fun resolveWorkupload(url: String): ProbeResult? = runCatching {
        val fileId = Regex("""workupload\.com/file/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1) ?: return@runCatching null
        val jar = MemoryCookieJar()
        val client = httpClient.newBuilder().cookieJar(jar).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().close()
        val apiReq = Request.Builder()
            .url("https://workupload.com/api/file/getDownloadServer/$fileId")
            .header("User-Agent", USER_AGENT)
            .header("Referer", url)
            .header("X-Requested-With", "XMLHttpRequest")
            .build()
        val dlUrl = client.newCall(apiReq).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            val obj = jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
            obj["data"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
        } ?: return@runCatching null
        val ck = jar.cookieHeaderFor(dlUrl)
        val hdrs = buildMap {
            put("Referer", url)
            put("User-Agent", USER_AGENT)
            if (ck.isNotBlank()) put("Cookie", ck)
        }
        probeDirectUrlSync(dlUrl, hdrs)?.copy(sourceUrl = url, extractor = "workupload")
    }.getOrNull()

    private fun resolveFilebin(url: String): ProbeResult? = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: return@runCatching null
        val binId = parsed.encodedPath.trim('/').substringBefore('/').takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val req = Request.Builder()
            .url("https://filebin.net/$binId")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .build()
        val root = fastHttpClient.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
        }
        val files = root["files"]?.jsonArray.orEmpty().mapNotNull { el ->
            val fo = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val fn = sanitizeFilename(fo["filename"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null)
            val sz = fo["bytes"]?.jsonPrimitive?.longOrNull
            val dlUrl = "https://filebin.net/$binId/${URLEncoder.encode(fn, "UTF-8").replace("+", "%20")}"
            PlaylistEntry(
                id = fn,
                title = fn,
                url = dlUrl,
                filesize = sz?.takeIf { it > 0L },
                requestHeaders = mapOf("Cookie" to "verified=2024-05-24", "User-Agent" to USER_AGENT, "Referer" to url),
                isDirect = true,
            )
        }
        if (files.isEmpty()) return@runCatching null
        val first = files.first()
        ProbeResult(
            kind = "direct",
            url = first.url,
            sourceUrl = url,
            title = if (files.size > 1) "Filebin ($binId · ${files.size} files)" else first.title.substringBeforeLast('.'),
            filename = first.title,
            filesize = files.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum(),
            extractor = "filebin",
            isPlaylist = files.size > 1,
            playlistEntries = files,
            supportsResume = true,
            directUrl = first.url,
            requestHeaders = first.requestHeaders,
        )
    }.getOrNull()

    private fun resolveBunkr(url: String): ProbeResult? = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: return@runCatching null
        val origin = "${parsed.scheme}://${parsed.host}"
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val title = extractCleanTitle(html) ?: "Bunkr"
        // Album pages list multiple /f/... or /v/... or /i/... items
        val albumLinks = Regex("""href=["']((?:https?://[^"']+)?/(?:f|v|i|d)/[A-Za-z0-9._-]+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { m ->
                val raw = m.groupValues[1]
                if (raw.startsWith("http")) raw else "$origin$raw"
            }
            .distinct()
            .toList()
        if (albumLinks.size > 1 && ("/a/" in parsed.encodedPath.lowercase())) {
            val entries = albumLinks.mapIndexed { idx, link ->
                val slug = link.substringAfterLast('/').substringBefore('?').ifBlank { "item_${idx + 1}" }
                PlaylistEntry(
                    id = slug,
                    title = slug,
                    url = link,
                    isDirect = false,
                )
            }
            return@runCatching ProbeResult(
                kind = "direct",
                url = url,
                sourceUrl = url,
                title = "$title (${entries.size} files)",
                filename = entries.first().title,
                extractor = "bunkr",
                isPlaylist = true,
                playlistEntries = entries,
                supportsResume = true,
            )
        }
        // Single file / video page
        val directCands = buildList {
            Regex("""href=["'](https?://(?:get\.)?bunkr[^"']+/download[^"']*)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<video[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""href=["'](https?://[^"']+\.(?:mp4|mkv|webm|mov|zip|rar|7z)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { add(it.groupValues[1]) }
        }.distinct()
        val hdrs = withOriginIfNeeded(mapOf("Referer" to url, "User-Agent" to USER_AGENT))
        for (c in directCands) {
            probeDirectUrlSync(c, hdrs)?.let { hit ->
                return@runCatching hit.copy(sourceUrl = url, title = title, extractor = "bunkr")
            }
        }
        extractHtmlMediaCandidateSync(url, depth = 1, referer = url)?.copy(sourceUrl = url, title = title, extractor = "bunkr")
    }.getOrNull()

    private fun resolveCyberdrop(url: String): ProbeResult? = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: return@runCatching null
        val origin = "${parsed.scheme}://${parsed.host}"
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val title = extractCleanTitle(html) ?: "Cyberdrop"
        val items = Regex("""href=["']((?:https?://[^"']+)?/f/[A-Za-z0-9._-]+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { m ->
                val raw = m.groupValues[1]
                if (raw.startsWith("http")) raw else "$origin$raw"
            }
            .distinct()
            .toList()
        if (items.size > 1 && "/a/" in parsed.encodedPath.lowercase()) {
            val entries = items.mapIndexed { idx, link ->
                val slug = link.substringAfterLast('/').substringBefore('?').ifBlank { "file_${idx + 1}" }
                PlaylistEntry(id = slug, title = slug, url = link, isDirect = false)
            }
            return@runCatching ProbeResult(
                kind = "direct",
                url = url,
                sourceUrl = url,
                title = "$title (${entries.size} files)",
                filename = entries.first().title,
                extractor = "cyberdrop",
                isPlaylist = true,
                playlistEntries = entries,
                supportsResume = true,
            )
        }
        null
    }.getOrNull()

    private fun resolveQiwi(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val cands = buildList {
            Regex("""https?://[a-z0-9.-]*spyderrock\.com/[^\s"'<>]+""", RegexOption.IGNORE_CASE).find(html)?.value?.let { add(it) }
            Regex("""<a[^>]+class=["'][^"']*DownloadButton[^"']*["'][^>]+href=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
        }.distinct()
        for (c in cands) {
            probeDirectUrlSync(c, mapOf("Referer" to url, "User-Agent" to USER_AGENT))?.let {
                return@runCatching it.copy(sourceUrl = url, extractor = "qiwi")
            }
        }
        null
    }.getOrNull()

    private fun resolveSendCm(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val formBuilder = FormBody.Builder()
        var hasOp = false
        Regex("""<input[^>]+type=["']hidden["'][^>]*>""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val tag = m.value
            val n = Regex("""name=["']([^"']+)["']""").find(tag)?.groupValues?.getOrNull(1) ?: return@forEach
            val v = Regex("""value=["']([^"']*)["']""").find(tag)?.groupValues?.getOrNull(1) ?: ""
            if (n == "op") hasOp = true
            formBuilder.add(n, v)
        }
        if (hasOp) {
            val noRedir = httpClient.newBuilder().followRedirects(false).build()
            val req = Request.Builder()
                .url(url)
                .post(formBuilder.build())
                .header("Referer", url)
                .header("User-Agent", USER_AGENT)
                .build()
            noRedir.newCall(req).execute().use { resp ->
                val loc = resp.header("Location")
                if (!loc.isNullOrBlank() && loc.startsWith("http")) {
                    probeDirectUrlSync(loc, mapOf("Referer" to url, "User-Agent" to USER_AGENT))?.let {
                        return@runCatching it.copy(sourceUrl = url, extractor = "send.cm")
                    }
                }
            }
        }
        null
    }.getOrNull()

    private fun resolveSendspace(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val dl = Regex("""<a[^>]+id=["']download_button["'][^>]+href=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1) ?: return@runCatching null
        probeDirectUrlSync(dl, mapOf("Referer" to url, "User-Agent" to USER_AGENT))
            ?.copy(sourceUrl = url, extractor = "sendspace")
    }.getOrNull()

    private fun resolveStreamtape(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val title = extractCleanTitle(html) ?: "streamtape_video"
        // Streamtape splits get_video URL into prefix + .substring(n) JS concatenation
        val m = Regex("""innerHTML\s*=\s*['"]([^'"]+)['"]\s*\+\s*\(\s*['"]([^'"]+)['"]\s*\)\.substring\((\d+)\)""")
            .find(html) ?: return@runCatching null
        val p1 = m.groupValues[1]
        val p2 = m.groupValues[2]
        val skip = m.groupValues[3].toIntOrNull() ?: 0
        if (skip >= p2.length) return@runCatching null
        val raw = p1 + p2.substring(skip)
        val full = (if (raw.startsWith("//")) "https:$raw" else raw) + "&stream=1"
        probeDirectUrlSync(full, mapOf("Referer" to url, "User-Agent" to USER_AGENT))
            ?.copy(sourceUrl = url, title = title, filename = "$title.mp4", extractor = "streamtape")
    }.getOrNull()

    private fun resolveOneFichier(url: String): ProbeResult? = runCatching {
        val noRedir = httpClient.newBuilder().followRedirects(false).build()
        val req = Request.Builder()
            .url(url)
            .post(FormBody.Builder().add("dl_no_ssl", "on").add("did", "0").build())
            .header("Referer", url)
            .header("User-Agent", USER_AGENT)
            .build()
        val loc = noRedir.newCall(req).execute().use { resp ->
            resp.header("Location")?.takeIf { it.startsWith("http") }
                ?: run {
                    val html = resp.body?.string().orEmpty()
                    Regex("""<a[^>]+class=["'][^"']*ok btn-general[^"']*["'][^>]+href=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
                        .find(html)?.groupValues?.getOrNull(1)
                }
        } ?: return@runCatching null
        probeDirectUrlSync(loc, mapOf("Referer" to url, "User-Agent" to USER_AGENT))
            ?.copy(sourceUrl = url, extractor = "1fichier")
    }.getOrNull()

    private fun resolveYandexDisk(url: String): ProbeResult? = runCatching {
        // Direct download-link unwrapping for items picked from a multi-folder Yandex Disk share
        if ("cloud-api.yandex.net/v1/disk/public/resources/download" in url.lowercase()) {
            val obj = fastHttpClient.newCall(
                Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            ).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
            }
            val href = obj["href"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            return@runCatching probeDirectUrlSync(href, mapOf("User-Agent" to USER_AGENT))
                ?.copy(sourceUrl = url, extractor = "yandex")
        }

        val entries = mutableListOf<PlaylistEntry>()
        var rootName = "Yandex Disk"
        val encKey = URLEncoder.encode(url, "UTF-8")

        fun walkYandex(apiPath: String, relFolder: String, depth: Int) {
            if (depth > 5 || entries.size >= 300) return
            var offset = 0
            while (offset < 400 && entries.size < 300) {
                val pathParam = if (apiPath.isNotBlank()) "&path=${URLEncoder.encode(apiPath, "UTF-8")}" else ""
                val apiUrl = "https://cloud-api.yandex.net/v1/disk/public/resources?public_key=$encKey$pathParam&limit=100&offset=$offset"
                val obj = runCatching {
                    fastHttpClient.newCall(Request.Builder().url(apiUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                        if (!r.isSuccessful) return@use null
                        jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                    }
                }.getOrNull() ?: return
                if (depth == 0 && offset == 0) {
                    obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { rootName = it }
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "file") {
                        val fn = sanitizeFilename(obj["name"]?.jsonPrimitive?.contentOrNull ?: "yandex_file")
                        val sz = obj["size"]?.jsonPrimitive?.longOrNull
                        val thumb = obj["preview"]?.jsonPrimitive?.contentOrNull
                        val dlApi = "https://cloud-api.yandex.net/v1/disk/public/resources/download?public_key=$encKey"
                        val href = runCatching {
                            fastHttpClient.newCall(Request.Builder().url(dlApi).header("User-Agent", USER_AGENT).build()).execute().use { dr ->
                                if (!dr.isSuccessful) return@use null
                                jsonParser.parseToJsonElement(dr.body?.string().orEmpty()).jsonObject["href"]?.jsonPrimitive?.contentOrNull
                            }
                        }.getOrNull()
                        entries.add(
                            PlaylistEntry(
                                id = fn,
                                title = fn,
                                url = href ?: dlApi,
                                filesize = sz?.takeIf { it > 0L },
                                thumbnail = thumb,
                                isDirect = !href.isNullOrBlank(),
                                folderPath = "",
                            )
                        )
                        return
                    }
                }
                val emb = obj["_embedded"]?.jsonObject ?: break
                val items = emb["items"]?.jsonArray.orEmpty()
                if (items.isEmpty()) break
                for (el in items) {
                    if (entries.size >= 300) break
                    val item = runCatching { el.jsonObject }.getOrNull() ?: continue
                    val type = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val name = sanitizeFilename(item["name"]?.jsonPrimitive?.contentOrNull ?: "item")
                    val itemPath = item["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (type == "dir" && itemPath.isNotBlank()) {
                        val nextFolder = if (relFolder.isBlank()) name else "$relFolder/$name"
                        walkYandex(itemPath, nextFolder, depth + 1)
                    } else if (type == "file" && itemPath.isNotBlank()) {
                        val dlApi = "https://cloud-api.yandex.net/v1/disk/public/resources/download?public_key=$encKey&path=${URLEncoder.encode(itemPath, "UTF-8")}"
                        entries.add(
                            PlaylistEntry(
                                id = itemPath,
                                title = name,
                                url = dlApi,
                                filesize = item["size"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L },
                                thumbnail = item["preview"]?.jsonPrimitive?.contentOrNull,
                                isDirect = false,
                                folderPath = relFolder,
                            )
                        )
                    }
                }
                val total = emb["total"]?.jsonPrimitive?.intOrNull ?: items.size
                offset += items.size
                if (offset >= total) break
            }
        }

        walkYandex("", "", 0)
        if (entries.isEmpty()) return@runCatching null
        val sorted = entries.sortedWith(compareBy({ naturalSortKey(it.folderPath) }, { naturalSortKey(it.title) }))
        val first = sorted.first()
        val totalSize = sorted.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum()
        val folderCount = sorted.map { it.folderPath }.filter { it.isNotBlank() }.distinct().size
        val summaryTitle = when {
            sorted.size == 1 -> first.title.substringBeforeLast('.')
            folderCount > 0 -> "$rootName ($folderCount folders · ${sorted.size} files)"
            else -> "$rootName (${sorted.size} files)"
        }
        ProbeResult(
            kind = if (sorted.size == 1 && first.isDirect) "direct" else "direct",
            url = if (sorted.size == 1) first.url else url,
            sourceUrl = url,
            title = summaryTitle,
            filename = first.title,
            filesize = totalSize ?: first.filesize,
            thumbnail = first.thumbnail,
            extractor = "yandex",
            isPlaylist = sorted.size > 1,
            playlistEntries = sorted,
            supportsResume = true,
            directUrl = if (sorted.size == 1 && first.isDirect) first.url else null,
        )
    }.getOrNull()

    private fun resolveWeTransfer(url: String): ProbeResult? = runCatching {
        var finalUrl = url
        if ("we.tl" in url.lowercase()) {
            httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                finalUrl = r.request.url.toString()
            }
        }
        val m = Regex("""wetransfer\.com/downloads/([A-Za-z0-9]+)(?:/([A-Za-z0-9]+))?/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(finalUrl) ?: return@runCatching null
        val transferId = m.groupValues[1]
        val recipientId = m.groupValues[2].takeIf { it.isNotBlank() }
        val secHash = m.groupValues[3]

        val prepPayload = buildString {
            append("""{"security_hash":"$secHash",""")
            if (recipientId != null) append(""""recipient_id":"$recipientId",""")
            append(""""intent":"entire_transfer"}""")
        }
        val prepReq = Request.Builder()
            .url("https://wetransfer.com/api/v4/transfers/$transferId/prepare-download")
            .post(prepPayload.toRequestBody("application/json".toMediaType()))
            .header("User-Agent", USER_AGENT)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Referer", finalUrl)
            .build()
        val prepObj = httpClient.newCall(prepReq).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
        }
        val items = prepObj["items"]?.jsonArray.orEmpty()
        val dlPayload = buildString {
            append("""{"security_hash":"$secHash",""")
            if (recipientId != null) append(""""recipient_id":"$recipientId",""")
            append(""""intent":"entire_transfer"}""")
        }
        val dlReq = Request.Builder()
            .url("https://wetransfer.com/api/v4/transfers/$transferId/download")
            .post(dlPayload.toRequestBody("application/json".toMediaType()))
            .header("User-Agent", USER_AGENT)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Referer", finalUrl)
            .build()
        val directZip = httpClient.newCall(dlReq).execute().use { r ->
            if (!r.isSuccessful) null
            else jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["direct_link"]?.jsonPrimitive?.contentOrNull
        } ?: return@runCatching null

        val firstItemName = items.firstOrNull()?.let {
            runCatching { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        }
        val totalSize = items.mapNotNull {
            runCatching { it.jsonObject["size"]?.jsonPrimitive?.longOrNull }.getOrNull()
        }.takeIf { it.isNotEmpty() }?.sum()
        val displayTitle = prepObj["display_name"]?.jsonPrimitive?.contentOrNull
            ?: firstItemName
            ?: "WeTransfer_$transferId"
        val cleanName = if (items.size > 1) sanitizeFilename("$displayTitle.zip") else sanitizeFilename(displayTitle)
        ProbeResult(
            kind = "direct",
            url = directZip,
            sourceUrl = url,
            title = if (items.size > 1) "$displayTitle (${items.size} files archive)" else cleanName.substringBeforeLast('.'),
            filename = cleanName,
            filesize = totalSize,
            extractor = "wetransfer",
            supportsResume = true,
            directUrl = directZip,
            requestHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to finalUrl),
        )
    }.getOrNull()

    private fun resolveSwissTransfer(url: String): ProbeResult? = runCatching {
        val uuid = Regex("""swisstransfer\.com/d/([A-Za-z0-9-]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1) ?: return@runCatching null
        val apiReq = Request.Builder()
            .url("https://www.swisstransfer.com/api/link/$uuid")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        val root = fastHttpClient.newCall(apiReq).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
        }
        val container = root["data"]?.jsonObject?.get("container")?.jsonObject ?: return@runCatching null
        val files = container["files"]?.jsonArray.orEmpty().mapNotNull { el ->
            val fo = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val fid = fo["UUID"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val fn = sanitizeFilename(fo["fileName"]?.jsonPrimitive?.contentOrNull ?: "file_$fid")
            val sz = fo["fileSizeInBytes"]?.jsonPrimitive?.longOrNull
            PlaylistEntry(
                id = fid,
                title = fn,
                url = "https://www.swisstransfer.com/api/download/$uuid/$fid",
                filesize = sz?.takeIf { it > 0L },
                requestHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to url),
                isDirect = true,
            )
        }.sortedBy { naturalSortKey(it.title) }
        if (files.isEmpty()) return@runCatching null
        val first = files.first()
        ProbeResult(
            kind = "direct",
            url = first.url,
            sourceUrl = url,
            title = if (files.size > 1) "SwissTransfer (${files.size} files)" else first.title.substringBeforeLast('.'),
            filename = first.title,
            filesize = files.mapNotNull { it.filesize }.takeIf { it.isNotEmpty() }?.sum(),
            extractor = "swisstransfer",
            isPlaylist = files.size > 1,
            playlistEntries = files,
            supportsResume = true,
            directUrl = first.url,
            requestHeaders = first.requestHeaders,
        )
    }.getOrNull()

    private fun resolveUploadEe(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val dl = Regex("""<a[^>]+id=["']d_l["'][^>]+href=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""<a[^>]+href=["'](https?://[^"']+/download/[^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
            ?: return@runCatching null
        probeDirectUrlSync(dl, mapOf("Referer" to url, "User-Agent" to USER_AGENT))
            ?.copy(sourceUrl = url, extractor = "upload.ee")
    }.getOrNull()

    private fun resolveFileditch(url: String): ProbeResult? = runCatching {
        probeDirectUrlSync(url)?.let { return@runCatching it.copy(sourceUrl = url, extractor = "fileditch") }
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val parsed = url.toHttpUrlOrNull()
        val cands = buildList {
            Regex("""<a[^>]+class=["'][^"']*download[^"']*["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<source[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""href=["'](https?://[^"']*fileditch[^"']+/file/[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
        }.mapNotNull { parsed?.resolve(it)?.toString() ?: it.takeIf { s -> s.startsWith("http") } }.distinct()
        for (c in cands) {
            probeDirectUrlSync(c, mapOf("Referer" to url, "User-Agent" to USER_AGENT))?.let {
                return@runCatching it.copy(sourceUrl = url, extractor = "fileditch")
            }
        }
        null
    }.getOrNull()

    private fun resolveVikingFile(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val cands = buildList {
            Regex("""<a[^>]+id=["']download-link["'][^>]+href=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<a[^>]+href=["'](https?://[^"']+)["'][^>]*>[^<]*Download""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
        }.distinct()
        for (c in cands) {
            probeDirectUrlSync(c, mapOf("Referer" to url, "User-Agent" to USER_AGENT))?.let {
                return@runCatching it.copy(sourceUrl = url, extractor = "vikingfile")
            }
        }
        null
    }.getOrNull()

    private fun resolveAkiraBox(url: String): ProbeResult? = runCatching {
        val html = httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val cands = buildList {
            Regex("""data-(?:download|url|href)=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { add(it.groupValues[1]) }
            Regex("""href=["'](https?://[^"']+/download[^"']*)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
        }.distinct()
        for (c in cands) {
            probeDirectUrlSync(c, mapOf("Referer" to url, "User-Agent" to USER_AGENT))?.let {
                return@runCatching it.copy(sourceUrl = url, extractor = "akirabox")
            }
        }
        null
    }.getOrNull()

    private fun resolveMixDrop(url: String): ProbeResult? = runCatching {
        val embedUrl = url.replace(Regex("""/(?:f|v)/"""), "/e/")
        val html = httpClient.newCall(
            Request.Builder().url(embedUrl).header("User-Agent", USER_AGENT).header("Referer", url).build()
        ).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            r.body?.string().orEmpty()
        }
        val title = extractCleanTitle(html) ?: "mixdrop_video"
        val unpacked = unpackPackerScripts(html)
        val combined = html + "\n" + unpacked
        val rawWurl = Regex("""MDCore\.wurl\s*=\s*["']([^"']+)["']""").find(combined)?.groupValues?.getOrNull(1)
            ?: Regex("""MDCore\.vfile\s*=\s*["']([^"']+)["']""").find(combined)?.groupValues?.getOrNull(1)
            ?: return@runCatching null
        val full = if (rawWurl.startsWith("//")) "https:$rawWurl" else rawWurl
        val hdrs = mapOf("Referer" to embedUrl, "User-Agent" to USER_AGENT)
        probeDirectUrlSync(full, hdrs)?.copy(sourceUrl = url, title = title, filename = "$title.mp4", extractor = "mixdrop")
            ?: ProbeResult(
                kind = "video",
                url = full,
                sourceUrl = url,
                title = title,
                filename = "$title.mp4",
                extractor = "mixdrop",
                supportsResume = true,
                directUrl = full,
                requestHeaders = hdrs,
            )
    }.getOrNull()

    private fun resolveVoe(url: String): ProbeResult? = runCatching {
        var pageUrl = url
        var html = httpClient.newCall(Request.Builder().url(pageUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return@runCatching null
            pageUrl = r.request.url.toString()
            r.body?.string().orEmpty()
        }
        // Follow VOE JS domain redirect if present
        (Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""window\.location\.replace\(\s*['"](https?://[^'"]+)['"]\s*\)""").find(html)?.groupValues?.getOrNull(1))
            ?.let { redir ->
                httpClient.newCall(
                    Request.Builder().url(redir).header("User-Agent", USER_AGENT).header("Referer", pageUrl).build()
                ).execute().use { r2 ->
                    if (r2.isSuccessful) {
                        pageUrl = r2.request.url.toString()
                        html = r2.body?.string().orEmpty()
                    }
                }
            }
        val title = extractCleanTitle(html) ?: "voe_video"
        val hdrs = withOriginIfNeeded(mapOf("Referer" to pageUrl, "User-Agent" to USER_AGENT))
        val rawHls = Regex("""['"]hls['"]\s*:\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
        val rawMp4 = Regex("""['"]mp4['"]\s*:\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
        fun maybeDecode(s: String?): String? {
            if (s.isNullOrBlank()) return null
            if (s.startsWith("http")) return s
            if (s.startsWith("//")) return "https:$s"
            return runCatching { String(Base64.decode(s, Base64.DEFAULT)).trim() }
                .getOrNull()?.takeIf { it.startsWith("http") }
        }
        maybeDecode(rawMp4)?.let { mp4 ->
            val insp = inspectStreamUrl(mp4, hdrs)
            if (insp.kind == StreamKind.MEDIA || insp.kind == StreamKind.HLS || insp.kind == StreamKind.DASH) {
                return@runCatching ProbeResult(
                    kind = if (insp.kind == StreamKind.MEDIA) "direct" else "video",
                    url = insp.finalUrl,
                    sourceUrl = url,
                    title = title,
                    filename = "$title.mp4",
                    extractor = "voe",
                    supportsResume = true,
                    directUrl = if (insp.kind == StreamKind.MEDIA) insp.finalUrl else null,
                    requestHeaders = hdrs,
                )
            }
        }
        maybeDecode(rawHls)?.let { hls ->
            val insp = inspectStreamUrl(hls, hdrs)
            if (insp.kind != StreamKind.DEAD && insp.kind != StreamKind.HTML) {
                return@runCatching ProbeResult(
                    kind = "video",
                    url = insp.finalUrl,
                    sourceUrl = url,
                    title = title,
                    filename = "$title.mp4",
                    extractor = "voe",
                    supportsResume = true,
                    requestHeaders = hdrs,
                )
            }
        }
        extractHtmlMediaCandidateSync(pageUrl, depth = 1, referer = url)
            ?.copy(sourceUrl = url, title = title, extractor = "voe")
    }.getOrNull()

    private fun hasInteractiveCaptcha(html: String): Boolean {
        val l = html.lowercase()
        return listOf(
            "challenges.cloudflare.com/turnstile",
            "cf-turnstile",
            "just a moment...",
            "cf-challenge",
            "attention required! | cloudflare",
            "hcaptcha.com/1/api.js",
            "g-recaptcha",
        ).any { it in l }
    }

    internal fun extractBuzzheavierCandidates(body: String, pageUrl: String): List<String> {
        val base = pageUrl.toHttpUrlOrNull()
        val out = LinkedHashSet<String>()
        fun addAbs(raw: String) {
            val cleaned = raw.replace("&amp;", "&").trim()
            if (cleaned.isBlank() || cleaned.startsWith("javascript:") || cleaned.startsWith("#")) return
            val abs = base?.resolve(cleaned)?.toString() ?: cleaned
            if (abs.startsWith("http://") || abs.startsWith("https://")) out.add(abs)
        }
        Regex("""hx-get=["']([^"']*?/download[^"']*)["']""", RegexOption.IGNORE_CASE).findAll(body)
            .forEach { addAbs(it.groupValues[1]) }
        Regex("""window\.open\(\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(body)
            .forEach { m ->
                val c = m.groupValues[1].trim()
                if ("/dl/" in c.lowercase() || "download" in c.lowercase() || c.startsWith("/")) addAbs(c)
            }
        Regex("""https?://[^\s"'<>\\]+/dl/[A-Za-z0-9._~:/?#@!$&()*+,;=%-]+""", RegexOption.IGNORE_CASE).findAll(body)
            .forEach { addAbs(it.value) }
        Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(body)
            .forEach { m ->
                val h = m.groupValues[1]
                if ("/download" in h.lowercase() || "/dl/" in h.lowercase()) addAbs(h)
            }
        Regex("""<meta[^>]+http-equiv=["']refresh["'][^>]+content=["'][^"']*url=([^"';\s]+)""", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.getOrNull(1)?.let { addAbs(it) }
        return out.toList()
    }

    private fun resolveBuzzheavier(url: String): ProbeResult? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val host = parsed.host.lowercase()
        val fragmentHint = parsed.fragment?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }?.trim().orEmpty()
        val cleanUrl = url.substringBefore('#').trimEnd('/')
        val jar = MemoryCookieJar()
        val sessionClient = httpClient.newBuilder().cookieJar(jar).build()
        val noRedirectClient = sessionClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        // 1. Direct HTMX /download shortcut for Buzzheavier
        if ("buzzheavier." in host || "bzzhr." in host) {
            runCatching {
                val req = Request.Builder()
                    .url("$cleanUrl/download")
                    .header("Referer", cleanUrl)
                    .header("HX-Current-URL", cleanUrl)
                    .header("HX-Request", "true")
                    .header("User-Agent", USER_AGENT)
                    .build()
                noRedirectClient.newCall(req).execute().use { resp ->
                    val target = resp.header("Hx-Redirect")
                        ?: resp.header("hx-redirect")
                        ?: resp.header("Location")
                    if (!target.isNullOrBlank()) {
                        val resolvedUrl = cleanUrl.toHttpUrlOrNull()?.resolve(target)?.toString()
                            ?: if (target.startsWith("http")) target else "https://$host$target"
                        probeDirectUrlSync(resolvedUrl, mapOf("Referer" to cleanUrl, "User-Agent" to USER_AGENT))
                            ?.let { hit ->
                                val bestName = if (fragmentHint.contains('.') && (hit.filename == "download" || !hit.filename.contains('.'))) {
                                    sanitizeFilename(fragmentHint)
                                } else hit.filename
                                return hit.copy(sourceUrl = url, filename = bestName, title = bestName.substringBeforeLast('.'), extractor = "buzzheavier")
                            }
                    }
                }
            }
        }

        // 2. Non-gated HTML 2-hop extraction (supports fuckingfast.co window.open('/dl/...') & Buzzheavier)
        val (pageUrl, body) = runCatching {
            sessionClient.newCall(
                Request.Builder().url(cleanUrl).header("User-Agent", USER_AGENT).build()
            ).execute().use { resp ->
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                val fu = resp.request.url.toString()
                if (!ct.contains("html") && resp.isSuccessful) {
                    val cd = resp.header("Content-Disposition")
                    val len = resp.header("Content-Length")?.toLongOrNull()
                    var fname = extractFilenameFromHeaders(fu, cd, ct)
                    if (fragmentHint.contains('.') && (cd.isNullOrBlank() || fname == "download" || !fname.contains('.'))) {
                        fname = sanitizeFilename(fragmentHint)
                    }
                    return ProbeResult(
                        kind = "direct",
                        url = fu,
                        sourceUrl = url,
                        title = fname.substringBeforeLast('.'),
                        filename = fname,
                        filesize = len,
                        extractor = host.substringBefore('.'),
                        supportsResume = true,
                        directUrl = fu,
                        requestHeaders = mapOf("Referer" to cleanUrl, "User-Agent" to USER_AGENT),
                    )
                }
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    if (hasInteractiveCaptcha(errBody)) {
                        throw IllegalStateException("$host requires browser human verification — open it in your browser and paste the direct /dl/ link.")
                    }
                    return@runCatching fu to ""
                }
                fu to resp.body?.string().orEmpty()
            }
        }.getOrElse { exc ->
            if (exc is IllegalStateException) throw exc
            return null
        }

        if (body.isBlank()) return null
        if (hasInteractiveCaptcha(body)) {
            throw IllegalStateException("$host requires browser human verification — open it in your browser and paste the direct /dl/ link.")
        }

        val candidates = extractBuzzheavierCandidates(body, pageUrl)
        for (cand in candidates.take(6)) {
            val ck = jar.cookieHeaderFor(cand)
            val hdrs = buildMap {
                put("Referer", pageUrl)
                put("User-Agent", USER_AGENT)
                put("HX-Request", "true")
                put("HX-Current-URL", pageUrl)
                if (ck.isNotBlank()) put("Cookie", ck)
            }
            val nextTarget = runCatching {
                noRedirectClient.newCall(
                    Request.Builder().url(cand).apply { hdrs.forEach { (k, v) -> header(k, v) } }.build()
                ).execute().use { r2 ->
                    val redir = r2.header("Hx-Redirect") ?: r2.header("hx-redirect") ?: r2.header("Location")
                    if (!redir.isNullOrBlank()) {
                        return@use cand.toHttpUrlOrNull()?.resolve(redir)?.toString() ?: redir
                    }
                    val ct2 = r2.header("Content-Type").orEmpty().lowercase()
                    if (ct2.contains("html")) {
                        val b2 = r2.body?.string().orEmpty()
                        if (hasInteractiveCaptcha(b2)) {
                            throw IllegalStateException("$host requires browser human verification — open it in your browser and paste the direct /dl/ link.")
                        }
                        extractBuzzheavierCandidates(b2, r2.request.url.toString())
                            .firstOrNull { "/dl/" in it.lowercase() && it != cand }
                    } else if (r2.isSuccessful) {
                        r2.request.url.toString()
                    } else null
                }
            }.getOrElse { exc ->
                if (exc is IllegalStateException) throw exc
                null
            } ?: continue

            val probeHdrs = buildMap {
                put("Referer", pageUrl)
                put("User-Agent", USER_AGENT)
                if (ck.isNotBlank()) put("Cookie", ck)
            }
            probeDirectUrlSync(nextTarget, probeHdrs)?.let { hit ->
                val bestName = if (fragmentHint.contains('.') && (hit.filename == "download" || !hit.filename.contains('.'))) {
                    sanitizeFilename(fragmentHint)
                } else hit.filename
                return hit.copy(
                    sourceUrl = url,
                    title = bestName.substringBeforeLast('.'),
                    filename = bestName,
                    extractor = host.substringBefore('.'),
                )
            }
        }
        return null
    }

    private fun resolveKrakenfiles(url: String): ProbeResult? {
        return runCatching {
            val pageReq = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .build()
            val html = httpClient.newCall(pageReq).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string().orEmpty()
            }
            val token = Regex("""name="token"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                ?: return@runCatching null
            val action = Regex("""action="([^"]*download/[^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                ?: return@runCatching null
            val postUrl = if (action.startsWith("http")) action else "https://krakenfiles.com$action"
            val form = FormBody.Builder().add("token", token).build()
            val dlReq = Request.Builder()
                .url(postUrl)
                .post(form)
                .header("Referer", url)
                .header("User-Agent", USER_AGENT)
                .build()
            httpClient.newCall(dlReq).execute().use { resp ->
                val obj = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val direct = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                val full = if (direct.startsWith("//")) "https:$direct" else direct
                probeDirectUrlSync(full, mapOf("Referer" to url, "User-Agent" to USER_AGENT))
                    ?.copy(sourceUrl = url, extractor = "krakenfiles")
            }
        }.getOrNull()
    }

    fun probeDirectUrlSync(rawUrl: String, headers: Map<String, String> = emptyMap()): ProbeResult? {
        val url = rewriteShareUrl(rawUrl)
        for (ua in listOf(USER_AGENT, ALT_USER_AGENT)) {
            val res = runCatching {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                    .header("Accept-Encoding", "identity")
                headers.forEach { (k, v) -> if (v.isNotBlank() && !k.equals("User-Agent", true)) builder.header(k, v) }
                val headResult = runCatching {
                    httpClient.newCall(builder.head().build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val ct = resp.header("Content-Type")
                            val cd = resp.header("Content-Disposition")
                            val len = resp.header("Content-Length")?.toLongOrNull()
                            val ar = resp.header("Accept-Ranges")?.lowercase()
                            val finalUrl = resp.request.url.toString()
                            if (isDirectFileCandidate(finalUrl, ct, cd) && len != null && len > 0 && ar == "bytes") {
                                val fname = extractFilenameFromHeaders(finalUrl, cd, ct)
                                return@use ProbeResult(
                                    kind = "direct",
                                    url = finalUrl,
                                    sourceUrl = rawUrl,
                                    title = fname.substringBeforeLast('.'),
                                    filename = fname,
                                    filesize = len,
                                    extractor = finalUrl.toHttpUrlOrNull()?.host ?: "direct",
                                    supportsResume = true,
                                    directUrl = finalUrl,
                                    requestHeaders = headers + mapOf("User-Agent" to ua),
                                )
                            }
                        }
                        null
                    }
                }.getOrNull()
                if (headResult != null) return@runCatching headResult

                val getBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=0-511")
                headers.forEach { (k, v) -> if (v.isNotBlank() && !k.equals("User-Agent", true)) getBuilder.header(k, v) }
                httpClient.newCall(getBuilder.get().build()).execute().use { resp ->
                    val ct = resp.header("Content-Type")
                    val cd = resp.header("Content-Disposition")
                    val cr = resp.header("Content-Range")
                    val len = cr?.substringAfter('/', "")?.toLongOrNull()
                        ?: resp.header("Content-Length")?.toLongOrNull()
                    val supportsRange = resp.code == 206 || resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                    val finalUrl = resp.request.url.toString()
                    if (resp.isSuccessful && isDirectFileCandidate(finalUrl, ct, cd)) {
                        val buf = ByteArray(512)
                        var readTotal = 0
                        val inp = resp.body?.byteStream()
                        if (inp != null) {
                            while (readTotal < buf.size) {
                                val n = inp.read(buf, readTotal, buf.size - readTotal)
                                if (n <= 0) break
                                readTotal += n
                            }
                        }
                        val sample = if (readTotal == buf.size) buf else buf.copyOf(readTotal)
                        val kind = classifyStreamPayload(finalUrl, ct, sample)
                        if (kind == StreamKind.HTML || kind == StreamKind.HLS || kind == StreamKind.DASH) {
                            return@use null
                        }
                        val fname = extractFilenameFromHeaders(finalUrl, cd, ct)
                        ProbeResult(
                            kind = "direct",
                            url = finalUrl,
                            sourceUrl = rawUrl,
                            title = fname.substringBeforeLast('.'),
                            filename = fname,
                            filesize = len,
                            extractor = finalUrl.toHttpUrlOrNull()?.host ?: "direct",
                            supportsResume = supportsRange,
                            directUrl = finalUrl,
                            requestHeaders = headers + mapOf("User-Agent" to ua),
                        )
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun baseDecode(num: Int, radix: Int): String {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        var n = num
        if (n == 0) return "0"
        val sb = StringBuilder()
        while (n > 0) {
            sb.append(chars[n % radix])
            n /= radix
        }
        return sb.reverse().toString()
    }

    private fun unpackPackerScripts(body: String): String {
        val pat = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        return buildString {
            pat.findAll(body).forEach { m ->
                runCatching {
                    val payload = m.groupValues[1]
                    val radix = m.groupValues[2].toInt()
                    val count = m.groupValues[3].toInt()
                    val symtab = m.groupValues[4].split('|')
                    if (symtab.size >= count && radix in 2..62) {
                        val lookup = HashMap<String, String>(count)
                        for (i in 0 until count) {
                            val tok = baseDecode(i, radix)
                            lookup[tok] = symtab.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: tok
                        }
                        val unpacked = Regex("""\b[0-9A-Za-z]+\b""").replace(payload) { w ->
                            lookup[w.value] ?: w.value
                        }
                        append(unpacked.replace("\\'", "'").replace("\\\"", "\""))
                        append('\n')
                    }
                }
            }
        }
    }

    private fun walkJsonForMedia(node: JsonElement?, out: MutableList<String>) {
        when (node) {
            is JsonObject -> {
                for ((k, v) in node) {
                    val kl = k.lowercase()
                    if (v is kotlinx.serialization.json.JsonPrimitive && v.isString) {
                        val s = v.content.replace("\\/", "/").trim()
                        if (s.startsWith("http") && (
                                kl in setOf("download_url", "downloadurl", "stream_url", "streamurl", "video_url", "videourl", "play_url", "playurl", "hls", "hlsurl", "dlink", "direct_link", "file", "src", "url") &&
                                    (".m3u8" in s.lowercase() || ".mpd" in s.lowercase() || ".mp4" in s.lowercase() || ".mkv" in s.lowercase() || ".zip" in s.lowercase() || "download" in kl || "stream" in kl || "video" in kl || "dlink" in kl)
                                )
                        ) {
                            out.add(s)
                        }
                    } else {
                        walkJsonForMedia(v, out)
                    }
                }
            }
            is JsonArray -> node.forEach { walkJsonForMedia(it, out) }
            else -> Unit
        }
    }

    fun extractHtmlMediaCandidateSync(
        rawUrl: String,
        depth: Int = 0,
        referer: String? = null,
    ): ProbeResult? {
        if (depth > 2) return null
        val url = rewriteShareUrl(rawUrl)
        return runCatching {
            val jar = MemoryCookieJar()
            val htmlClient = httpClient.newBuilder().cookieJar(jar).build()
            val pageReqB = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            if (!referer.isNullOrBlank() && referer.startsWith("http")) {
                withOriginIfNeeded(mapOf("Referer" to referer, "User-Agent" to USER_AGENT))
                    .forEach { (k, v) -> pageReqB.header(k, v) }
            }
            val (finalPageUrl, html) = htmlClient.newCall(pageReqB.build()).execute().use { resp ->
                val ct = resp.header("Content-Type").orEmpty()
                val fu = resp.request.url.toString()
                if (!resp.isSuccessful) return@runCatching null
                if (!ct.contains("html", ignoreCase = true) && !ct.contains("text/plain", ignoreCase = true)) {
                    val ck = jar.cookieHeaderFor(fu)
                    val hdrs = withOriginIfNeeded(
                        buildMap {
                            referer?.takeIf { it.startsWith("http") }?.let { put("Referer", it) }
                            if (ck.isNotBlank()) put("Cookie", ck)
                        }
                    )
                    if (ct.contains("mpegurl", ignoreCase = true) || ct.contains("dash+xml", ignoreCase = true)) {
                        val pt = fu.substringBefore('?').substringAfterLast('/', "stream").substringBeforeLast('.')
                        return@runCatching ProbeResult(
                            kind = "video",
                            url = fu,
                            sourceUrl = rawUrl,
                            title = sanitizeFilename(pt, "stream"),
                            filename = "${sanitizeFilename(pt, "stream")}.mp4",
                            extractor = "html_extractor",
                            supportsResume = true,
                            requestHeaders = hdrs,
                        )
                    }
                    return@runCatching probeDirectUrlSync(fu, hdrs)
                }
                fu to resp.body?.string().orEmpty()
            }
            val baseParsed = finalPageUrl.toHttpUrlOrNull()
            fun absUrl(rel: String): String? {
                val cleaned = rel.trim().trim('"', '\'').replace("\\/", "/")
                if (cleaned.isBlank() || cleaned.startsWith("#") || cleaned.startsWith("javascript:") || cleaned.startsWith("data:") || cleaned.startsWith("blob:")) return null
                return baseParsed?.resolve(cleaned)?.toString() ?: cleaned.takeIf { it.startsWith("http") }
            }

            // Follow JS redirects on lightweight wrapper pages
            if (html.length < 40_000) {
                val jsRedir = Regex("""(?:window|top|self)\.location(?:\.href)?\s*=\s*['"]([^'"]+)['"]|location\.replace\(\s*['"]([^'"]+)['"]\s*\)""")
                    .find(html)
                val targetRedir = jsRedir?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                    ?: jsRedir?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
                if (!targetRedir.isNullOrBlank()) {
                    absUrl(targetRedir)?.takeIf { it != finalPageUrl && it != rawUrl }?.let { redirUrl ->
                        extractHtmlMediaCandidateSync(redirUrl, depth + 1, finalPageUrl)
                            ?.let { return@runCatching it.copy(sourceUrl = rawUrl) }
                    }
                }
            }

            val pageTitle = extractCleanTitle(html) ?: "media"
            val candidates = mutableListOf<String>()

            // 1. __NEXT_DATA__ JSON traversal (Next.js cloud/movie hosts)
            Regex("""<script[^>]+id=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(html)?.groupValues?.getOrNull(1)?.let { blob ->
                    runCatching {
                        val el = jsonParser.parseToJsonElement(blob.trim())
                        walkJsonForMedia(el, candidates)
                    }
                }

            // 2. Google Drive confirm form
            val gForm = Regex("""<form[^>]+id=["']download-form["'][^>]+action=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
            if (gForm != null) {
                val action = gForm.groupValues[1]
                val params = mutableListOf<String>()
                Regex("""<input[^>]+type=["']hidden["'][^>]*>""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
                    val tag = m.value
                    val n = Regex("""name=["']([^"']+)["']""").find(tag)?.groupValues?.getOrNull(1)
                    val v = Regex("""value=["']([^"']*)["']""").find(tag)?.groupValues?.getOrNull(1) ?: ""
                    if (!n.isNullOrBlank()) params.add("${URLEncoder.encode(n, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}")
                }
                if (params.isNotEmpty()) {
                    val sep = if ('?' in action) "&" else "?"
                    absUrl("$action$sep${params.joinToString("&")}")?.let { candidates.add(it) }
                }
            }

            // 3. MediaFire #downloadButton (data-scrambled-url + href)
            Regex("""<a[^>]+id=["']downloadButton["'][^>]+data-scrambled-url=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { b64 ->
                    runCatching { String(Base64.decode(b64, Base64.DEFAULT)).trim() }
                        .getOrNull()?.takeIf { it.startsWith("http") }?.let { candidates.add(it) }
                }
            Regex("""<a[^>]+id=["']downloadButton["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { href ->
                    if (href != "#" && !href.startsWith("javascript")) absUrl(href)?.let { candidates.add(it) }
                }

            // 4. Unpack packed JS & decode unicode/hex escapes
            val unpacked = unpackPackerScripts(html)
            val normHtml = (html + "\n" + unpacked)
                .replace("\\\"", "\"")
                .replace("\\/", "/")
                .replace("\\u002F", "/")
                .replace("\\u002f", "/")
                .replace("\\u0026", "&")
                .replace("\\x2F", "/")

            val patterns = listOf(
                Regex("""<a\b[^>]*\bdownload\b[^>]*\bhref=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""\b(?:data-url|data-href|data-link|data-download|data-stream|data-src)\s*=\s*["']([^"'\s<>]+)["']""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+http-equiv=["']refresh["'][^>]+content=["'][^"']*url=([^"';\s]+)""", RegexOption.IGNORE_CASE),
                Regex("""["'](?:contentUrl|hlsUrl|streamUrl|playlistUrl|masterUrl)["']\s*:\s*["']((?:https?:)?//[^"'\s<>\\]+)["']""", RegexOption.IGNORE_CASE),
                Regex("""(?:file|src|source|hls|dash|mp4|video_url|videoUrl|stream_url|streamUrl|download_url|downloadUrl|dlink|direct_link|play_url|playUrl|url)["']?\s*[:=]\s*["']((?:https?:)?//[^"'\s<>\\]+\.(?:m3u8|mpd|mp4|mkv|webm|mov|m4v|zip|rar|7z|apk)(?:\?[^"'\s<>\\]*)?)["']""", RegexOption.IGNORE_CASE),
                Regex("""(?:file|src|source|hls|stream_url|streamUrl|play_url|playUrl)["']?\s*[:=]\s*["']((?:https?:)?//[^"'\s<>\\]+/(?:hls|manifest|playlist|master)[^"'\s<>\\]*)["']""", RegexOption.IGNORE_CASE),
                Regex("""https?://[^\s"'<>\\]+\.m3u8(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE),
                Regex("""https?://[^\s"'<>\\]+\.mpd(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE),
                Regex("""https?://[^\s"'<>\\]+\.mp4(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+property=["']og:video(?::(?:secure_url|url))?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""<source[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""<video[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""href=["'](https?://[^"']+\.(?:zip|rar|7z|apk|pdf|exe|msi|iso|mp3|mp4|mkv)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE),
            )
            for (pat in patterns) {
                pat.findAll(normHtml).take(8).forEach { match ->
                    val raw = match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: match.value
                    absUrl(raw)?.let { candidates.add(it) }
                }
            }

            // 5. Base64 atob('aHR0c...') links
            Regex("""atob\(\s*['"]([A-Za-z0-9+/=]{16,})['"]\s*\)""").findAll(normHtml).forEach { m ->
                runCatching { String(Base64.decode(m.groupValues[1], Base64.DEFAULT)).trim() }
                    .getOrNull()?.takeIf { it.startsWith("http") }?.let { candidates.add(it) }
            }

            for (cand in candidates.distinct()) {
                val ck = jar.cookieHeaderFor(cand)
                val hdrs = withOriginIfNeeded(
                    buildMap {
                        put("Referer", finalPageUrl)
                        put("User-Agent", USER_AGENT)
                        if (ck.isNotBlank()) put("Cookie", ck)
                    }
                )
                val cl = cand.lowercase()
                val looksLikeStream = ".m3u8" in cl || ".mpd" in cl || "/hls/" in cl || "/manifest" in cl || "/playlist" in cl || "/master" in cl
                if (looksLikeStream) {
                    val insp = inspectStreamUrl(cand, hdrs)
                    if (insp.kind == StreamKind.HLS || insp.kind == StreamKind.DASH) {
                        return@runCatching ProbeResult(
                            kind = "video",
                            url = insp.finalUrl,
                            sourceUrl = rawUrl,
                            title = pageTitle,
                            filename = "$pageTitle.mp4",
                            extractor = "html_extractor",
                            supportsResume = true,
                            directUrl = null,
                            requestHeaders = hdrs,
                        )
                    }
                    if (insp.kind == StreamKind.DEAD || insp.kind == StreamKind.HTML) {
                        continue
                    }
                }
                probeDirectUrlSync(cand, hdrs)?.let { hit ->
                    // Do not grab small site icon images from generic HTML scraping
                    val ext = hit.filename.substringAfterLast('.', "").lowercase()
                    if (ext in mediaAndArchiveExts) {
                        return@runCatching hit.copy(sourceUrl = rawUrl, extractor = "html_extractor")
                    }
                }
            }

            // 6. Follow nested player/cloud iframes (up to depth 2) with Referer + Origin headers
            Regex("""<iframe\b[^>]*\b(?:src|data-src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(normHtml).take(6).forEach { fm ->
                    val emb = absUrl(fm.groupValues[1]) ?: return@forEach
                    val el = emb.lowercase()
                    if (listOf("recaptcha", "hcaptcha", "googletagmanager", "doubleclick", "facebook.com/plugins", "youtube.com/embed/about").none { it in el }) {
                        extractHtmlMediaCandidateSync(emb, depth + 1, finalPageUrl)?.let { return@runCatching it.copy(sourceUrl = rawUrl) }
                    }
                }

            null
        }.getOrNull()
    }
}
