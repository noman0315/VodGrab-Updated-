package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * Fallback helper that uses Android's built-in Chromium WebView to pass
 * Cloudflare TLS/JS checks on kick.com endpoints and share cf_clearance cookies
 * with OkHttp. Invoked ONLY when direct OkHttp calls get blocked (403/HTML).
 */
object KickWebResolver {

    const val CHROME_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36"

    fun getKickCookies(): String? {
        return runCatching {
            CookieManager.getInstance().getCookie("https://kick.com")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * Loads a Kick API or webpage URL in an offscreen WebView, waits for JSON or
     * rendered content (bypassing basic Cloudflare JS interstitials), and returns
     * the decoded body text.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchWithWebView(
        context: Context,
        targetUrl: String,
        expectJson: Boolean,
        timeoutMs: Long = 11_000L
    ): String? = withTimeoutOrNull(timeoutMs) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val handler = Handler(Looper.getMainLooper())
                var finished = false
                var pollCount = 0
                var webView: WebView? = null

                fun finish(result: String?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    runCatching { CookieManager.getInstance().flush() }
                    runCatching {
                        webView?.stopLoading()
                        webView?.destroy()
                    }
                    webView = null
                    if (cont.isActive) cont.resume(result)
                }

                fun extractBody(attemptPoll: Boolean) {
                    val wv = webView ?: return
                    val js = if (expectJson) {
                        "(function(){return document.body ? (document.body.innerText || document.documentElement.innerText || '') : '';})()"
                    } else {
                        "(function(){return document.documentElement ? document.documentElement.outerHTML : '';})()"
                    }
                    wv.evaluateJavascript(js) { raw ->
                        if (finished) return@evaluateJavascript
                        val decoded = decodeJsString(raw).orEmpty().trim()
                        val looksLikeCf = decoded.contains("Just a moment", ignoreCase = true) ||
                            decoded.contains("cf-browser-verification", ignoreCase = true) ||
                            decoded.contains("Enable JavaScript and cookies to continue", ignoreCase = true)

                        if (expectJson) {
                            val isJson = (decoded.startsWith("{") && decoded.endsWith("}")) ||
                                (decoded.startsWith("[") && decoded.endsWith("]"))
                            if (isJson && !looksLikeCf) {
                                finish(decoded)
                                return@evaluateJavascript
                            }
                        } else if (decoded.length > 400 && !looksLikeCf &&
                            (decoded.contains("m3u8") || decoded.contains("playback_url") || decoded.contains("clip_url") || decoded.contains("\"source\""))
                        ) {
                            finish(decoded)
                            return@evaluateJavascript
                        }

                        if (attemptPoll && pollCount < 14) {
                            pollCount++
                            handler.postDelayed({ extractBody(true) }, 650L)
                        } else if (!looksLikeCf && decoded.isNotBlank()) {
                            finish(decoded)
                        }
                    }
                }

                try {
                    val appCtx = context.applicationContext
                    CookieManager.getInstance().setAcceptCookie(true)
                    val wv = WebView(appCtx)
                    webView = wv
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        userAgentString = CHROME_UA
                        cacheMode = WebSettings.LOAD_DEFAULT
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        loadsImagesAutomatically = false
                        blockNetworkImage = true
                    }
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (!finished) {
                                handler.postDelayed({ extractBody(true) }, 350L)
                            }
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true && !finished) {
                                // Still give a brief chance for challenge redirect
                                handler.postDelayed({
                                    if (!finished) finish(null)
                                }, 500L)
                            }
                        }
                    }

                    val headers = mapOf(
                        "Accept" to if (expectJson) "application/json, text/plain, */*" else "text/html,application/xhtml+xml,*/*",
                        "Accept-Language" to "en-US,en;q=0.9",
                        "Referer" to "https://kick.com/"
                    )
                    wv.loadUrl(targetUrl, headers)

                    cont.invokeOnCancellation {
                        handler.post { finish(null) }
                    }
                } catch (_: Throwable) {
                    finish(null)
                }
            }
        }
    }

    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val parsed = JSONTokener(raw).nextValue()
            parsed?.toString()
        }.getOrNull()
    }
}
