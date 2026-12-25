package com.anylink.downloader.engine

import android.content.Context
import com.anylink.downloader.R
import com.anylink.downloader.model.PlaylistEntry
import com.anylink.downloader.model.ProbeFormat
import com.anylink.downloader.model.ProbeResult
import com.anylink.downloader.model.StreamSession
import com.anylink.downloader.scanner.InstagramWebResolver
import com.anylink.downloader.scanner.SiteVideoScanner
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock as jvmWithLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

object LinkEngine {
    private const val BUNDLED_YTDLP_VERSION = "2026.12.22.232701"
    private const val AUTO_UPDATE_INTERVAL_MS = 6L * 60L * 60L * 1000L

    private val initMutex = Mutex()
    private val updateMutex = Mutex()
    private val ytDlpExecLock = ReentrantReadWriteLock()
    @Volatile
    var isInitialized: Boolean = false
        private set

    private val _engineVersion = MutableStateFlow(BUNDLED_YTDLP_VERSION)
    val engineVersion: StateFlow<String> = _engineVersion.asStateFlow()

    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val probeJsonCache = ConcurrentHashMap<String, Pair<Long, JsonObject>>()
    private const val PROBE_CACHE_TTL_MS = 3L * 60L * 1000L

    private fun ytdlpDir(context: Context): File =
        File(File(context.applicationContext.noBackupFilesDir, "youtubedl-android"), "yt-dlp")

    private fun ytdlpBinary(context: Context): File =
        File(ytdlpDir(context), "yt-dlp")

    private fun stagedUpdateFile(context: Context): File =
        File(context.applicationContext.filesDir, "ytdlp_staged.bin")

    private fun findZipMagicOffset(file: File): Long {
        if (!file.isFile || file.length() < 500_000L) return -1L
        val head = ByteArray(256)
        val n = runCatching { FileInputStream(file).use { it.read(head) } }.getOrDefault(0)
        for (i in 0..(n - 4)) {
            if (head[i] == 0x50.toByte() && head[i + 1] == 0x4B.toByte() &&
                head[i + 2] == 0x03.toByte() && head[i + 3] == 0x04.toByte()
            ) {
                return i.toLong()
            }
        }
        return -1L
    }

    private fun hasZipEndSignature(file: File): Boolean {
        val len = file.length()
        if (len < 22L) return false
        val tailLen = minOf(len, 65_600L).toInt()
        val tail = ByteArray(tailLen)
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - tailLen)
                raf.readFully(tail)
            }
            for (i in (tail.size - 22) downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                ) {
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    internal fun inspectYtDlpArchive(file: File): Pair<Boolean, String?> {
        val startOffset = findZipMagicOffset(file)
        if (startOffset < 0L || !hasZipEndSignature(file)) return false to null
        return runCatching {
            FileInputStream(file).buffered(64 * 1024).use { fis ->
                var skipped = 0L
                while (skipped < startOffset) {
                    val s = fis.skip(startOffset - skipped)
                    if (s <= 0) {
                        if (fis.read() < 0) return@runCatching false to null
                        skipped++
                    } else {
                        skipped += s
                    }
                }
                ZipInputStream(fis).use { zis ->
                    var count = 0
                    var hasMain = false
                    var version: String? = null
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        count++
                        val name = entry.name
                        if (name == "__main__.py" || name == "yt_dlp/__main__.py") {
                            hasMain = true
                        } else if (name == "yt_dlp/version.py") {
                            val txt = zis.readBytes().toString(Charsets.UTF_8)
                            version = Regex("""__version__\s*=\s*['"]([^'"]+)['"]""")
                                .find(txt)?.groupValues?.getOrNull(1)
                        }
                        zis.closeEntry()
                    }
                    val ok = count > 100 && hasMain && !version.isNullOrBlank()
                    ok to version
                }
            }
        }.getOrDefault(false to null)
    }

    internal fun isYtDlpZipHealthy(file: File): Boolean =
        inspectYtDlpArchive(file).first

    internal fun readYtDlpZipVersion(file: File): String? =
        inspectYtDlpArchive(file).second

    internal fun compareYtDlpVersions(a: String?, b: String?): Int {
        val pa = a.orEmpty().split('.', '-', '_').mapNotNull { it.toIntOrNull() }
        val pb = b.orEmpty().split('.', '-', '_').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun syncYtDlpPrefs(context: Context, version: String, displayName: String = "yt-dlp $version") {
        runCatching {
            context.applicationContext.getSharedPreferences("youtubedl-android", Context.MODE_PRIVATE)
                .edit()
                .putString("dlpVersion", version)
                .putString("dlpVersionName", displayName)
                .apply()
        }
    }

    private fun atomicSwapBinaryLocked(context: Context, verifiedSource: File, targetVersion: String, displayName: String = "yt-dlp $targetVersion"): String {
        val dir = ytdlpDir(context).apply { mkdirs() }
        val dest = ytdlpBinary(context)
        val staging = File(dir, "yt-dlp.staging.${System.currentTimeMillis()}")
        verifiedSource.inputStream().use { inp ->
            staging.outputStream().use { out -> inp.copyTo(out) }
        }
        val (ok, zipVer) = inspectYtDlpArchive(staging)
        if (!ok) {
            val diag = "len=${staging.length()}, magic=${findZipMagicOffset(staging)}, eocd=${hasZipEndSignature(staging)}"
            runCatching { staging.delete() }
            throw IllegalStateException("Verified staging failed integrity check ($diag)")
        }
        staging.setExecutable(true, false)
        if (dest.exists()) dest.delete()
        if (!staging.renameTo(dest)) {
            staging.inputStream().use { inp ->
                dest.outputStream().use { out -> inp.copyTo(out) }
            }
            staging.delete()
        }
        dest.setExecutable(true, false)
        val finalVer = zipVer ?: readYtDlpZipVersion(dest) ?: targetVersion
        syncYtDlpPrefs(context, finalVer, displayName)
        _engineVersion.value = finalVer
        return finalVer
    }

    private fun repairOrUpgradeFromBundleLocked(context: Context, forceReplace: Boolean = false): String {
        val appCtx = context.applicationContext
        val dest = ytdlpBinary(appCtx)
        val staged = stagedUpdateFile(appCtx)

        // Apply any verified pending OTA yt-dlp update first if healthier & newer
        if (isYtDlpZipHealthy(staged)) {
            val stagedVer = readYtDlpZipVersion(staged) ?: BUNDLED_YTDLP_VERSION
            val curVer = if (isYtDlpZipHealthy(dest)) readYtDlpZipVersion(dest) else null
            if (!forceReplace || compareYtDlpVersions(stagedVer, BUNDLED_YTDLP_VERSION) >= 0) {
                if (curVer == null || compareYtDlpVersions(stagedVer, curVer) >= 0) {
                    val swapped = runCatching { atomicSwapBinaryLocked(appCtx, staged, stagedVer) }.getOrNull()
                    runCatching { staged.delete() }
                    if (swapped != null) return swapped
                }
            }
            runCatching { staged.delete() }
        }

        val diskHealthy = isYtDlpZipHealthy(dest)
        val diskVer = if (diskHealthy) readYtDlpZipVersion(dest) else null
        if (!forceReplace && diskHealthy && compareYtDlpVersions(diskVer, BUNDLED_YTDLP_VERSION) >= 0) {
            val ver = diskVer ?: BUNDLED_YTDLP_VERSION
            syncYtDlpPrefs(appCtx, ver)
            _engineVersion.value = ver
            return ver
        }

        val dir = ytdlpDir(appCtx).apply { mkdirs() }
        val tmpRaw = File(dir, "yt-dlp.bundled.tmp")
        appCtx.resources.openRawResource(R.raw.ytdlp).use { inp ->
            tmpRaw.outputStream().use { out -> inp.copyTo(out) }
        }
        return try {
            atomicSwapBinaryLocked(appCtx, tmpRaw, BUNDLED_YTDLP_VERSION)
        } finally {
            runCatching { tmpRaw.delete() }
        }
    }

    suspend fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        val disk = ytdlpBinary(appCtx)
        val staged = stagedUpdateFile(appCtx)
        if (isInitialized && isYtDlpZipHealthy(disk) && !staged.exists()) return
        initMutex.withLock {
            withContext(Dispatchers.IO) {
                ytDlpExecLock.writeLock().jvmWithLock {
                    if (!isInitialized) {
                        YoutubeDL.getInstance().init(appCtx)
                        runCatching { FFmpeg.getInstance().init(appCtx) }
                    }
                    repairOrUpgradeFromBundleLocked(appCtx, forceReplace = false)
                    isInitialized = true
                }
            }
        }
    }

    fun executeYtDlpSafe(
        context: Context,
        request: YoutubeDLRequest,
        processId: String? = null,
        callback: ((Float, Long, String) -> Unit)? = null,
    ): YoutubeDLResponse {
        val appCtx = context.applicationContext
        val disk = ytdlpBinary(appCtx)
        if (!isYtDlpZipHealthy(disk)) {
            ytDlpExecLock.writeLock().jvmWithLock {
                if (!isInitialized) {
                    YoutubeDL.getInstance().init(appCtx)
                    runCatching { FFmpeg.getInstance().init(appCtx) }
                    isInitialized = true
                }
                repairOrUpgradeFromBundleLocked(appCtx, forceReplace = true)
            }
        }

        val firstResult = runCatching {
            ytDlpExecLock.readLock().jvmWithLock {
                YoutubeDL.getInstance().execute(request, processId, callback)
            }
        }
        val exc = firstResult.exceptionOrNull() ?: return firstResult.getOrThrow()
        val msgLower = (exc.message.orEmpty() + "\n" + exc.cause?.message.orEmpty()).lowercase()
        val isCorruptZip = "zipimport" in msgLower ||
            "bad local file header" in msgLower ||
            "no module named 'yt_dlp'" in msgLower ||
            "not a zip file" in msgLower
        if (!isCorruptZip) throw exc

        // Self-heal corrupted yt-dlp binary cleanly under exclusive writeLock and retry once
        ytDlpExecLock.writeLock().jvmWithLock {
            repairOrUpgradeFromBundleLocked(appCtx, forceReplace = true)
        }
        return ytDlpExecLock.readLock().jvmWithLock {
            YoutubeDL.getInstance().execute(request, processId, callback)
        }
    }

    suspend fun autoUpdateInBackground(context: Context, autoUpdateEnabled: Boolean = true) {
        val appCtx = context.applicationContext
        runCatching {
            ensureInitialized(appCtx)
            if (!autoUpdateEnabled) return
            val prefs = appCtx.getSharedPreferences("anylink_engine", Context.MODE_PRIVATE)
            val lastCheck = prefs.getLong("last_update_check_ms", 0L)
            val now = System.currentTimeMillis()
            if (now - lastCheck < AUTO_UPDATE_INTERVAL_MS) return
            delay(10_000)
            updateEngine(appCtx, skipIfBusy = true)
            prefs.edit().putLong("last_update_check_ms", System.currentTimeMillis()).apply()
        }.onFailure {
            runCatching {
                val diskVer = readYtDlpZipVersion(ytdlpBinary(appCtx))
                    ?: YoutubeDL.getInstance().version(appCtx)
                    ?: BUNDLED_YTDLP_VERSION
                _engineVersion.value = diskVer
            }
        }
    }

    suspend fun getVersion(context: Context): String = withContext(Dispatchers.IO) {
        runCatching {
            ensureInitialized(context)
            val disk = ytdlpBinary(context)
            val v = readYtDlpZipVersion(disk)
                ?: YoutubeDL.getInstance().version(context.applicationContext)
                ?: BUNDLED_YTDLP_VERSION
            _engineVersion.value = v
            v
        }.getOrDefault(BUNDLED_YTDLP_VERSION)
    }

    suspend fun updateEngine(context: Context, skipIfBusy: Boolean = false): String = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        updateMutex.withLock {
            ensureInitialized(appCtx)
            val disk = ytdlpBinary(appCtx)
            val currentVer = readYtDlpZipVersion(disk) ?: _engineVersion.value

            val channels = listOf(
                "https://api.github.com/repos/yt-dlp/yt-dlp-nightly-builds/releases/latest",
                "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest",
            )
            var releaseTag: String? = null
            var releaseName: String? = null
            var binUrl: String? = null
            for (apiUrl in channels) {
                val hit = runCatching {
                    val req = Request.Builder()
                        .url(apiUrl)
                        .header("User-Agent", HostResolvers.USER_AGENT)
                        .header("Accept", "application/vnd.github+json")
                        .build()
                    HostResolvers.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val obj = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim() ?: "yt-dlp $tag"
                        val assets = obj["assets"]?.jsonArray.orEmpty()
                        val dl = assets.firstNotNullOfOrNull { el ->
                            val ao = runCatching { el.jsonObject }.getOrNull() ?: return@firstNotNullOfOrNull null
                            if (ao["name"]?.jsonPrimitive?.contentOrNull == "yt-dlp") {
                                ao["browser_download_url"]?.jsonPrimitive?.contentOrNull
                            } else null
                        }
                        if (tag.isNotBlank() && !dl.isNullOrBlank()) Triple(tag, name, dl) else null
                    }
                }.getOrNull()
                if (hit != null) {
                    releaseTag = hit.first
                    releaseName = hit.second
                    binUrl = hit.third
                    break
                }
            }

            if (releaseTag.isNullOrBlank() || binUrl.isNullOrBlank()) {
                return@withLock "Engine version: $currentVer"
            }

            if (compareYtDlpVersions(releaseTag, currentVer) <= 0 && isYtDlpZipHealthy(disk)) {
                _engineVersion.value = currentVer
                return@withLock "Engine up to date ($currentVer)"
            }

            val dlTmp = File(appCtx.cacheDir, "ytdlp_dl_${System.currentTimeMillis()}.tmp")
            try {
                val dlReq = Request.Builder()
                    .url(binUrl)
                    .header("User-Agent", HostResolvers.USER_AGENT)
                    .build()
                HostResolvers.httpClient.newCall(dlReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IllegalStateException("Empty engine update body")
                    dlTmp.outputStream().buffered(64 * 1024).use { out ->
                        body.byteStream().copyTo(out)
                    }
                }
                if (!isYtDlpZipHealthy(dlTmp)) {
                    throw IllegalStateException("Downloaded engine package failed ZIP verification")
                }
                val verifiedVer = readYtDlpZipVersion(dlTmp) ?: releaseTag

                val writeLock = ytDlpExecLock.writeLock()
                val acquired = if (skipIfBusy) {
                    writeLock.tryLock(8, TimeUnit.SECONDS)
                } else {
                    writeLock.lock()
                    true
                }
                if (acquired) {
                    try {
                        val finalVer = atomicSwapBinaryLocked(appCtx, dlTmp, verifiedVer, releaseName ?: "yt-dlp $verifiedVer")
                        "Engine updated to $finalVer"
                    } finally {
                        writeLock.unlock()
                    }
                } else {
                    // Downloads currently active — stage verified update for immediate next safe swap
                    val staged = stagedUpdateFile(appCtx)
                    dlTmp.inputStream().use { inp -> staged.outputStream().use { out -> inp.copyTo(out) } }
                    "Engine update staged ($verifiedVer)"
                }
            } finally {
                runCatching { dlTmp.delete() }
            }
        }
    }

    private fun isKnownWebPlatformHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return listOf(
            "youtube.com", "youtu.be", "x.com", "twitter.com", "t.co",
            "instagram.com", "instagr.am", "threads.net", "threads.com",
            "tiktok.com", "facebook.com", "fb.watch", "fb.com", "fb.gg", "vimeo.com",
            "dailymotion.com", "dai.ly", "pinterest.", "pin.it",
            "bilibili.com", "bilibili.tv", "b23.tv", "douyin.com", "kuaishou.com",
            "reddit.com", "redd.it", "twitch.tv", "soundcloud.com",
            "rumble.com", "streamable.com", "ok.ru", "vk.com", "vkvideo.ru",
        ).any { it in host }
    }

    fun isYouTubeVideoUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val host = parsed.host.lowercase()
        val isYt = host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtube-nocookie.com"
        if (!isYt) return false
        val path = parsed.encodedPath.lowercase()
        val isPlaylistOnly = "/playlist" in path || (!parsed.queryParameter("list").isNullOrBlank() && parsed.queryParameter("v").isNullOrBlank())
        if (isPlaylistOnly) return false
        return host == "youtu.be" ||
            !parsed.queryParameter("v").isNullOrBlank() ||
            "/shorts/" in path ||
            "/live/" in path ||
            "/embed/" in path
    }

    private fun isYouTubeHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtube-nocookie.com"
    }

    suspend fun resolveYouTubeInstantPreview(rawUrl: String): ProbeResult? = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (!isYouTubeVideoUrl(clean)) return@withContext null
        runCatching {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val req = Request.Builder()
                .url("https://www.youtube.com/oembed?url=$encoded&format=json")
                .header("User-Agent", HostResolvers.USER_AGENT)
                .header("Accept", "application/json")
                .build()
            HostResolvers.fastHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = jsonParser.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val titleRaw = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (titleRaw.isBlank()) return@use null
                val safeTitle = HostResolvers.sanitizeFilename(titleRaw, "youtube_video")
                val thumb = obj["thumbnail_url"]?.jsonPrimitive?.contentOrNull
                ProbeResult(
                    kind = "video",
                    url = clean,
                    sourceUrl = clean,
                    title = safeTitle,
                    filename = "$safeTitle.mp4",
                    thumbnail = thumb,
                    extractor = "youtube",
                    formats = defaultVideoFormats(),
                    supportsResume = true,
                )
            }
        }.getOrNull()
    }

    suspend fun probeUrl(
        context: Context,
        rawUrl: String,
        teraboxNdus: String = "",
        refererHint: String? = null,
    ): ProbeResult = withContext(Dispatchers.IO) {
        val origUrl = rawUrl.trim()
        require(origUrl.startsWith("http://") || origUrl.startsWith("https://")) {
            "Enter a valid http:// or https:// link"
        }
        val url = HostResolvers.rewriteShareUrl(origUrl)

        // 1. Dedicated cloud-host & multi-server resolver (HubCloud, HubDrive, 4KHDHub, GreenMotors, Pixeldrain .com/.dev/.net HTTP 451 check, VidBox, GDFlix, FilePress)
        CloudHostResolver.resolve(url)?.let { return@withContext it.copy(sourceUrl = origUrl) }

        // 1a. Fast native platform & cloud resolvers (TeraBox, X/Twitter, Pinterest, Vimeo, Dailymotion, GoFile, Buzzheavier, Krakenfiles, etc.)
        HostResolvers.probeSpecialHost(url, teraboxNdus, context)?.let { return@withContext it }

        // 1a-i. Known streaming embed players (e.g., VidBox Flux/Crate servers) -> skip slow yt-dlp, extract HTML or WebView stream directly
        if (CloudHostResolver.isEmbedPlayerHost(url)) {
            HostResolvers.extractHtmlMediaCandidateSync(url, referer = refererHint)?.let {
                return@withContext it.copy(sourceUrl = origUrl)
            }
            val sniffedEmbed = SiteVideoScanner.scanPage(context, url, timeoutMs = 18_000L, initialReferer = refererHint)
            for (item in sniffedEmbed.take(4)) {
                val insp = HostResolvers.inspectStreamUrl(item.url, item.requestHeaders)
                if (insp.kind == HostResolvers.StreamKind.HLS || insp.kind == HostResolvers.StreamKind.DASH || insp.kind == HostResolvers.StreamKind.MEDIA) {
                    val cleanTitle = HostResolvers.sanitizeFilename(item.title, "stream")
                    return@withContext ProbeResult(
                        kind = "video",
                        url = insp.finalUrl,
                        sourceUrl = origUrl,
                        title = cleanTitle.substringBeforeLast('.'),
                        filename = "${cleanTitle.substringBeforeLast('.')}.mp4",
                        filesize = item.sizeBytes.takeIf { it > 0L },
                        extractor = "webview_sniffer",
                        supportsResume = insp.kind == HostResolvers.StreamKind.MEDIA,
                        directUrl = if (insp.kind == HostResolvers.StreamKind.MEDIA) insp.finalUrl else null,
                        requestHeaders = HostResolvers.withOriginIfNeeded(item.requestHeaders),
                    )
                }
            }
            throw IllegalStateException("This streaming server didn't return a playable stream — try another server from the list or Site Scanner (Beta).")
        }

        // 1a-ii. SPA movie aggregator embed routing (e.g., CineJoy -> player iframe -> WebView stream capture)
        val embedCands = HostResolvers.resolveCineJoyEmbedCandidates(url)
        if (embedCands.isNotEmpty()) {
            for ((embedUrl, embedRef) in embedCands.take(3)) {
                HostResolvers.extractHtmlMediaCandidateSync(embedUrl, referer = embedRef)?.let {
                    return@withContext it.copy(sourceUrl = origUrl)
                }
                val sniffedEmbed = SiteVideoScanner.scanPage(context, embedUrl, timeoutMs = 18_000L, initialReferer = embedRef)
                for (item in sniffedEmbed.take(4)) {
                    val insp = HostResolvers.inspectStreamUrl(item.url, item.requestHeaders)
                    if (insp.kind == HostResolvers.StreamKind.HLS || insp.kind == HostResolvers.StreamKind.DASH || insp.kind == HostResolvers.StreamKind.MEDIA) {
                        val cleanTitle = HostResolvers.sanitizeFilename(item.title, "movie_stream")
                        return@withContext ProbeResult(
                            kind = "video",
                            url = insp.finalUrl,
                            sourceUrl = origUrl,
                            title = cleanTitle.substringBeforeLast('.'),
                            filename = "${cleanTitle.substringBeforeLast('.')}.mp4",
                            filesize = item.sizeBytes.takeIf { it > 0L },
                            extractor = "webview_sniffer",
                            supportsResume = insp.kind == HostResolvers.StreamKind.MEDIA,
                            directUrl = if (insp.kind == HostResolvers.StreamKind.MEDIA) insp.finalUrl else null,
                            requestHeaders = HostResolvers.withOriginIfNeeded(item.requestHeaders),
                        )
                    }
                }
            }
            throw IllegalStateException("Could not extract a playable stream from this player right now. Try opening the link in Site Scanner (Beta) and tapping Play.")
        }

        // 1b. Instagram Reels / Posts / Carousels / Share links via real Chromium WebView TLS + Polaris GraphQL
        val lowerUrl = url.lowercase()
        val isIgHost = "instagram.com/" in lowerUrl || "instagr.am/" in lowerUrl
        if (isIgHost && listOf("/reel/", "/reels/", "/p/", "/tv/", "/share/").any { it in lowerUrl }) {
            runCatching { InstagramWebResolver.resolvePublicMedia(context, url) }
                .getOrNull()?.let { return@withContext it }
        }

        // 2. Direct file HEAD/Range inspection (skip wasteful HEAD probe on known social/video HTML platforms)
        if (!isKnownWebPlatformHost(url)) {
            HostResolvers.probeDirectUrlSync(url)?.let { return@withContext it }
        }

        // 3. yt-dlp metadata extraction (YouTube, Instagram, Threads, Bilibili, Douyin, Kuaishou, TikTok, etc.)
        var ytDlpErrorMsg: String? = null
        runCatching {
            ensureInitialized(context)
            val parsedU = url.toHttpUrlOrNull()
            val hasPlaylistIntent = parsedU != null && (
                "/playlist" in parsedU.encodedPath.lowercase() ||
                    (!parsedU.queryParameter("list").isNullOrBlank() && parsedU.queryParameter("v").isNullOrBlank())
                )
            val isYt = isYouTubeHost(url)
            val req = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                if (hasPlaylistIntent) addOption("--flat-playlist") else addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--skip-download")
                addOption("--no-check-certificates")
                addOption("--no-check-formats")
                addOption("--force-ipv4")
                addOption("--retries", "1")
                addOption("--extractor-retries", "1")
                addOption("--socket-timeout", "10")
                if (isYt && !hasPlaylistIntent) {
                    addOption("--extractor-args", "youtube:skip=translated_subs,hls")
                }
            }
            val resp = executeYtDlpSafe(context, req, null, null)
            val out = resp.out.orEmpty().trim()
            if (out.isNotEmpty()) {
                val jsonLine = out.lineSequence().lastOrNull { it.trimStart().startsWith("{") } ?: out
                val obj = jsonParser.parseToJsonElement(jsonLine).jsonObject
                if (probeJsonCache.size > 16) probeJsonCache.clear()
                val nowMs = System.currentTimeMillis()
                probeJsonCache[origUrl] = nowMs to obj
                probeJsonCache[url] = nowMs to obj
                return@withContext parseYtDlpProbe(origUrl, obj)
            }
        }.onFailure { exc ->
            val raw = exc.message.orEmpty()
            ytDlpErrorMsg = raw.lines()
                .map { it.trim() }
                .lastOrNull { it.startsWith("ERROR:", ignoreCase = true) && "Unsupported URL" !in it }
                ?.take(180)
        }

        // 4. Native platform fallbacks (Meta Instagram/Threads, Douyin/Kuaishou/Bilibili, etc.)
        HostResolvers.resolveSocialFallback(url, context)?.let { return@withContext it }

        // 5. Deep HTML / Next.js / packed JS / MediaFire / Google Drive / iframe extractor
        HostResolvers.extractHtmlMediaCandidateSync(url)?.let { return@withContext it }

        // 6. Fast WebView Sniffer fallback for JS-protected movie/file sites (skip known SPA social blockers so probe returns quickly)
        val skipAutoSniffer = isKnownWebPlatformHost(url)
        val sniffed = if (!skipAutoSniffer) {
            SiteVideoScanner.scanPage(context, url, timeoutMs = 12_000L)
        } else {
            emptyList()
        }
        if (sniffed.isNotEmpty()) {
            val best = sniffed.first()
            val cleanTitle = HostResolvers.sanitizeFilename(best.title, "stream")
            val fname = if (best.isHls && !cleanTitle.endsWith(".mp4", ignoreCase = true)) {
                "${cleanTitle.substringBeforeLast('.')}.mp4"
            } else if ('.' in cleanTitle) {
                cleanTitle
            } else {
                "$cleanTitle.mp4"
            }
            return@withContext ProbeResult(
                kind = if (best.isDirectDownload && !best.isHls) "direct" else "video",
                url = best.url,
                sourceUrl = origUrl,
                title = cleanTitle.substringBeforeLast('.'),
                filename = fname,
                filesize = best.sizeBytes.takeIf { it > 0L },
                extractor = "webview_sniffer",
                supportsResume = !best.isHls,
                directUrl = if (best.isDirectDownload && !best.isHls) best.url else null,
                requestHeaders = best.requestHeaders,
            )
        }

        throw IllegalStateException(
            ytDlpErrorMsg?.takeIf { it.isNotBlank() }
                ?: "Could not find a playable stream or downloadable file at this link."
        )
    }

    suspend fun resolveStreamSession(
        context: Context,
        rawUrl: String,
        audioOnly: Boolean = false,
        teraboxNdus: String = "",
        directStreamUrl: String? = null,
        alternateStreamUrl: String? = null,
        overrideTitle: String? = null,
        overrideHeaders: Map<String, String> = emptyMap(),
        megaSpec: String? = null,
    ): StreamSession = withContext(Dispatchers.IO) {
        if (!megaSpec.isNullOrBlank()) {
            val localUrl = MegaStreamProxy.startProxy(megaSpec)
            val ext = overrideTitle?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val isAudio = audioOnly || ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
            return@withContext StreamSession(
                streamUrl = localUrl,
                sourceUrl = rawUrl,
                title = overrideTitle?.takeIf { it.isNotBlank() } ?: "MEGA Stream",
                extractor = "MEGA",
                isVideo = !isAudio,
                isHls = false,
                requestHeaders = emptyMap(),
                megaSpec = megaSpec,
            )
        }
        if (!directStreamUrl.isNullOrBlank()) {
            val lower = directStreamUrl.lowercase()
            if ("share/streaming" in lower || "api/streaming" in lower || "m3u8_auto" in lower) {
                val proxyPlaylistUrl = TeraBoxHlsProxy.startVodPlaylistProxy(directStreamUrl, overrideHeaders)
                return@withContext StreamSession(
                    streamUrl = proxyPlaylistUrl,
                    sourceUrl = rawUrl,
                    title = overrideTitle?.takeIf { it.isNotBlank() } ?: "Stream",
                    extractor = "TeraBox",
                    isVideo = !audioOnly,
                    isHls = true,
                    requestHeaders = emptyMap(),
                )
            }
            val isTb = HostResolvers.isTeraBoxUrl(rawUrl) || HostResolvers.isTeraBoxUrl(directStreamUrl)
            var resolvedStream = directStreamUrl
            var resolvedHeaders = HostResolvers.withOriginIfNeeded(overrideHeaders)
            if (isTb) {
                val cdn = HostResolvers.resolveTeraBoxDownloadSource(directStreamUrl, overrideHeaders)
                val cdnWorks = HostResolvers.probeDirectUrlSync(cdn.first, cdn.second) != null
                if (!cdnWorks && !alternateStreamUrl.isNullOrBlank()) {
                    val proxyPlaylistUrl = TeraBoxHlsProxy.startVodPlaylistProxy(alternateStreamUrl, overrideHeaders)
                    return@withContext StreamSession(
                        streamUrl = proxyPlaylistUrl,
                        sourceUrl = rawUrl,
                        title = overrideTitle?.takeIf { it.isNotBlank() } ?: "Stream",
                        extractor = "TeraBox",
                        isVideo = !audioOnly,
                        isHls = true,
                        mimeType = "application/x-mpegURL",
                        thumbnail = null,
                        requestHeaders = emptyMap(),
                    )
                }
                resolvedStream = cdn.first
                resolvedHeaders = HostResolvers.withOriginIfNeeded(cdn.second)
            }
            val insp = HostResolvers.inspectStreamUrl(resolvedStream, resolvedHeaders)
            if (insp.kind == HostResolvers.StreamKind.HTML || insp.kind == HostResolvers.StreamKind.DEAD) {
                if (!alternateStreamUrl.isNullOrBlank()) {
                    val altLower = alternateStreamUrl.lowercase()
                    if ("share/streaming" in altLower || "api/streaming" in altLower || "m3u8_auto" in altLower) {
                        val proxyPlaylistUrl = TeraBoxHlsProxy.startVodPlaylistProxy(alternateStreamUrl, overrideHeaders)
                        return@withContext StreamSession(
                            streamUrl = proxyPlaylistUrl,
                            sourceUrl = rawUrl,
                            title = overrideTitle?.takeIf { it.isNotBlank() } ?: "Stream",
                            extractor = if (isTb) "TeraBox" else "Stream",
                            isVideo = !audioOnly,
                            isHls = true,
                            mimeType = "application/x-mpegURL",
                            requestHeaders = emptyMap(),
                        )
                    }
                }
                val recovered = attemptStreamRecovery(
                    context = context,
                    candidateUrl = resolvedStream,
                    sourceUrl = rawUrl,
                    headers = resolvedHeaders,
                    title = overrideTitle?.takeIf { it.isNotBlank() } ?: "Inline Stream",
                    extractor = if (isTb) "TeraBox" else "Stream",
                    audioOnly = audioOnly,
                    thumbnail = null,
                )
                if (recovered != null) return@withContext recovered
                if (insp.kind == HostResolvers.StreamKind.HTML) {
                    throw IllegalStateException("This link returned a webpage instead of a playable stream — try downloading or Site Scanner.")
                }
            }
            val finalUrl = if (insp.kind != HostResolvers.StreamKind.DEAD) insp.finalUrl else resolvedStream
            val isHls = insp.kind == HostResolvers.StreamKind.HLS ||
                (insp.kind == HostResolvers.StreamKind.DEAD && ".m3u8" in finalUrl.lowercase())
            val isDash = insp.kind == HostResolvers.StreamKind.DASH ||
                (insp.kind == HostResolvers.StreamKind.DEAD && ".mpd" in finalUrl.lowercase())
            val ext = overrideTitle?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val isAudio = audioOnly || ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
            return@withContext StreamSession(
                streamUrl = finalUrl,
                sourceUrl = rawUrl,
                title = overrideTitle?.takeIf { it.isNotBlank() } ?: "Inline Stream",
                extractor = if (isTb) "TeraBox" else "Stream",
                isVideo = !isAudio,
                isHls = isHls,
                mimeType = when {
                    isHls -> "application/x-mpegURL"
                    isDash -> "application/dash+xml"
                    else -> null
                },
                requestHeaders = resolvedHeaders,
                fallbackStreamUrl = alternateStreamUrl,
                fallbackHeaders = overrideHeaders,
                fallbackIsHls = alternateStreamUrl != null,
            )
        }

        val cachedObj = probeJsonCache[rawUrl]?.takeIf { System.currentTimeMillis() - it.first < PROBE_CACHE_TTL_MS }?.second
            ?: probeJsonCache[HostResolvers.rewriteShareUrl(rawUrl)]?.takeIf { System.currentTimeMillis() - it.first < PROBE_CACHE_TTL_MS }?.second
        val probe = cachedObj?.let { parseYtDlpProbe(rawUrl, it) }
            ?: probeUrl(context, rawUrl, teraboxNdus, refererHint = overrideHeaders["Referer"])
        if (!probe.megaSpec.isNullOrBlank() && probe.extractor == "MEGA") {
            val localUrl = MegaStreamProxy.startProxy(probe.megaSpec)
            val ext = probe.filename.substringAfterLast('.', "").lowercase()
            val isAudio = audioOnly || ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
            return@withContext StreamSession(
                streamUrl = localUrl,
                sourceUrl = rawUrl,
                title = overrideTitle ?: probe.title,
                extractor = "MEGA",
                isVideo = !isAudio,
                isHls = false,
                thumbnail = probe.thumbnail,
                requestHeaders = emptyMap(),
                megaSpec = probe.megaSpec,
            )
        }
        val probeLower = probe.url.lowercase()
        if ("share/streaming" in probeLower || "api/streaming" in probeLower || "m3u8_auto" in probeLower) {
            val proxyPlaylistUrl = TeraBoxHlsProxy.startVodPlaylistProxy(probe.url, probe.requestHeaders)
            return@withContext StreamSession(
                streamUrl = proxyPlaylistUrl,
                sourceUrl = rawUrl,
                title = overrideTitle ?: probe.title,
                extractor = probe.extractor,
                isVideo = !audioOnly,
                isHls = true,
                thumbnail = probe.thumbnail,
                requestHeaders = emptyMap(),
            )
        }
        val isDirectStreamable = probe.kind == "direct" ||
            ".m3u8" in probeLower ||
            probe.extractor == "webview_sniffer" ||
            probe.extractor == "html_extractor"

        if (isDirectStreamable) {
            val ext = probe.filename.substringAfterLast('.', "").lowercase()
            val isAudio = audioOnly || ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
            var playUrl = probe.url
            var playHdrs = HostResolvers.withOriginIfNeeded(probe.requestHeaders)
            if (probe.extractor == "TeraBox") {
                val cdn = HostResolvers.resolveTeraBoxDownloadSource(probe.url, probe.requestHeaders)
                val cdnWorks = HostResolvers.probeDirectUrlSync(cdn.first, cdn.second) != null
                if (!cdnWorks && !probe.alternateStreamUrl.isNullOrBlank()) {
                    val proxyPlaylistUrl = TeraBoxHlsProxy.startVodPlaylistProxy(probe.alternateStreamUrl, probe.requestHeaders)
                    return@withContext StreamSession(
                        streamUrl = proxyPlaylistUrl,
                        sourceUrl = rawUrl,
                        title = overrideTitle ?: probe.title,
                        extractor = probe.extractor,
                        isVideo = !isAudio,
                        isHls = true,
                        mimeType = "application/x-mpegURL",
                        thumbnail = probe.thumbnail,
                        requestHeaders = emptyMap(),
                    )
                }
                playUrl = cdn.first
                playHdrs = HostResolvers.withOriginIfNeeded(cdn.second)
            }
            val insp = HostResolvers.inspectStreamUrl(playUrl, playHdrs)
            if (insp.kind == HostResolvers.StreamKind.HTML || insp.kind == HostResolvers.StreamKind.DEAD) {
                val recovered = attemptStreamRecovery(
                    context = context,
                    candidateUrl = playUrl,
                    sourceUrl = rawUrl,
                    headers = playHdrs,
                    title = overrideTitle ?: probe.title,
                    extractor = probe.extractor,
                    audioOnly = isAudio,
                    thumbnail = probe.thumbnail,
                )
                if (recovered != null) return@withContext recovered
                if (insp.kind == HostResolvers.StreamKind.HTML) {
                    throw IllegalStateException("This link returned a webpage instead of a playable stream — try downloading or Site Scanner.")
                }
            }
            val finalUrl = if (insp.kind != HostResolvers.StreamKind.DEAD) insp.finalUrl else playUrl
            val isHls = insp.kind == HostResolvers.StreamKind.HLS ||
                (insp.kind == HostResolvers.StreamKind.DEAD && ".m3u8" in finalUrl.lowercase())
            val isDash = insp.kind == HostResolvers.StreamKind.DASH ||
                (insp.kind == HostResolvers.StreamKind.DEAD && ".mpd" in finalUrl.lowercase())
            return@withContext StreamSession(
                streamUrl = finalUrl,
                sourceUrl = rawUrl,
                title = overrideTitle ?: probe.title,
                extractor = probe.extractor,
                isVideo = !isAudio,
                isHls = isHls,
                mimeType = when {
                    isHls -> "application/x-mpegURL"
                    isDash -> "application/dash+xml"
                    else -> null
                },
                thumbnail = probe.thumbnail,
                requestHeaders = playHdrs,
                fallbackStreamUrl = probe.alternateStreamUrl,
                fallbackHeaders = probe.requestHeaders,
                fallbackIsHls = probe.alternateStreamUrl != null,
            )
        }

        if (CloudHostResolver.isEmbedPlayerHost(probe.url)) {
            val embedProbe = probeUrl(
                context = context,
                rawUrl = probe.url,
                teraboxNdus = teraboxNdus,
                refererHint = probe.requestHeaders["Referer"] ?: overrideHeaders["Referer"],
            )
            val playHdrs = HostResolvers.withOriginIfNeeded(embedProbe.requestHeaders)
            val insp = HostResolvers.inspectStreamUrl(embedProbe.url, playHdrs)
            val finalUrl = if (insp.kind != HostResolvers.StreamKind.DEAD) insp.finalUrl else embedProbe.url
            val isHls = insp.kind == HostResolvers.StreamKind.HLS || ".m3u8" in finalUrl.lowercase()
            val isDash = insp.kind == HostResolvers.StreamKind.DASH || ".mpd" in finalUrl.lowercase()
            return@withContext StreamSession(
                streamUrl = finalUrl,
                sourceUrl = rawUrl,
                title = overrideTitle ?: probe.title,
                extractor = embedProbe.extractor,
                isVideo = !audioOnly,
                isHls = isHls,
                mimeType = when {
                    isHls -> "application/x-mpegURL"
                    isDash -> "application/dash+xml"
                    else -> null
                },
                thumbnail = probe.thumbnail,
                requestHeaders = playHdrs,
            )
        }

        // Resolve progressive or split HD video+audio URLs from yt-dlp (reusing cached probe JSON when fresh!)
        val obj = cachedObj ?: run {
            ensureInitialized(context)
            val req = YoutubeDLRequest(probe.url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--skip-download")
                addOption("--no-check-certificates")
                addOption("--no-check-formats")
                addOption("--force-ipv4")
                addOption("--socket-timeout", "10")
                if (isYouTubeHost(probe.url)) {
                    addOption("--extractor-args", "youtube:skip=translated_subs,hls")
                }
            }
            val resp = executeYtDlpSafe(context, req, null, null)
            val out = resp.out.orEmpty().trim()
            val jsonLine = out.lineSequence().lastOrNull { it.trimStart().startsWith("{") } ?: out
            jsonParser.parseToJsonElement(jsonLine).jsonObject
        }

        val formats = obj["formats"]?.jsonArray.orEmpty()
            .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            .filter { !it["url"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }

        var streamUrl = ""
        var audioUrl: String? = null
        var pickedProtocol = ""
        var pickedExt = ""
        if (audioOnly) {
            val bestAud = formats.filter {
                it["acodec"]?.jsonPrimitive?.contentOrNull !in setOf(null, "none") &&
                    it["vcodec"]?.jsonPrimitive?.contentOrNull in setOf(null, "none")
            }.maxByOrNull { it["abr"]?.jsonPrimitive?.doubleOrNull ?: 0.0 } ?: formats.lastOrNull()
            streamUrl = bestAud?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()
            pickedProtocol = bestAud?.get("protocol")?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            pickedExt = bestAud?.get("ext")?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
        } else {
            val combined = formats.filter {
                it["acodec"]?.jsonPrimitive?.contentOrNull !in setOf(null, "none") &&
                    it["vcodec"]?.jsonPrimitive?.contentOrNull !in setOf(null, "none") &&
                    (it["height"]?.jsonPrimitive?.intOrNull ?: 0) <= 1080
            }.maxWithOrNull(
                compareBy<JsonObject>(
                    {
                        val proto = it["protocol"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                        if (proto == "https" || proto == "http") 1 else 0
                    },
                    { if (it["ext"]?.jsonPrimitive?.contentOrNull == "mp4") 1 else 0 },
                    { if (it["vcodec"]?.jsonPrimitive?.contentOrNull?.startsWith("avc1") == true) 1 else 0 },
                    { it["height"]?.jsonPrimitive?.intOrNull ?: 0 },
                )
            )
            if (combined != null) {
                streamUrl = combined["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                pickedProtocol = combined["protocol"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                pickedExt = combined["ext"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            } else {
                val bestVid = formats.filter {
                    it["vcodec"]?.jsonPrimitive?.contentOrNull !in setOf(null, "none") &&
                        it["acodec"]?.jsonPrimitive?.contentOrNull in setOf(null, "none") &&
                        (it["height"]?.jsonPrimitive?.intOrNull ?: 0) <= 1080
                }.maxWithOrNull(
                    compareBy<JsonObject>(
                        { if (it["vcodec"]?.jsonPrimitive?.contentOrNull?.startsWith("avc1") == true) 1 else 0 },
                        { it["height"]?.jsonPrimitive?.intOrNull ?: 0 },
                    )
                )
                val bestAud = formats.filter {
                    it["acodec"]?.jsonPrimitive?.contentOrNull !in setOf(null, "none") &&
                        it["vcodec"]?.jsonPrimitive?.contentOrNull in setOf(null, "none")
                }.maxWithOrNull(
                    compareBy<JsonObject>(
                        { if (it["ext"]?.jsonPrimitive?.contentOrNull == "m4a") 1 else 0 },
                        { it["abr"]?.jsonPrimitive?.doubleOrNull ?: 0.0 },
                    )
                )
                if (bestVid != null) {
                    streamUrl = bestVid["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    pickedProtocol = bestVid["protocol"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                    pickedExt = bestVid["ext"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                    audioUrl = bestAud?.get("url")?.jsonPrimitive?.contentOrNull
                }
            }
        }
        if (streamUrl.isBlank()) {
            streamUrl = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            pickedProtocol = obj["protocol"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            pickedExt = obj["ext"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
        }
        if (streamUrl.isBlank()) {
            throw IllegalStateException("No playable stream URL found — try downloading instead.")
        }

        val httpHdrs = obj["http_headers"]?.jsonObject?.entries
            ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
            ?.toMap()
            ?: emptyMap()
        val isHls = "m3u8" in pickedProtocol || pickedExt == "m3u8" || ".m3u8" in streamUrl.lowercase()
        val isDash = "dash" in pickedProtocol || pickedExt == "mpd" || ".mpd" in streamUrl.lowercase()

        StreamSession(
            streamUrl = streamUrl,
            audioStreamUrl = audioUrl,
            sourceUrl = rawUrl,
            title = overrideTitle ?: obj["title"]?.jsonPrimitive?.contentOrNull ?: probe.title,
            extractor = probe.extractor,
            isVideo = !audioOnly,
            isHls = isHls,
            mimeType = when {
                isHls -> "application/x-mpegURL"
                isDash -> "application/dash+xml"
                else -> null
            },
            thumbnail = obj["thumbnail"]?.jsonPrimitive?.contentOrNull ?: probe.thumbnail,
            requestHeaders = HostResolvers.withOriginIfNeeded(probe.requestHeaders + httpHdrs),
        )
    }

    private suspend fun attemptStreamRecovery(
        context: Context,
        candidateUrl: String,
        sourceUrl: String,
        headers: Map<String, String>,
        title: String,
        extractor: String,
        audioOnly: Boolean,
        thumbnail: String?,
    ): StreamSession? {
        val htmlTargets = buildList {
            if (candidateUrl.startsWith("http")) add(candidateUrl)
            if (sourceUrl.startsWith("http") && sourceUrl != candidateUrl) add(sourceUrl)
        }
        for (target in htmlTargets) {
            val extracted = HostResolvers.extractHtmlMediaCandidateSync(
                rawUrl = target,
                referer = headers["Referer"],
            )
            if (extracted != null && extracted.url != candidateUrl) {
                val exHdrs = HostResolvers.withOriginIfNeeded(extracted.requestHeaders)
                val insp = HostResolvers.inspectStreamUrl(extracted.url, exHdrs)
                if (insp.kind == HostResolvers.StreamKind.HLS || insp.kind == HostResolvers.StreamKind.DASH || insp.kind == HostResolvers.StreamKind.MEDIA) {
                    return StreamSession(
                        streamUrl = insp.finalUrl,
                        sourceUrl = sourceUrl,
                        title = title.ifBlank { extracted.title },
                        extractor = extracted.extractor,
                        isVideo = !audioOnly,
                        isHls = insp.kind == HostResolvers.StreamKind.HLS,
                        mimeType = when (insp.kind) {
                            HostResolvers.StreamKind.HLS -> "application/x-mpegURL"
                            HostResolvers.StreamKind.DASH -> "application/dash+xml"
                            else -> null
                        },
                        thumbnail = thumbnail ?: extracted.thumbnail,
                        requestHeaders = exHdrs,
                    )
                }
            }
        }
        val scanTarget = sourceUrl.takeIf { it.startsWith("http") && !isKnownWebPlatformHost(it) }
            ?: candidateUrl.takeIf { it.startsWith("http") && !isKnownWebPlatformHost(it) }
            ?: return null
        val sniffed = SiteVideoScanner.scanPage(context, scanTarget, timeoutMs = 12_000L)
        for (item in sniffed.take(4)) {
            if (item.url == candidateUrl) continue
            val sHdrs = HostResolvers.withOriginIfNeeded(item.requestHeaders)
            val insp = HostResolvers.inspectStreamUrl(item.url, sHdrs)
            if (insp.kind == HostResolvers.StreamKind.HLS || insp.kind == HostResolvers.StreamKind.DASH || insp.kind == HostResolvers.StreamKind.MEDIA) {
                return StreamSession(
                    streamUrl = insp.finalUrl,
                    sourceUrl = sourceUrl,
                    title = title.ifBlank { item.title },
                    extractor = "webview_sniffer",
                    isVideo = !audioOnly,
                    isHls = insp.kind == HostResolvers.StreamKind.HLS,
                    mimeType = when (insp.kind) {
                        HostResolvers.StreamKind.HLS -> "application/x-mpegURL"
                        HostResolvers.StreamKind.DASH -> "application/dash+xml"
                        else -> null
                    },
                    thumbnail = thumbnail,
                    requestHeaders = sHdrs,
                )
            }
        }
        return null
    }

    suspend fun recoverStreamSession(
        context: Context,
        failed: StreamSession,
    ): StreamSession? = withContext(Dispatchers.IO) {
        if ("127.0.0.1" in failed.streamUrl) return@withContext null
        attemptStreamRecovery(
            context = context,
            candidateUrl = failed.streamUrl,
            sourceUrl = failed.sourceUrl,
            headers = failed.requestHeaders,
            title = failed.title,
            extractor = failed.extractor,
            audioOnly = !failed.isVideo,
            thumbnail = failed.thumbnail,
        )
    }

    private fun parseYtDlpProbe(url: String, obj: JsonObject): ProbeResult {
        val titleRaw = obj["title"]?.jsonPrimitive?.contentOrNull ?: "AnyLink Media"
        val safeTitle = HostResolvers.sanitizeFilename(titleRaw, "AnyLink Media")
        val extractor = obj["extractor"]?.jsonPrimitive?.contentOrNull
            ?: obj["extractor_key"]?.jsonPrimitive?.contentOrNull
            ?: "yt-dlp"
        val thumbnail = obj["thumbnail"]?.jsonPrimitive?.contentOrNull
        val duration = obj["duration"]?.jsonPrimitive?.doubleOrNull
        val entriesJson = obj["entries"]?.jsonArray

        if (entriesJson != null && entriesJson.isNotEmpty()) {
            val entries = entriesJson.mapIndexedNotNull { idx, elem ->
                val e = runCatching { elem.jsonObject }.getOrNull() ?: return@mapIndexedNotNull null
                val entryUrl = e["webpage_url"]?.jsonPrimitive?.contentOrNull
                    ?: e["url"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapIndexedNotNull null
                if (!entryUrl.startsWith("http")) return@mapIndexedNotNull null
                PlaylistEntry(
                    id = e["id"]?.jsonPrimitive?.contentOrNull ?: "item_$idx",
                    title = e["title"]?.jsonPrimitive?.contentOrNull ?: "Track ${idx + 1}",
                    url = entryUrl,
                    duration = e["duration"]?.jsonPrimitive?.doubleOrNull,
                )
            }
            if (entries.isNotEmpty()) {
                return ProbeResult(
                    kind = "video",
                    url = url,
                    title = safeTitle,
                    filename = "$safeTitle.mp4",
                    thumbnail = thumbnail,
                    extractor = extractor,
                    isPlaylist = true,
                    playlistEntries = entries,
                    formats = defaultVideoFormats(),
                )
            }
        }

        val rawFormats = obj["formats"]?.jsonArray.orEmpty()
        val bestAudioSize = rawFormats.mapNotNull { item ->
            val f = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
            val vcodec = f["vcodec"]?.jsonPrimitive?.contentOrNull ?: "none"
            val acodec = f["acodec"]?.jsonPrimitive?.contentOrNull ?: "none"
            if (vcodec != "none" || acodec == "none") return@mapNotNull null
            f["filesize"]?.jsonPrimitive?.longOrNull ?: f["filesize_approx"]?.jsonPrimitive?.longOrNull
        }.maxOrNull() ?: 0L

        val byHeight = linkedMapOf<Int, ProbeFormat>()
        for (item in rawFormats) {
            val f = runCatching { item.jsonObject }.getOrNull() ?: continue
            val fmtId = f["format_id"]?.jsonPrimitive?.contentOrNull ?: continue
            val vcodec = f["vcodec"]?.jsonPrimitive?.contentOrNull ?: "none"
            if (vcodec == "none") continue
            val acodec = f["acodec"]?.jsonPrimitive?.contentOrNull ?: "none"
            val height = f["height"]?.jsonPrimitive?.intOrNull ?: continue
            val rawSize = f["filesize"]?.jsonPrimitive?.longOrNull
                ?: f["filesize_approx"]?.jsonPrimitive?.longOrNull
            val combinedSize = if (rawSize != null && rawSize > 0L && acodec == "none" && bestAudioSize > 0L) {
                rawSize + bestAudioSize
            } else {
                rawSize
            }
            val ext = f["ext"]?.jsonPrimitive?.contentOrNull ?: "mp4"
            val label = when {
                height >= 2160 -> "4K (${height}p)"
                height >= 1440 -> "2K (${height}p)"
                else -> "${height}p HD"
            }
            val selector = "bestvideo[height<=$height]+bestaudio/best[height<=$height]/$fmtId"
            val existing = byHeight[height]
            if (existing == null || (combinedSize ?: 0L) > (existing.filesize ?: 0L)) {
                byHeight[height] = ProbeFormat(
                    formatId = selector,
                    label = label,
                    ext = if (ext == "webm") "mp4" else ext,
                    filesize = combinedSize,
                    height = height,
                )
            }
        }
        val reqFormatsSize = obj["requested_formats"]?.jsonArray.orEmpty().mapNotNull { el ->
            val fo = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            fo["filesize"]?.jsonPrimitive?.longOrNull ?: fo["filesize_approx"]?.jsonPrimitive?.longOrNull
        }.takeIf { it.isNotEmpty() }?.sum()

        val estSize = reqFormatsSize?.takeIf { it > 0L }
            ?: obj["filesize"]?.jsonPrimitive?.longOrNull
            ?: obj["filesize_approx"]?.jsonPrimitive?.longOrNull
            ?: byHeight.values.maxByOrNull { it.height ?: 0 }?.filesize

        val sortedFormats = buildList {
            add(
                ProbeFormat(
                    formatId = "bestvideo+bestaudio/best",
                    label = "Best Quality (Auto)",
                    ext = "mp4",
                    filesize = estSize,
                )
            )
            addAll(byHeight.values.sortedByDescending { it.height ?: 0 }.take(6))
        }

        val singleDirectUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { u ->
            val vcodec = obj["vcodec"]?.jsonPrimitive?.contentOrNull ?: "none"
            val acodec = obj["acodec"]?.jsonPrimitive?.contentOrNull ?: "none"
            val hasRequestedSplit = obj["requested_formats"] != null
            u.startsWith("http") &&
                !hasRequestedSplit &&
                !extractor.contains("youtube", ignoreCase = true) &&
                vcodec != "none" &&
                acodec != "none" &&
                ".m3u8" !in u.lowercase() &&
                ".mpd" !in u.lowercase()
        }
        val directHeaders = if (singleDirectUrl != null) {
            obj["http_headers"]?.jsonObject?.entries
                ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
                ?.toMap()
                ?: emptyMap()
        } else {
            emptyMap()
        }

        return ProbeResult(
            kind = "video",
            url = url,
            title = safeTitle,
            filename = "$safeTitle.mp4",
            filesize = estSize,
            duration = duration,
            thumbnail = thumbnail,
            extractor = extractor,
            formats = sortedFormats,
            supportsResume = true,
            directUrl = singleDirectUrl,
            requestHeaders = directHeaders,
        )
    }

    private fun defaultVideoFormats(): List<ProbeFormat> = listOf(
        ProbeFormat("bestvideo+bestaudio/best", "Best Quality (Auto)", "mp4"),
        ProbeFormat("bestvideo[height<=1080]+bestaudio/best[height<=1080]", "1080p HD", "mp4"),
        ProbeFormat("bestvideo[height<=720]+bestaudio/best[height<=720]", "720p HD", "mp4"),
        ProbeFormat("bestvideo[height<=480]+bestaudio/best[height<=480]", "480p SD", "mp4"),
    )
}
