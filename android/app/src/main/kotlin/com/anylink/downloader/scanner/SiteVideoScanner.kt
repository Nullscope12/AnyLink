package com.anylink.downloader.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.anylink.downloader.engine.HostResolvers
import com.anylink.downloader.model.ScannedMedia
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

object SiteVideoScanner {

    private val adSkipPatterns = listOf(
        "googletagmanager", "doubleclick", "googlesyndication",
        "google-analytics", "recaptcha", "hcaptcha", "adservice",
        "facebook.com/tr", "facebook.com/plugins", "scorecardresearch",
        "outbrain", "taboola", "popads", "exoclick", "juicyads",
        "cloudflareinsights.com", "/vast", "preroll", "/ads/", "adsystem",
        "ima3.js", "analytics", "createlouisville.org", "syrupssterope.cyou",
        "onclickalgo", "adsterra", "propellerads", "popcash", "hilltopads",
        "monetag", "a-ads.com",
    )

    private val staticSkipExts = listOf(
        ".js", ".mjs", ".css", ".png", ".jpg", ".jpeg", ".webp", ".gif",
        ".svg", ".woff", ".woff2", ".ttf", ".ico", ".json", ".map", ".vtt", ".srt",
    )

    private val streamExts = listOf(".m3u8", ".mpd")
    private val videoExts = listOf(".mp4", ".mkv", ".webm", ".mov", ".m4v", ".avi", ".flv")
    private val downloadExts = listOf(
        ".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".xz",
        ".apk", ".pdf", ".iso", ".exe", ".dmg", ".epub",
        ".mp3", ".m4a", ".flac", ".ogg", ".opus", ".wav",
    )

    private fun isAdUrl(lowerUrl: String): Boolean = adSkipPatterns.any { it in lowerUrl }

    internal fun isSkippableAssetOrSegment(lowerUrl: String): Boolean {
        if (isAdUrl(lowerUrl)) return true
        val path = lowerUrl.substringBefore('?').substringBefore('#')
        if (staticSkipExts.any { path.endsWith(it) }) return true
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".cmfv") || path.endsWith(".cmfa")) {
            return true
        }
        return false
    }

    internal fun looksLikeMediaStreamUrl(
        lowerUrl: String,
        acceptHeader: String = "",
        fetchDest: String = "",
    ): Pair<Boolean, Boolean> {
        if (isSkippableAssetOrSegment(lowerUrl)) return false to false
        val path = lowerUrl.substringBefore('?').substringBefore('#')
        val isManifest = streamExts.any { it in lowerUrl } ||
            "type=m3u8" in lowerUrl ||
            "mime=m3u8" in lowerUrl ||
            "format=m3u8" in lowerUrl ||
            "mpegurl" in acceptHeader ||
            "dash+xml" in acceptHeader ||
            Regex("""/(?:hls|manifest|master|playlist)(?:[/?]|$)""").containsMatchIn(lowerUrl)
        val isVid = videoExts.any { path.endsWith(it) || "$it?" in lowerUrl } ||
            "googlevideo.com/videoplayback" in lowerUrl ||
            "mime=video" in lowerUrl ||
            acceptHeader.contains("video/") ||
            fetchDest == "video" ||
            fetchDest == "audio"
        val isCdnFile = downloadExts.any { path.endsWith(it) }
        return (isManifest || isVid || isCdnFile) to isManifest
    }

    internal fun scoreScannedMedia(media: ScannedMedia): Int {
        val lower = media.url.lowercase()
        var score = when {
            media.isHls && ("master" in lower || "index.m3u8" in lower || "playlist.m3u8" in lower) -> 120
            media.isHls -> 100
            media.isDirectDownload && videoExts.any { it in lower } -> 75
            media.isDirectDownload -> 50
            else -> 20
        }
        if (".mpd" in lower) score += 10
        if (listOf("preview", "trailer", "sample", "thumb", "sprite", "teaser", "banner", "watermark").any { it in lower }) {
            score -= 45
        }
        if (media.sizeBytes > 5L * 1024L * 1024L) score += 15
        return score
    }

    private fun headersForWebView(
        targetUrl: String,
        refererUrl: String,
        originHeader: String? = null,
    ): Map<String, String> = HostResolvers.withOriginIfNeeded(
        buildMap {
            if (refererUrl.startsWith("http")) put("Referer", refererUrl)
            if (!originHeader.isNullOrBlank()) put("Origin", originHeader)
            put("User-Agent", HostResolvers.USER_AGENT)
            runCatching { CookieManager.getInstance().getCookie(targetUrl) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { put("Cookie", it) }
        }
    )

    private fun dispatchCenterTap(webView: WebView) {
        runCatching {
            val cx = (webView.width.takeIf { it > 0 } ?: 1280) / 2f
            val cy = (webView.height.takeIf { it > 0 } ?: 720) / 2f
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0)
            val up = MotionEvent.obtain(now, now + 45L, MotionEvent.ACTION_UP, cx, cy, 0)
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun scanPage(
        context: Context,
        targetUrl: String,
        timeoutMs: Long = 18_000L,
        initialReferer: String? = null,
    ): List<ScannedMedia> = withContext(Dispatchers.Main) {
        val cleanUrl = targetUrl.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            return@withContext emptyList()
        }

        val found = ConcurrentHashMap<String, ScannedMedia>()
        val lastPageUrlRef = java.util.concurrent.atomic.AtomicReference(cleanUrl)
        val webView = WebView(context)
        try {
            // Measure & lay out offscreen WebView so Chromium doesn't throttle iframes/IntersectionObserver
            // and synthetic center taps land on cross-origin player #bigPlay overlays.
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, 1280, 720)

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = false
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                userAgentString = HostResolvers.USER_AGENT
            }

            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var finished = false
                    var settleScheduled = false

                    fun completeScan(pageTitle: String) {
                        if (finished) return
                        finished = true
                        val js = """
                            (function(){
                                var out = [];
                                function pushUrl(u){
                                    if (u && typeof u === 'string' && u.indexOf('http') === 0) out.push(u);
                                }
                                document.querySelectorAll('video, video source, audio, audio source').forEach(function(el){
                                    pushUrl(el.currentSrc || el.src || el.getAttribute('data-src'));
                                });
                                document.querySelectorAll('a[download], a[href*="download"], a[href*="/dl/"], a[href*="workers.dev"], a[href*="r2.dev"], button[data-url], button[data-href]').forEach(function(el){
                                    pushUrl(el.href || el.getAttribute('data-url') || el.getAttribute('data-href'));
                                });
                                document.querySelectorAll('iframe[src]').forEach(function(f){
                                    var s = f.src || '';
                                    if (s.indexOf('http') === 0) out.push('IFRAME:' + s);
                                });
                                return JSON.stringify(out);
                            })();
                        """.trimIndent()
                        webView.evaluateJavascript(js) { rawJson ->
                            runCatching {
                                val cleaned = rawJson?.removeSurrounding("\"")
                                    ?.replace("\\\"", "\"")
                                    ?.replace("\\\\", "\\")
                                    ?: "[]"
                                val arr = JSONArray(cleaned)
                                val currentPage = webView.url ?: lastPageUrlRef.get()
                                for (i in 0 until arr.length()) {
                                    val entry = arr.optString(i)
                                    val src = entry.removePrefix("IFRAME:")
                                    val lower = src.lowercase()
                                    if (src.startsWith("http") && !isSkippableAssetOrSegment(lower)) {
                                        val isHls = streamExts.any { it in lower } || "type=m3u8" in lower || "mime=m3u8" in lower
                                        val isVid = videoExts.any { it in lower }
                                        val isDl = !entry.startsWith("IFRAME:") &&
                                            (downloadExts.any { it in lower } || "/dl/" in lower)
                                        if (isHls || isVid || isDl) {
                                            val mime = when {
                                                ".mpd" in lower -> "application/dash+xml"
                                                isHls -> "application/x-mpegURL"
                                                else -> "video/mp4"
                                            }
                                            found.putIfAbsent(
                                                src,
                                                ScannedMedia(
                                                    url = src,
                                                    title = pageTitle.ifBlank { "Detected Media" },
                                                    isHls = isHls,
                                                    mime = mime,
                                                    referer = currentPage,
                                                    isDirectDownload = !isHls,
                                                    requestHeaders = headersForWebView(src, currentPage),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }

                    fun scheduleFinishSoon(view: WebView?, delayMs: Long) {
                        if (settleScheduled || finished) return
                        settleScheduled = true
                        view?.postDelayed({
                            if (!finished) completeScan(view.title?.trim().orEmpty())
                        }, delayMs)
                    }

                    // Capture browser-triggered file downloads (filesdl / pdiskvideo / openfile / cloud links)
                    webView.setDownloadListener { dlUrl, _, _, mime, contentLen ->
                        val lower = dlUrl.lowercase()
                        if (dlUrl.startsWith("http") && !isSkippableAssetOrSegment(lower)) {
                            val currentPage = webView.url ?: lastPageUrlRef.get()
                            val isHls = streamExts.any { it in lower } || "mpegurl" in mime.lowercase() || "dash+xml" in mime.lowercase()
                            val titleGuess = HostResolvers.extractFilenameFromHeaders(dlUrl, null, mime)
                            found.putIfAbsent(
                                dlUrl,
                                ScannedMedia(
                                    url = dlUrl,
                                    title = titleGuess.substringBeforeLast('.'),
                                    isHls = isHls,
                                    mime = mime.ifBlank { "application/octet-stream" },
                                    sizeBytes = contentLen.coerceAtLeast(0L),
                                    referer = currentPage,
                                    isDirectDownload = !isHls,
                                    requestHeaders = headersForWebView(dlUrl, currentPage),
                                ),
                            )
                            scheduleFinishSoon(webView, 700L)
                        }
                    }

                    webView.webChromeClient = WebChromeClient()
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            if (!url.isNullOrBlank() && url.startsWith("http")) lastPageUrlRef.set(url)
                            super.onPageStarted(view, url, favicon)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val nextUrl = request?.url?.toString().orEmpty()
                            val lower = nextUrl.lowercase()
                            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return true
                            if (isAdUrl(lower)) return true
                            return false
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            val lower = reqUrl.lowercase()
                            if (reqUrl.startsWith("http")) {
                                if (isAdUrl(lower)) {
                                    return WebResourceResponse("text/plain", "UTF-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                                }
                                val reqHdrs = request?.requestHeaders.orEmpty()
                                val accept = reqHdrs.entries.firstOrNull { it.key.equals("Accept", true) }?.value?.lowercase().orEmpty()
                                val fetchDest = reqHdrs.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value?.lowercase().orEmpty()
                                val reqReferer = reqHdrs.entries.firstOrNull { it.key.equals("Referer", true) }?.value?.takeIf { it.startsWith("http") }
                                val reqOrigin = reqHdrs.entries.firstOrNull { it.key.equals("Origin", true) }?.value?.takeIf { it.startsWith("http") }
                                val (matched, isManifest) = looksLikeMediaStreamUrl(lower, accept, fetchDest)
                                if (matched) {
                                    val effectiveRef = reqReferer ?: lastPageUrlRef.get()
                                    val titleGuess = reqUrl.substringBefore('?').substringAfterLast('/', "Stream")
                                        .ifBlank { "Detected Stream" }
                                    val mime = when {
                                        ".mpd" in lower || "dash+xml" in accept -> "application/dash+xml"
                                        isManifest -> "application/x-mpegURL"
                                        else -> "video/mp4"
                                    }
                                    found.putIfAbsent(
                                        reqUrl,
                                        ScannedMedia(
                                            url = reqUrl,
                                            title = titleGuess,
                                            isHls = isManifest,
                                            mime = mime,
                                            referer = effectiveRef,
                                            isDirectDownload = !isManifest,
                                            requestHeaders = headersForWebView(reqUrl, effectiveRef, reqOrigin),
                                        ),
                                    )
                                    scheduleFinishSoon(view, if (isManifest) 1500L else 2800L)
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (!url.isNullOrBlank() && url.startsWith("http")) lastPageUrlRef.set(url)
                            val titleNow = view?.title?.trim().orEmpty()
                            if (view == null) return
                            // Trigger playback both via DOM (same-origin) and synthetic center tap (cross-origin iframes)
                            fun triggerPlay() {
                                if (finished || found.isNotEmpty()) return
                                view.evaluateJavascript(
                                    """
                                    (function(){
                                        function poke(doc){
                                            if (!doc) return;
                                            var v = doc.querySelector('video');
                                            if (v && v.play) { try { v.muted = true; v.play(); } catch(e){} }
                                            var btn = doc.querySelector('#bigPlay, .vjs-big-play-button, .jw-icon-playback, .plyr__control--overlaid, button[aria-label*="play" i], [class*="play-btn"], [class*="playBtn"], [class*="play-button"], a[href*="/download"], button[id*="download"]');
                                            if (btn && btn.click) { try { btn.click(); } catch(e){} }
                                        }
                                        poke(document);
                                        var frames = document.querySelectorAll('iframe');
                                        for (var i = 0; i < frames.length; i++) {
                                            try { poke(frames[i].contentDocument); } catch(e){}
                                        }
                                    })();
                                    """.trimIndent(),
                                    null,
                                )
                                dispatchCenterTap(view)
                            }
                            view.postDelayed({ triggerPlay() }, 1200L)
                            view.postDelayed({ triggerPlay() }, 3600L)
                            view.postDelayed({
                                if (finished) return@postDelayed
                                // If Cloudflare "Just a moment" is passing or an iframe player is still loading, extend wait once
                                val t = view.title?.trim().orEmpty().lowercase()
                                if ("just a moment" in t || "attention required" in t) {
                                    view.postDelayed({ completeScan(view.title?.trim().orEmpty()) }, 5000L)
                                } else if (found.isEmpty()) {
                                    view.evaluateJavascript("(function(){return document.querySelectorAll('iframe,video').length;})()") { countRaw ->
                                        val hasEmbed = (countRaw?.trim()?.toIntOrNull() ?: 0) > 0
                                        if (hasEmbed && !finished) {
                                            triggerPlay()
                                            view.postDelayed({ completeScan(view.title?.trim().orEmpty()) }, 4500L)
                                        } else {
                                            completeScan(titleNow)
                                        }
                                    }
                                } else {
                                    completeScan(titleNow)
                                }
                            }, 4800L)
                        }
                    }
                    if (!initialReferer.isNullOrBlank() && initialReferer.startsWith("http")) {
                        webView.loadUrl(cleanUrl, mapOf("Referer" to initialReferer))
                    } else {
                        webView.loadUrl(cleanUrl)
                    }
                    cont.invokeOnCancellation {
                        runCatching { webView.stopLoading() }
                    }
                }
            }
        } finally {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
        found.values.sortedByDescending { scoreScannedMedia(it) }
    }
}
