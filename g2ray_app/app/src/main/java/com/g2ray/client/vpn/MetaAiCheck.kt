package com.g2ray.client.vpn

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Opens meta.ai the way a visitor does, because its server answers only real browsers. Meta says
 * "isn't available yet in your country" with a mark inside the page, also for addresses in the US.
 */
internal object MetaAiCheck {
    private const val PAGE = "https://www.meta.ai/"
    private const val LIMIT_MS = 45_000L
    private const val LOOK = "(function(){var h=document.documentElement.innerHTML;" +
        "return [document.readyState==='complete',h.indexOf('ECTO_GEO_REFUSAL')>=0," +
        "/isAllowed\\\\?\":true/.test(h),/isAllowed\\\\?\":false/.test(h)].join()})()"

    /** Null while the page is still loading. */
    internal fun read(answer: String?): MetaAiAnswer? {
        val marks = answer?.trim('"')?.split(',')?.map { it == "true" }?.takeIf { it.size == 4 } ?: return null
        val (complete, refusal, allowed, blocked) = marks
        return when {
            refusal || blocked -> MetaAiAnswer.Refused
            complete && allowed -> MetaAiAnswer.Accepted
            else -> null
        }
    }

    internal fun staysOnPage(host: String?) = host != null && (host == "meta.ai" || host.endsWith(".meta.ai"))

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun run(context: Context): MetaAiAnswer = withContext(Dispatchers.Main) {
        val view = try { WebView(context.applicationContext) } catch (_: RuntimeException) { return@withContext MetaAiAnswer.Unclear }
        try {
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                setGeolocationEnabled(false)
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && !staysOnPage(request.url.takeIf { it.scheme == "https" }?.let(Uri::getHost))
            }
            view.layout(0, 0, 1080, 1920)
            view.loadUrl(PAGE)
            withTimeoutOrNull(LIMIT_MS) {
                // The refusal comes in a later part of the page, so one good look is not enough.
                var accepted = 0
                var answer: MetaAiAnswer? = null
                while (answer != MetaAiAnswer.Refused && accepted < 3) {
                    delay(700)
                    answer = read(look(view))
                    if (answer == MetaAiAnswer.Accepted) accepted++ else accepted = 0
                }
                answer
            } ?: MetaAiAnswer.Unclear
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            view.stopLoading()
            view.clearCache(true)
            view.destroy()
            // Every check is a first visit, and nothing of it stays on the phone.
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
        }
    }

    private suspend fun look(view: WebView): String? = suspendCancellableCoroutine { next ->
        view.evaluateJavascript(LOOK) { if (next.isActive) next.resume(it) }
    }
}
