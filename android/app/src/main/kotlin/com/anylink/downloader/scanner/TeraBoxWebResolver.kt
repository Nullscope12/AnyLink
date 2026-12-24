package com.anylink.downloader.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.anylink.downloader.engine.HostResolvers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

data class TeraBoxWebCapture(
    val finalUrl: String = "",
    val html: String = "",
    val cookies: Map<String, String> = emptyMap(),
    val apiPayloads: List<String> = emptyList(),
)

/**
 * Offscreen Chromium WebView fallback for TeraBox shares when direct HTTP endpoints
 * return anti-bot/Cloudflare verification challenges or strip jsToken/sign tokens.
 * Captures browser-verified cookies and official share/list / shorturlinfo JSON payloads.
 */
object TeraBoxWebResolver {

    private val cookieDomains = listOf(
        "https://terabox.com",
        "https://www.terabox.com",
        "https://1024terabox.com",
        "https://www.1024terabox.com",
        "https://dm.1024tera.com",
        "https://www.1024tera.com",
        "https://www.terabox.app",
        "https://dm.terabox.app",
        "https://www.freeterabox.com",
        "https://www.1024-terabox.com",
    )

    fun collectWebViewCookies(): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        runCatching {
            val cm = CookieManager.getInstance()
            for (domainUrl in cookieDomains) {
                val raw = cm.getCookie(domainUrl).orEmpty()
                raw.split(";").forEach { part ->
                    val trimmed = part.trim()
                    val eq = trimmed.indexOf('=')
                    if (eq > 0) {
                        val k = trimmed.substring(0, eq).trim()
                        val v = trimmed.substring(eq + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) {
                            merged[k] = v
                        }
                    }
                }
            }
        }
        return merged
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun solveSharePage(
        context: Context,
        shareUrl: String,
        surl: String,
        timeoutMs: Long = 14_000L,
    ): TeraBoxWebCapture = withContext(Dispatchers.Main) {
        val targetUrl = "https://www.1024terabox.com/sharing/link?surl=$surl&clearCache=1"
        val capturedPayloads = CopyOnWriteArrayList<String>()
        var latestHtml = ""
        var latestUrl = shareUrl

        val webView = WebView(context)
        try {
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

            val hookJs = """
                (function(){
                  if (window.__anylinkTbHooked) return;
                  window.__anylinkTbHooked = true;
                  function report(u, body){
                    try {
                      if (!u || !body) return;
                      var lu = String(u).toLowerCase();
                      if (lu.indexOf('share/list') !== -1 || lu.indexOf('shorturlinfo') !== -1 ||
                          lu.indexOf('share/download') !== -1 || lu.indexOf('tplconfig') !== -1) {
                        window.__AnyLinkTb.onApiResponse(String(u), String(body));
                      }
                    } catch(_e){}
                  }
                  var origFetch = window.fetch;
                  if (origFetch) {
                    window.fetch = function(input, init){
                      var u = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                      return origFetch.apply(this, arguments).then(function(resp){
                        try {
                          resp.clone().text().then(function(txt){ report(u, txt); });
                        } catch(_e){}
                        return resp;
                      });
                    };
                  }
                  var origOpen = XMLHttpRequest.prototype.open;
                  var origSend = XMLHttpRequest.prototype.send;
                  XMLHttpRequest.prototype.open = function(method, url){
                    this.__anylinkUrl = url;
                    return origOpen.apply(this, arguments);
                  };
                  XMLHttpRequest.prototype.send = function(){
                    this.addEventListener('load', function(){
                      try { report(this.__anylinkUrl, this.responseText); } catch(_e){}
                    });
                    return origSend.apply(this, arguments);
                  };
                })();
            """.trimIndent()

            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var done = false
                    var finishScheduled = false

                    fun finishNow() {
                        if (done) return
                        done = true
                        val dumpJs = """
                            (function(){
                              try {
                                return JSON.stringify({
                                  href: location.href || '',
                                  html: (document.documentElement ? document.documentElement.outerHTML : '').slice(0, 260000),
                                  jsToken: (window.locals && window.locals.get && window.locals.get('jsToken')) || '',
                                  yunData: window.yunData || null
                                });
                              } catch(e){
                                return JSON.stringify({href: location.href || '', html: ''});
                              }
                            })();
                        """.trimIndent()
                        webView.evaluateJavascript(dumpJs) { raw ->
                            runCatching {
                                val unescaped = raw?.removeSurrounding("\"")
                                    ?.replace("\\u003C", "<")
                                    ?.replace("\\\"", "\"")
                                    ?.replace("\\\\", "\\")
                                    ?.replace("\\n", "\n")
                                    ?: "{}"
                                val obj = JSONObject(unescaped)
                                latestUrl = obj.optString("href", latestUrl).ifBlank { latestUrl }
                                latestHtml = obj.optString("html", "")
                                val jt = obj.optString("jsToken", "")
                                if (jt.isNotBlank()) {
                                    capturedPayloads.add("""{"jsToken":"$jt"}""")
                                }
                                obj.optJSONObject("yunData")?.let { yd ->
                                    capturedPayloads.add(yd.toString())
                                }
                            }
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }

                    val bridge = object {
                        @JavascriptInterface
                        fun onApiResponse(url: String, body: String) {
                            if (body.trimStart().startsWith("{")) {
                                capturedPayloads.add(body)
                                val hasFiles = "\"list\"" in body && "\"server_filename\"" in body
                                if (hasFiles && !done) {
                                    webView.post { finishNow() }
                                }
                            }
                        }
                    }
                    webView.addJavascriptInterface(bridge, "__AnyLinkTb")

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            if (!url.isNullOrBlank()) latestUrl = url
                            view?.evaluateJavascript(hookJs, null)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (!url.isNullOrBlank()) latestUrl = url
                            view?.evaluateJavascript(hookJs, null)
                            if (!finishScheduled && !done) {
                                finishScheduled = true
                                view?.postDelayed({ finishNow() }, 4_500L)
                            }
                        }
                    }

                    cont.invokeOnCancellation {
                        runCatching { webView.stopLoading() }
                    }
                    webView.loadUrl(targetUrl)
                }
            }
            runCatching { cm.flush() }
            TeraBoxWebCapture(
                finalUrl = latestUrl,
                html = latestHtml,
                cookies = collectWebViewCookies(),
                apiPayloads = capturedPayloads.toList(),
            )
        } finally {
            runCatching {
                webView.stopLoading()
                webView.removeAllViews()
                webView.destroy()
            }
        }
    }
}
