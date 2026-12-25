package com.anylink.downloader.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.anylink.downloader.engine.HostResolvers
import com.anylink.downloader.model.ProbeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Offscreen Chromium WebView resolver for Instagram Reels, Posts, TV, Share links, and Carousels.
 * Uses Android's real Chromium TLS stack + JS runtime (no login needed for public posts)
 * to extract `xig_polaris_media.if_not_gated_logged_out` from page JSON or Polaris GraphQL.
 */
object InstagramWebResolver {
    private const val IG_APP_ID = "936619743392459"
    private const val IG_DOC_ID = "27130156389949648"

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolvePublicMedia(
        context: Context,
        rawUrl: String,
        timeoutMs: Long = 16_000L,
    ): ProbeResult? = withContext(Dispatchers.Main) {
        val cleanUrl = rawUrl.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return@withContext null

        val foundProbe = AtomicReference<ProbeResult?>(null)
        val capturedMp4s = CopyOnWriteArrayList<String>()
        val lastUrlRef = AtomicReference(cleanUrl)
        val webView = WebView(context)
        try {
            webView.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(720, android.view.View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, 1280, 720)

            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = false
                userAgentString = HostResolvers.USER_AGENT
            }

            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var done = false
                    var queriedGql = false

                    fun finish(result: ProbeResult? = null) {
                        if (done) return
                        done = true
                        if (result != null) foundProbe.set(result)
                        if (cont.isActive) cont.resume(Unit)
                    }

                    val bridge = object {
                        @JavascriptInterface
                        fun onPolarisJson(jsonStr: String, pageUrl: String) {
                            if (done || jsonStr.isBlank()) return
                            val parsed = HostResolvers.parseInstagramPolarisJson(
                                jsonStr,
                                pageUrl.ifBlank { cleanUrl },
                            )
                            if (parsed != null) {
                                webView.post { finish(parsed) }
                            }
                        }

                        @JavascriptInterface
                        fun onDirectVideo(videoUrl: String) {
                            if (videoUrl.startsWith("http") && videoUrl !in capturedMp4s) {
                                capturedMp4s.add(videoUrl)
                            }
                        }
                    }
                    webView.addJavascriptInterface(bridge, "__AnyLinkIg")

                    val hookAndScanJs = """
                        (function(){
                          if (!window.__anylinkIgHooked) {
                            window.__anylinkIgHooked = true;
                            var origFetch = window.fetch;
                            if (origFetch) {
                              window.fetch = function(input, init){
                                var u = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                                return origFetch.apply(this, arguments).then(function(resp){
                                  try {
                                    if (u.indexOf('/graphql') !== -1 || u.indexOf('/api/v1/media') !== -1) {
                                      resp.clone().text().then(function(t){
                                        if (t && t.indexOf('xig_polaris_media') !== -1) {
                                          window.__AnyLinkIg.onPolarisJson(t, location.href);
                                        }
                                      });
                                    }
                                  } catch(_e){}
                                  return resp;
                                });
                              };
                            }
                          }
                          try {
                            var scripts = document.querySelectorAll('script[type="application/json"]');
                            for (var i = 0; i < scripts.length; i++) {
                              var txt = scripts[i].textContent || '';
                              if (txt.indexOf('xig_polaris_media') !== -1 && (txt.indexOf('video_versions') !== -1 || txt.indexOf('carousel_media') !== -1 || txt.indexOf('image_versions2') !== -1)) {
                                window.__AnyLinkIg.onPolarisJson(txt, location.href);
                                return 'FOUND_SJS';
                              }
                            }
                            var vids = document.querySelectorAll('video, video source');
                            for (var j = 0; j < vids.length; j++) {
                              var src = vids[j].currentSrc || vids[j].src || '';
                              if (src && src.indexOf('http') === 0 && src.indexOf('blob:') !== 0) {
                                window.__AnyLinkIg.onDirectVideo(src);
                              }
                            }
                          } catch(_e){}
                          return 'WAIT';
                        })();
                    """.trimIndent()

                    fun runPolarisFetch(view: WebView?, pageUrl: String) {
                        if (done || queriedGql || view == null) return
                        val code = Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""").find(pageUrl)?.groupValues?.getOrNull(1)
                            ?: Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""").find(cleanUrl)?.groupValues?.getOrNull(1)
                            ?: return
                        val mediaId = HostResolvers.instagramShortcodeToPk(code) ?: return
                        queriedGql = true
                        val fetchJs = """
                            (function(){
                              try {
                                var html = document.documentElement ? document.documentElement.innerHTML : '';
                                var lsdM = html.match(/"LSD",\[\],\{"token":"([^"]+)"/);
                                var lsd = lsdM ? lsdM[1] : '';
                                var csrfM = document.cookie.match(/(?:^|;\s*)csrftoken=([^;]+)/);
                                var csrf = csrfM ? csrfM[1] : '';
                                var body = new URLSearchParams({
                                  lsd: lsd,
                                  fb_api_caller_class: 'RelayModern',
                                  fb_api_req_friendly_name: 'PolarisLoggedOutDesktopWWWPostRootContentQuery',
                                  server_timestamps: 'true',
                                  variables: JSON.stringify({media_id: '$mediaId'}),
                                  doc_id: '$IG_DOC_ID'
                                });
                                fetch('https://www.instagram.com/api/graphql', {
                                  method: 'POST',
                                  credentials: 'include',
                                  headers: {
                                    'Content-Type': 'application/x-www-form-urlencoded',
                                    'X-IG-App-ID': '$IG_APP_ID',
                                    'X-ASBD-ID': '359341',
                                    'X-IG-WWW-Claim': '0',
                                    'X-FB-Friendly-Name': 'PolarisLoggedOutDesktopWWWPostRootContentQuery',
                                    'X-CSRFToken': csrf,
                                    'X-FB-LSD': lsd,
                                    'X-Requested-With': 'XMLHttpRequest'
                                  },
                                  body: body.toString()
                                }).then(function(r){ return r.text(); }).then(function(t){
                                  if (t && t.indexOf('xig_polaris_media') !== -1) {
                                    window.__AnyLinkIg.onPolarisJson(t, location.href);
                                  }
                                }).catch(function(){});
                              } catch(_e){}
                            })();
                        """.trimIndent()
                        view.evaluateJavascript(fetchJs, null)
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): android.webkit.WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            val lower = reqUrl.lowercase()
                            if (reqUrl.startsWith("http") &&
                                (".mp4" in lower || "cdninstagram.com/o1/v/" in lower || "fbcdn.net/o1/v/" in lower) &&
                                "bytestart=" !in lower &&
                                "byteend=" !in lower
                            ) {
                                capturedMp4s.add(reqUrl)
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            if (!url.isNullOrBlank() && url.startsWith("http")) lastUrlRef.set(url)
                            view?.evaluateJavascript(hookAndScanJs, null)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            val curUrl = url?.takeIf { it.startsWith("http") } ?: lastUrlRef.get()
                            lastUrlRef.set(curUrl)
                            view?.evaluateJavascript(hookAndScanJs) { res ->
                                if (res?.contains("FOUND_SJS") != true && !done) {
                                    runPolarisFetch(view, curUrl)
                                }
                            }
                            view?.postDelayed({
                                if (!done) {
                                    view.evaluateJavascript(hookAndScanJs, null)
                                    runPolarisFetch(view, lastUrlRef.get())
                                }
                            }, 2_200L)
                            view?.postDelayed({
                                if (!done) {
                                    finish(null)
                                }
                            }, 8_500L)
                        }
                    }

                    cont.invokeOnCancellation {
                        runCatching { webView.stopLoading() }
                    }
                    webView.loadUrl(cleanUrl)
                }
            }
            foundProbe.get() ?: capturedMp4s
                .sortedByDescending { u ->
                    val l = u.lowercase()
                    when {
                        "audio" in l || "_dashinit" in l -> 0
                        ".mp4" in l -> 10
                        else -> 5
                    }
                }
                .firstOrNull()?.let { mp4 ->
                    val sc = Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""").find(lastUrlRef.get())?.groupValues?.getOrNull(1)
                        ?: Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""").find(cleanUrl)?.groupValues?.getOrNull(1)
                        ?: "reel"
                    val label = "instagram_$sc"
                    ProbeResult(
                        kind = "direct",
                        url = mp4,
                        sourceUrl = cleanUrl,
                        title = label,
                        filename = "$label.mp4",
                        extractor = "instagram",
                        supportsResume = true,
                        directUrl = mp4,
                        requestHeaders = mapOf("Referer" to "https://www.instagram.com/", "User-Agent" to HostResolvers.USER_AGENT),
                    )
                }
        } finally {
            runCatching {
                webView.stopLoading()
                webView.removeAllViews()
                webView.destroy()
            }
        }
    }
}
