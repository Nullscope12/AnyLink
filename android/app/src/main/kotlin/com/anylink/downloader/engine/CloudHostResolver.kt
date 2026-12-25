package com.anylink.downloader.engine

import android.util.Base64
import com.anylink.downloader.model.PlaylistEntry
import com.anylink.downloader.model.ProbeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/**
 * Dedicated cloud-host & multi-server movie/download resolver for Android.
 *
 * Handles:
 *  - HubCloud (`hubcloud.*`, `gamerxyt.com`) -> extracts all live download servers (FSL, PixelServer, BuzzServer, TBOX, 10Gbps, etc.)
 *  - HubDrive (`hubdrive.*`) -> unwraps `[HubCloud Server]` and direct mirrors
 *  - GreenMotors / GadgetsWeb / HBLinks (`greenmotors.*`, `gadgetsweb.*`, `hblinks.*`) -> Base64/ROT13 redirect decoding
 *  - 4KHDHub (`4khdhub.*`) -> parses all quality cards and resolves their live download servers in parallel
 *  - Pixeldrain (`pixeldrain.dev`, `pixeldrain.net`, `pixeldrain.com`) -> host-preserving API + HTTP 451 takedown check
 *  - VidBox (`vidbox.*`) -> fetches `Flux` & `Crate` iframes with `Sec-Fetch-Dest: iframe` and lists all streaming servers
 *  - GDFlix / FilePress / VCloud / FastDL -> multi-server mirror button extraction
 */
object CloudHostResolver {
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private val hubcloudMirrors = listOf(
        "hubcloud.mov",
        "hubcloud.one",
        "hubcloud.dad",
        "hubcloud.foo",
        "hubcloud.fans",
        "hubcloud.bz",
        "hubcloud.ink",
        "hubcloud.club",
    )

    private val adOrNoiseSubstrings = listOf(
        "winexch.com",
        "t.me/",
        "telegram.me",
        "a-ads.com",
        "snvhost.com",
        "tinyurl.com",
        "google.com/search",
        "one.one.one.one",
        "hdhub4u.ms",
        "hdhub4u.download",
        "/drive/admin",
        "/login",
        "/register",
        "create an account",
        "how to download",
        "tutorial",
        "play4u.pages.dev",
        "popads",
        "exoclick",
        "doubleclick",
        "googletagmanager",
        "cloudflareinsights",
    )

    private val embedPlayerHosts = listOf(
        "embedo.cc",
        "vidcore.io",
        "vidup.to",
        "vidfast.vc",
        "vidfast.pro",
        "vidy.st",
        "vidnest.fun",
        "vidnext.pro",
        "vidrock.to",
        "vsembed.ru",
        "vidsrc.sh",
        "vidsrc-embed.",
        "vidlink.pro",
        "cinesrc.st",
        "stellarconductornexus.com",
    )

    fun isEmbedPlayerHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return embedPlayerHosts.any { host == it || host.endsWith(".$it") || (it.endsWith(".") && it in host) }
    }

    fun canHandle(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val host = parsed.host.lowercase()
        return when {
            "hubcloud." in host || host == "gamerxyt.com" -> true
            "hubdrive." in host -> true
            "greenmotors." in host || "gadgetsweb." in host || "hblinks." in host -> true
            "4khdhub." in host -> true
            HostResolvers.isPixeldrainHost(host) -> true
            "vidbox." in host -> true
            "gdflix." in host || "filepress." in host || "vcloud." in host || "fastdl." in host -> true
            else -> false
        }
    }

    suspend fun resolve(rawUrl: String): ProbeResult? {
        val url = rawUrl.trim()
        val parsed = url.toHttpUrlOrNull() ?: return null
        val host = parsed.host.lowercase()
        val lower = url.lowercase()

        return when {
            HostResolvers.isPixeldrainHost(host) && ("/l/" in lower || "/u/" in lower || "/api/file/" in lower) ->
                resolvePixeldrainChecked(url)
            "4khdhub." in host ->
                resolveFourKHdHub(url)
            "hubcloud." in host || host == "gamerxyt.com" ->
                resolveHubCloud(url)
            "hubdrive." in host ->
                resolveHubDrive(url)
            "greenmotors." in host || "gadgetsweb." in host || "hblinks." in host ->
                resolveRedirectorChain(url)
            "vidbox." in host ->
                resolveVidBox(url)
            "gdflix." in host || "filepress." in host || "vcloud." in host || "fastdl." in host ->
                resolveGenericCloudServers(url, host.substringBefore('.'))
            else -> null
        }
    }

    // -------------------------------------------------------------------------
    // Shared Pure-JVM Helpers (unit-testable without Android runtime)
    // -------------------------------------------------------------------------

    private fun rot13(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            sb.append(
                when (ch) {
                    in 'a'..'m', in 'A'..'M' -> ch + 13
                    in 'n'..'z', in 'N'..'Z' -> ch - 13
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun decodeBase64Flexible(input: String): String? {
        val cleaned = input.trim()
            .replace("\n", "")
            .replace("\r", "")
            .replace('-', '+')
            .replace('_', '/')
        if (cleaned.isEmpty()) return null
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return runCatching {
            val bytes = java.util.Base64.getDecoder().decode(padded)
            String(bytes, Charsets.UTF_8)
        }.getOrElse {
            runCatching {
                String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
        }
    }

    /**
     * Decodes GreenMotors / GadgetsWeb redirect payloads:
     * `s('o', '<base64(base64(rot13(base64(json))))>')` -> `json["o"]` -> Base64 URL.
     */
    internal fun decodeGreenMotorsUrl(html: String): String? {
        val raw = Regex("""s\(\s*['"]o['"]\s*,\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.getOrNull(1)
            ?: return null
        val s1 = decodeBase64Flexible(raw) ?: return null
        val s2 = decodeBase64Flexible(s1) ?: return null
        val s3 = rot13(s2)
        val s4 = decodeBase64Flexible(s3) ?: return null
        val obj = runCatching { jsonParser.parseToJsonElement(s4).jsonObject }.getOrNull()
        val oField = obj?.get("o")?.jsonPrimitive?.contentOrNull?.trim()
        if (!oField.isNullOrBlank()) {
            if (oField.startsWith("http://") || oField.startsWith("https://")) return oField
            decodeBase64Flexible(oField)?.trim()?.takeIf { it.startsWith("http") }?.let { return it }
        }
        // Fallback: if s4 itself is a direct URL
        return s4.trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun stripHtmlTags(raw: String): String {
        return raw.replace(Regex("""<[^>]+>"""), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun isNoiseLink(href: String, label: String): Boolean {
        val hl = href.lowercase()
        val ll = label.lowercase()
        if (!hl.startsWith("http://") && !hl.startsWith("https://")) return true
        return adOrNoiseSubstrings.any { it in hl || it in ll }
    }

    data class ServerLink(
        val label: String,
        val url: String,
        val isDirect: Boolean,
    )

    internal fun parseHubCloudServerLinks(
        html: String,
        pageUrl: String,
        fallbackTitle: String = "HubCloud File",
    ): List<ServerLink> {
        val base = pageUrl.toHttpUrlOrNull()
        val out = mutableListOf<ServerLink>()
        val seen = HashSet<String>()
        val anchorRegex = Regex("""<a\b[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in anchorRegex.findAll(html)) {
            val rawHref = m.groupValues[1].replace("&amp;", "&").trim()
            val absHref = base?.resolve(rawHref)?.toString() ?: rawHref
            val label = stripHtmlTags(m.groupValues[2])
            if (isNoiseLink(absHref, label)) continue

            val ll = label.lowercase()
            val hl = absHref.lowercase()
            val isServerBtn = "download" in ll ||
                "server" in ll ||
                "fsl" in ll ||
                "pixel" in ll ||
                "buzz" in ll ||
                "10gbps" in ll ||
                "instant" in ll ||
                "tbox" in ll ||
                "zipdisk" in ll ||
                "r2.cloudflarestorage.com" in hl ||
                "r2.dev" in hl ||
                "workers.dev" in hl ||
                "pixeldrain." in hl ||
                "hubcdn." in hl ||
                "fsl" in hl ||
                "/drive/zd/" in hl
            if (!isServerBtn) continue
            if (!seen.add(absHref)) continue

            val cleanLabel = label
                .replace(Regex("""^Download\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
                .trim('[', ']')
                .ifBlank { fallbackTitle }

            val isDirect = !("/drive/zd/" in hl || "hubcloud." in hl || "hubdrive." in hl || "gdflix." in hl || "pixeldrain." in hl)
            out.add(ServerLink(label = cleanLabel, url = absHref, isDirect = isDirect))
        }
        // Prefer direct FSL / Cloudflare R2 / Pixel / 10Gbps servers first
        return out.sortedByDescending { srv ->
            val l = srv.label.lowercase()
            val u = srv.url.lowercase()
            when {
                "r2.cloudflarestorage.com" in u || "r2.dev" in u || "fsl" in l -> 100
                "10gbps" in l || "instant" in l -> 90
                "pixel" in l -> 85
                "buzz" in l -> 80
                srv.isDirect -> 70
                "tbox" in l -> 40
                else -> 10
            }
        }
    }

    data class FourKHdHubCard(
        val fileTitle: String,
        val qualityFolder: String,
        val links: List<Pair<String, String>>, // (providerLabel, url)
    )

    internal fun parseFourKHdHubCards(html: String, pageUrl: String): List<FourKHdHubCard> {
        val base = pageUrl.toHttpUrlOrNull()
        val cards = mutableListOf<FourKHdHubCard>()
        val titleRegex = Regex("""<div[^>]+class=["'][^"']*file-title[^"']*["'][^>]*>(.*?)</div>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val matches = titleRegex.findAll(html).toList()
        for (i in matches.indices) {
            val tm = matches[i]
            val rawTitle = stripHtmlTags(tm.groupValues[1])
            if (rawTitle.isBlank()) continue
            val blockStart = tm.range.last + 1
            val blockEnd = if (i + 1 < matches.size) matches[i + 1].range.first else minOf(html.length, blockStart + 6000)
            val block = html.substring(blockStart, blockEnd)

            val linkRegex = Regex("""<a\b[^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            val links = mutableListOf<Pair<String, String>>()
            val seen = HashSet<String>()
            for (lm in linkRegex.findAll(block)) {
                val rawHref = lm.groupValues[1].replace("&amp;", "&").trim()
                val absHref = base?.resolve(rawHref)?.toString() ?: rawHref
                val lbl = stripHtmlTags(lm.groupValues[2])
                val hl = absHref.lowercase()
                val interesting = listOf("greenmotors.", "gadgetsweb.", "hblinks.", "hubcloud.", "hubdrive.", "gdflix.", "pixeldrain.", "gofile.")
                    .any { it in hl }
                if (interesting && seen.add(absHref)) {
                    links.add(lbl.ifBlank { "Server" } to absHref)
                }
            }
            if (links.isEmpty()) continue

            val res = Regex("""\b(2160p|4K|1440p|1080p|720p|480p)\b""", RegexOption.IGNORE_CASE).find(rawTitle)?.value?.uppercase()
            val codec = when {
                "DV" in rawTitle.uppercase() && "HDR" in rawTitle.uppercase() -> "DV HDR"
                "HDR" in rawTitle.uppercase() -> "HDR"
                "H.265" in rawTitle.uppercase() || "HEVC" in rawTitle.uppercase() -> "HEVC"
                "AV1" in rawTitle.uppercase() -> "AV1"
                "H.264" in rawTitle.uppercase() || "AVC" in rawTitle.uppercase() -> "H.264"
                else -> ""
            }
            val folder = listOfNotNull(res, codec.takeIf { it.isNotBlank() })
                .joinToString(" ")
                .ifBlank { rawTitle.take(40) }
                .let { "$it · ${rawTitle.take(36).trimEnd('.')}" }
                .replace('/', ' ')
                .replace('\\', ' ')
                .replace(Regex("""\s+"""), " ")
                .trim()
            cards.add(FourKHdHubCard(fileTitle = rawTitle, qualityFolder = folder, links = links))
        }
        return cards
    }

    data class VidBoxSource(val name: String, val url: String)

    internal fun extractVidBoxSources(html: String, pageUrl: String): List<VidBoxSource> {
        val base = pageUrl.toHttpUrlOrNull()
        val rawAttr = (
            Regex("""data-sources='([^']+)'""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
                ?: Regex("""data-sources="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
            )
            ?.replace("&quot;", "\"")
            ?.replace("&#34;", "\"")
            ?.replace("&amp;", "&")
            ?: return emptyList()
        val arr = runCatching { jsonParser.parseToJsonElement(rawAttr).jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "Server" }
            val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val abs = base?.resolve(rawUrl)?.toString() ?: rawUrl
            if (abs.startsWith("http")) VidBoxSource(name, abs) else null
        }
    }

    internal fun extractVidBoxInnerServers(iframeHtml: String, sourceName: String): List<VidBoxSource> {
        val out = mutableListOf<VidBoxSource>()
        // Crate style: var C={"u":["https://...","https://..."],...}
        val listMatch = Regex("""["']u["']\s*:\s*\[([^\]]+)\]""").find(iframeHtml)
        if (listMatch != null) {
            val urls = Regex(""""(https?:[^"]+)"""").findAll(listMatch.groupValues[1])
                .map { it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&") }
                .toList()
            val labelMatches = Regex("""<b>([^<]{2,24})</b>""").findAll(iframeHtml)
                .map { it.groupValues[1].trim() }
                .toList()
            urls.forEachIndexed { idx, u ->
                val host = u.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: "server${idx + 1}"
                val lbl = labelMatches.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: host
                out.add(VidBoxSource("$lbl ($host)", u))
            }
            if (out.isNotEmpty()) return out
        }
        // Flux style: var C={"u":"https://embedo.cc/..."}
        val singleMatch = Regex("""["']u["']\s*:\s*"(https?:[^"]+)"""").find(iframeHtml)
        if (singleMatch != null) {
            val u = singleMatch.groupValues[1].replace("\\/", "/").replace("\\u0026", "&")
            val host = u.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: sourceName
            out.add(VidBoxSource("$sourceName ($host)", u))
        }
        return out
    }

    // -------------------------------------------------------------------------
    // Live Network Resolvers
    // -------------------------------------------------------------------------

    private fun fetchHtml(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Triple<Int, String, String> {
        val reqB = Request.Builder()
            .url(url)
            .header("User-Agent", HostResolvers.USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) reqB.header("Referer", referer)
        extraHeaders.forEach { (k, v) -> if (v.isNotBlank()) reqB.header(k, v) }
        HostResolvers.httpClient.newCall(reqB.build()).execute().use { resp ->
            return Triple(resp.code, resp.request.url.toString(), resp.body?.string().orEmpty())
        }
    }

    private fun parseHubCloudTitle(html: String, fallback: String): String {
        val t = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.getOrNull(1)
            ?.let { stripHtmlTags(it) }
            ?.replace(Regex("""\s*[-|–]\s*HubCloud.*$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
        return HostResolvers.sanitizeFilename(t?.takeIf { it.isNotBlank() && it.lowercase() !in setOf("hubcloud", "just a moment...") } ?: fallback)
    }

    private fun resolveHubCloud(url: String, folderLabel: String = "", customFilename: String? = null): ProbeResult {
        val parsed = url.toHttpUrlOrNull() ?: throw IllegalStateException("Invalid HubCloud link.")
        val pathAndQuery = parsed.encodedPath + (parsed.encodedQuery?.let { "?$it" } ?: "")
        val isGamerXyt = parsed.host.lowercase() == "gamerxyt.com"

        val candidates = if (isGamerXyt) {
            listOf(url)
        } else {
            (listOf(url) + hubcloudMirrors.map { "https://$it$pathAndQuery" }).distinct()
        }

        var code = 0
        var finalUrl = url
        var body = ""
        for (cand in candidates.take(4)) {
            val res = runCatching { fetchHtml(cand, referer = if (isGamerXyt) "https://hubcloud.mov/" else null) }.getOrNull() ?: continue
            code = res.first
            finalUrl = res.second
            body = res.third
            if (code in setOf(403, 404, 410) && listOf("expired", "deleted", "not found").any { it in body.lowercase() }) {
                throw IllegalStateException("This HubCloud file has expired or was deleted.")
            }
            if (code in 200..299 && body.length > 500) break
        }

        if (code in setOf(403, 404, 410) && listOf("expired", "deleted", "not found").any { it in body.lowercase() }) {
            throw IllegalStateException("This HubCloud file has expired or was deleted.")
        }
        if (body.isBlank() || code >= 400) {
            throw IllegalStateException("HubCloud returned HTTP $code — the file may be expired or unavailable.")
        }
        if ("just a moment" in body.lowercase() && "cf-challenge" in body.lowercase()) {
            throw IllegalStateException("HubCloud is gated by a browser security check — please open it in your browser.")
        }

        val fileTitle = customFilename?.takeIf { it.isNotBlank() }?.let { HostResolvers.sanitizeFilename(it) }
            ?: parseHubCloudTitle(body, "hubcloud_file")

        // Step 1: If on hubcloud.*/drive/..., follow `var url = '...'` or "Generate Direct Download Link"
        var serverHtml = body
        var serverPageUrl = finalUrl
        if (!isGamerXyt) {
            val rawGenUrl = Regex("""var\s+url\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.getOrNull(1)
                ?: Regex("""window\.location(?:\.href)?\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
                    .find(body)?.groupValues?.getOrNull(1)
                ?: Regex("""<a[^>]+href=["'](https?://gamerxyt\.com/[^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(body)?.groupValues?.getOrNull(1)
                ?: Regex("""<a[^>]+href=["']([^"']+)["'][^>]*>[^<]*Generate Direct""", RegexOption.IGNORE_CASE)
                    .find(body)?.groupValues?.getOrNull(1)
            val genUrl = rawGenUrl?.replace("&amp;", "&")?.let { raw ->
                finalUrl.toHttpUrlOrNull()?.resolve(raw)?.toString() ?: raw.takeIf { it.startsWith("http") }
            }
            if (!genUrl.isNullOrBlank()) {
                val genRes = runCatching { fetchHtml(genUrl, referer = finalUrl) }.getOrNull()
                if (genRes != null && genRes.first in 200..299 && genRes.third.length > 200) {
                    serverPageUrl = genRes.second
                    serverHtml = genRes.third
                }
            }
        }

        val servers = parseHubCloudServerLinks(serverHtml, serverPageUrl, fileTitle)
        if (servers.isEmpty()) {
            throw IllegalStateException("No downloadable server links found on this HubCloud page.")
        }

        val fileSize = Regex("""id=["']size["'][^>]*>([^<]+)<""", RegexOption.IGNORE_CASE)
            .find(body + "\n" + serverHtml)?.groupValues?.getOrNull(1)
            ?.let { parseHumanSizeBytes(it) }

        val entries = servers.mapIndexed { idx, srv ->
            PlaylistEntry(
                id = "hc_${idx}_${srv.label.hashCode()}",
                title = if (fileTitle.contains('.')) "${srv.label} - $fileTitle" else "${srv.label} - $fileTitle.mkv",
                url = srv.url,
                filesize = fileSize,
                requestHeaders = mapOf("Referer" to serverPageUrl, "User-Agent" to HostResolvers.USER_AGENT),
                isDirect = srv.isDirect,
                folderPath = folderLabel.ifBlank { "Available Servers" },
            )
        }
        val first = entries.first()
        return ProbeResult(
            kind = "direct",
            url = first.url,
            sourceUrl = url,
            title = if (entries.size > 1) "${fileTitle.substringBeforeLast('.')} (${entries.size} servers)" else fileTitle.substringBeforeLast('.'),
            filename = fileTitle,
            filesize = fileSize,
            extractor = "hubcloud",
            isPlaylist = entries.size > 1,
            playlistEntries = entries,
            supportsResume = first.isDirect,
            directUrl = if (first.isDirect) first.url else null,
            requestHeaders = first.requestHeaders,
        )
    }

    private fun parseHumanSizeBytes(text: String): Long? {
        val m = Regex("""([\d.]+)\s*(TB|GB|MB|KB)""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val num = m.groupValues[1].toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2].uppercase()) {
            "TB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "MB" -> 1024.0 * 1024.0
            "KB" -> 1024.0
            else -> 1.0
        }
        return (num * mult).toLong().takeIf { it > 0L }
    }

    private fun resolveHubDrive(url: String, folderLabel: String = "", customFilename: String? = null): ProbeResult {
        val (code, finalUrl, html) = fetchHtml(url)
        if (code >= 400 || html.isBlank()) {
            throw IllegalStateException("HubDrive returned HTTP $code — link may be expired or unavailable.")
        }
        val hcLink = Regex("""href=["'](https?://[^"']*hubcloud\.[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
        if (!hcLink.isNullOrBlank()) {
            return resolveHubCloud(hcLink, folderLabel = folderLabel, customFilename = customFilename).copy(sourceUrl = url)
        }
        val pdLink = Regex("""href=["'](https?://[^"']*pixeldrain\.[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
        if (!pdLink.isNullOrBlank()) {
            return resolvePixeldrainChecked(pdLink).copy(sourceUrl = url)
        }
        val gdLink = Regex("""href=["'](https?://[^"']*gdflix\.[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
        if (!gdLink.isNullOrBlank()) {
            return resolveGenericCloudServers(gdLink, "gdflix").copy(sourceUrl = url)
        }
        return resolveGenericCloudServers(url, "hubdrive", preloadedHtml = html, preloadedUrl = finalUrl)
    }

    private fun resolveRedirectorChain(url: String, referer: String? = null, folderLabel: String = "", customFilename: String? = null): ProbeResult {
        val (code, finalUrl, html) = fetchHtml(url, referer = referer)
        if (code >= 400 || html.isBlank()) {
            throw IllegalStateException("Redirect link returned HTTP $code.")
        }
        val rawDecoded = decodeGreenMotorsUrl(html)
            ?: Regex("""<a[^>]+href=["'](https?://[^"']*(?:hubcloud|hubdrive|gdflix|pixeldrain)[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
            ?: Regex("""<meta[^>]+http-equiv=["']refresh["'][^>]+content=["'][^"']*url=([^"';\s]+)""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
            ?: throw IllegalStateException("Could not unwrap redirect link.")
        val decoded = finalUrl.toHttpUrlOrNull()?.resolve(rawDecoded)?.toString() ?: rawDecoded
        val dl = decoded.lowercase()
        return when {
            "hubcloud." in dl -> resolveHubCloud(decoded, folderLabel = folderLabel, customFilename = customFilename).copy(sourceUrl = url)
            "hubdrive." in dl -> resolveHubDrive(decoded, folderLabel = folderLabel, customFilename = customFilename).copy(sourceUrl = url)
            "pixeldrain." in dl -> resolvePixeldrainChecked(decoded).copy(sourceUrl = url)
            "gdflix." in dl -> resolveGenericCloudServers(decoded, "gdflix").copy(sourceUrl = url)
            else -> HostResolvers.probeDirectUrlSync(decoded, mapOf("Referer" to finalUrl))
                ?.copy(sourceUrl = url)
                ?: throw IllegalStateException("Resolved target ($decoded) is not directly downloadable.")
        }
    }

    private suspend fun resolveFourKHdHub(url: String): ProbeResult = coroutineScope {
        val (code, finalUrl, html) = fetchHtml(url)
        if (code >= 400 || html.isBlank()) {
            throw IllegalStateException("4KHDHub returned HTTP $code.")
        }
        val pageTitle = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.getOrNull(1)
            ?.let { stripHtmlTags(it) }
            ?.replace(Regex("""\s*[-|–]\s*4K-?HDHub.*$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "4KHDHub"

        val cards = parseFourKHdHubCards(html, finalUrl)
        if (cards.isEmpty()) {
            throw IllegalStateException("No download qualities or servers found on this 4KHDHub page.")
        }

        // Resolve up to 6 quality cards in parallel (preferring HubCloud link per card so we get FSL/Pixel/TBOX servers)
        val allEntries = cards.take(6).map { card ->
            async(Dispatchers.IO) {
                val orderedLinks = card.links.sortedByDescending { (lbl, u) ->
                    val ll = lbl.lowercase()
                    val ul = u.lowercase()
                    when {
                        "hubcloud" in ll || "hubcloud." in ul -> 100
                        "greenmotors." in ul -> 90
                        "hubdrive" in ll || "hubdrive." in ul -> 80
                        else -> 50
                    }
                }
                for ((_, linkUrl) in orderedLinks.take(2)) {
                    val resolved = runCatching {
                        val ll = linkUrl.lowercase()
                        when {
                            "greenmotors." in ll || "gadgetsweb." in ll || "hblinks." in ll ->
                                resolveRedirectorChain(linkUrl, referer = finalUrl, folderLabel = card.qualityFolder, customFilename = card.fileTitle)
                            "hubcloud." in ll ->
                                resolveHubCloud(linkUrl, folderLabel = card.qualityFolder, customFilename = card.fileTitle)
                            "hubdrive." in ll ->
                                resolveHubDrive(linkUrl, folderLabel = card.qualityFolder, customFilename = card.fileTitle)
                            "pixeldrain." in ll ->
                                resolvePixeldrainChecked(linkUrl)
                            else -> null
                        }
                    }.getOrNull()
                    if (resolved != null && resolved.playlistEntries.isNotEmpty()) {
                        return@async resolved.playlistEntries.map { it.copy(folderPath = card.qualityFolder) }
                    } else if (resolved != null) {
                        return@async listOf(
                            PlaylistEntry(
                                id = "${card.qualityFolder}_${resolved.url.hashCode()}",
                                title = card.fileTitle,
                                url = resolved.url,
                                filesize = resolved.filesize,
                                requestHeaders = resolved.requestHeaders,
                                isDirect = !resolved.directUrl.isNullOrBlank(),
                                folderPath = card.qualityFolder,
                            )
                        )
                    }
                }
                emptyList()
            }
        }.awaitAll().flatten()

        if (allEntries.isEmpty()) {
            throw IllegalStateException("All cloud links on this 4KHDHub page are expired or blocked.")
        }

        val folderCount = allEntries.map { it.folderPath }.distinct().size
        val first = allEntries.first()
        ProbeResult(
            kind = "direct",
            url = first.url,
            sourceUrl = url,
            title = "$pageTitle ($folderCount qualities · ${allEntries.size} servers)",
            filename = first.title,
            filesize = first.filesize,
            extractor = "4khdhub",
            isPlaylist = allEntries.size > 1,
            playlistEntries = allEntries,
            supportsResume = first.isDirect,
            directUrl = if (first.isDirect) first.url else null,
            requestHeaders = first.requestHeaders,
        )
    }

    private fun resolvePixeldrainChecked(url: String): ProbeResult {
        val parsed = url.toHttpUrlOrNull() ?: throw IllegalStateException("Invalid Pixeldrain link.")
        val path = parsed.encodedPath
        val hostsToTry = listOf(parsed.host, "pixeldrain.dev", "pixeldrain.net", "pixeldrain.com").distinct()

        // Album / list: /l/<listId>
        Regex("""/l/([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)?.let { listId ->
            for (pdHost in hostsToTry) {
                val apiUrl = "https://$pdHost/api/list/$listId"
                val root = runCatching {
                    HostResolvers.fastHttpClient.newCall(
                        Request.Builder().url(apiUrl).header("User-Agent", HostResolvers.USER_AGENT).build()
                    ).execute().use { r ->
                        if (!r.isSuccessful) null
                        else jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                    }
                }.getOrNull() ?: continue
                val title = HostResolvers.sanitizeFilename(root["title"]?.jsonPrimitive?.contentOrNull ?: "Pixeldrain_$listId")
                val files = root["files"]?.jsonArray.orEmpty().mapNotNull { el ->
                    val fo = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                    val id = fo["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val fn = HostResolvers.sanitizeFilename(fo["name"]?.jsonPrimitive?.contentOrNull ?: "file_$id")
                    val sz = fo["size"]?.jsonPrimitive?.longOrNull
                    PlaylistEntry(
                        id = id,
                        title = fn,
                        url = "https://$pdHost/api/file/$id?download",
                        filesize = sz?.takeIf { it > 0L },
                        thumbnail = "https://$pdHost/api/file/$id/thumbnail",
                        requestHeaders = mapOf("User-Agent" to HostResolvers.USER_AGENT, "Referer" to "https://$pdHost/l/$listId"),
                        isDirect = true,
                        folderPath = title,
                    )
                }
                if (files.isNotEmpty()) {
                    val first = files.first()
                    return ProbeResult(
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
                        requestHeaders = first.requestHeaders,
                    )
                }
            }
            throw IllegalStateException("Could not load Pixeldrain list (it may be deleted or blocked).")
        }

        // Single file: /u/<id> or /api/file/<id>
        val fileId = Regex("""/(?:u|api/file)/([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)
            ?: throw IllegalStateException("Invalid Pixeldrain file link.")

        var lastBlockReason: String? = null
        for (pdHost in hostsToTry) {
            val dlUrl = "https://$pdHost/api/file/$fileId?download"
            val hdrs = mapOf("User-Agent" to HostResolvers.USER_AGENT, "Referer" to "https://$pdHost/u/$fileId")
            // Check download availability first so HTTP 451 takedowns / 403 / 404 fail loudly and clearly
            val checkCodeAndMsg = runCatching {
                val req = Request.Builder()
                    .url(dlUrl)
                    .header("User-Agent", HostResolvers.USER_AGENT)
                    .header("Referer", "https://$pdHost/u/$fileId")
                    .header("Range", "bytes=0-0")
                    .build()
                HostResolvers.fastHttpClient.newCall(req).execute().use { resp ->
                    val c = resp.code
                    val msg = if (c >= 400) {
                        val txt = resp.body?.string().orEmpty()
                        runCatching {
                            jsonParser.parseToJsonElement(txt).jsonObject["message"]?.jsonPrimitive?.contentOrNull
                        }.getOrNull() ?: txt.take(140)
                    } else ""
                    Triple(c, msg, resp.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull())
                }
            }.getOrNull() ?: continue

            val (statusCode, errMsg, rangeTotal) = checkCodeAndMsg
            if (statusCode == 451 || statusCode == 403 || statusCode == 404 || statusCode == 410) {
                lastBlockReason = errMsg.ifBlank { "HTTP $statusCode" }
                continue
            }
            if (statusCode in 200..299 || statusCode == 206) {
                val infoObj = runCatching {
                    HostResolvers.fastHttpClient.newCall(
                        Request.Builder().url("https://$pdHost/api/file/$fileId/info").header("User-Agent", HostResolvers.USER_AGENT).build()
                    ).execute().use { r ->
                        if (r.isSuccessful) jsonParser.parseToJsonElement(r.body?.string().orEmpty()).jsonObject else null
                    }
                }.getOrNull()
                val fn = HostResolvers.sanitizeFilename(infoObj?.get("name")?.jsonPrimitive?.contentOrNull ?: "pixeldrain_$fileId")
                val sz = infoObj?.get("size")?.jsonPrimitive?.longOrNull ?: rangeTotal
                return ProbeResult(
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
                    requestHeaders = hdrs,
                )
            }
        }
        throw IllegalStateException(
            if (!lastBlockReason.isNullOrBlank()) "Pixeldrain unavailable: $lastBlockReason"
            else "Could not connect to Pixeldrain mirrors right now."
        )
    }

    private suspend fun resolveVidBox(url: String): ProbeResult = coroutineScope {
        val (code, finalUrl, html) = fetchHtml(url)
        if (code >= 400 || html.isBlank()) {
            throw IllegalStateException("VidBox returned HTTP $code.")
        }
        val title = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.getOrNull(1)
            ?.let { stripHtmlTags(it) }
            ?.replace(Regex("""^Watch\s+""", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("""\s+Online Free.*$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "VidBox Stream"

        val sources = extractVidBoxSources(html, finalUrl)
        if (sources.isEmpty()) {
            throw IllegalStateException("No streaming servers found on this VidBox page.")
        }

        // Fetch Flux & Crate iframe pages in parallel using `Sec-Fetch-Dest: iframe`
        val serverLists = sources.map { src ->
            async(Dispatchers.IO) {
                val iframeRes = runCatching {
                    fetchHtml(
                        src.url,
                        referer = finalUrl,
                        extraHeaders = mapOf(
                            "Sec-Fetch-Dest" to "iframe",
                            "Sec-Fetch-Mode" to "navigate",
                            "Sec-Fetch-Site" to "same-origin",
                        ),
                    )
                }.getOrNull() ?: return@async emptyList()
                if (iframeRes.first !in 200..299) return@async emptyList()
                extractVidBoxInnerServers(iframeRes.third, src.name).map { inner ->
                    inner to iframeRes.second
                }
            }
        }.awaitAll().flatten()

        val deduped = serverLists.distinctBy { it.first.url }
        if (deduped.isEmpty()) {
            throw IllegalStateException("VidBox servers did not return playable player URLs.")
        }

        val entries = deduped.mapIndexed { idx, (srv, iframeOrigin) ->
            PlaylistEntry(
                id = "vb_${idx}_${srv.url.hashCode()}",
                title = "${srv.name} · $title",
                url = srv.url,
                requestHeaders = mapOf(
                    "Referer" to iframeOrigin,
                    "User-Agent" to HostResolvers.USER_AGENT,
                ),
                isDirect = false,
                folderPath = "Streaming Servers",
            )
        }
        val first = entries.first()
        ProbeResult(
            kind = "video",
            url = first.url,
            sourceUrl = url,
            title = "$title (${entries.size} servers)",
            filename = "${HostResolvers.sanitizeFilename(title)}.mp4",
            extractor = "vidbox",
            isPlaylist = true,
            playlistEntries = entries,
            supportsResume = false,
            requestHeaders = first.requestHeaders,
        )
    }

    private fun resolveGenericCloudServers(
        url: String,
        extractorName: String,
        preloadedHtml: String? = null,
        preloadedUrl: String? = null,
    ): ProbeResult {
        val (code, finalUrl, html) = if (preloadedHtml != null && preloadedUrl != null) {
            Triple(200, preloadedUrl, preloadedHtml)
        } else {
            fetchHtml(url)
        }
        if (code >= 400 || html.isBlank()) {
            throw IllegalStateException("$extractorName returned HTTP $code.")
        }
        val fileTitle = parseHubCloudTitle(html, "${extractorName}_file")
        val servers = parseHubCloudServerLinks(html, finalUrl, fileTitle)
        if (servers.isEmpty()) {
            throw IllegalStateException("No downloadable server links found on this $extractorName page.")
        }
        val entries = servers.mapIndexed { idx, srv ->
            PlaylistEntry(
                id = "${extractorName}_$idx",
                title = "${srv.label} - $fileTitle",
                url = srv.url,
                requestHeaders = mapOf("Referer" to finalUrl, "User-Agent" to HostResolvers.USER_AGENT),
                isDirect = srv.isDirect,
                folderPath = "Available Servers",
            )
        }
        val first = entries.first()
        return ProbeResult(
            kind = "direct",
            url = first.url,
            sourceUrl = url,
            title = if (entries.size > 1) "$fileTitle (${entries.size} servers)" else fileTitle,
            filename = fileTitle,
            extractor = extractorName,
            isPlaylist = entries.size > 1,
            playlistEntries = entries,
            supportsResume = first.isDirect,
            directUrl = if (first.isDirect) first.url else null,
            requestHeaders = first.requestHeaders,
        )
    }
}
