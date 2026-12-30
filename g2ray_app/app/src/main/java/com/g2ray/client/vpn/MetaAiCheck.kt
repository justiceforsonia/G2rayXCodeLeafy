package com.g2ray.client.vpn

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun ConnectivityManager.activeVpn(): Network? =
    activeNetwork?.takeIf { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }

/**
 * Android's "Block connections without VPN" never blocks the VPN app itself. A page that is open here
 * when the VPN ends would go on with the phone's real address, so it has to stop by itself.
 */
internal class VpnOnly(private val networks: ConnectivityManager) : ConnectivityManager.NetworkCallback() {
    val ended = CompletableDeferred<Unit>()

    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        if (!networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) ended.complete(Unit)
    }

    override fun onLost(network: Network) { ended.complete(Unit) }

    /** G2Ray says that it stops before it closes the VPN, so the page is gone by then. */
    suspend fun endWith(states: Flow<TunnelState>) {
        states.first { it in setOf(TunnelState.Stopping, TunnelState.Disconnected, TunnelState.Disabled, TunnelState.Error) }
        ended.complete(Unit)
    }

    /** Null lets a request go on. */
    fun refuse(): WebResourceResponse? {
        if (!ended.isCompleted && networks.activeVpn() != null) return null
        ended.complete(Unit)
        return WebResourceResponse("text/plain", "utf-8", 403, "No VPN", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
}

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
        val networks = context.getSystemService(ConnectivityManager::class.java)
        if (networks?.activeVpn() == null) return@withContext MetaAiAnswer.NoVpn
        val vpn = VpnOnly(networks)
        val view = try { WebView(context.applicationContext) } catch (_: RuntimeException) { return@withContext MetaAiAnswer.Unclear }
        var watching = false
        try {
            networks.registerDefaultNetworkCallback(vpn)
            watching = true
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

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = vpn.refuse()
            }
            view.layout(0, 0, 1080, 1920)
            view.loadUrl(PAGE)
            withTimeoutOrNull(LIMIT_MS) {
                val page = async { judge(view) }
                val stop = launch { vpn.endWith(VpnStateRepository.state.map { it.tunnelState }) }
                select {
                    vpn.ended.onAwait { MetaAiAnswer.NoVpn }
                    page.onAwait { it }
                }.also { page.cancel(); stop.cancel() }
            } ?: MetaAiAnswer.Unclear
        } finally {
            view.settings.blockNetworkLoads = true
            if (watching) networks.unregisterNetworkCallback(vpn)
            view.stopLoading()
            view.clearCache(true)
            view.destroy()
            // Every check is a first visit, and nothing of it stays on the phone.
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
        }
    }

    private suspend fun judge(view: WebView): MetaAiAnswer {
        // The refusal comes in a later part of the page, so one good look is not enough.
        var accepted = 0
        while (true) {
            delay(700)
            when (read(look(view))) {
                MetaAiAnswer.Refused -> return MetaAiAnswer.Refused
                MetaAiAnswer.Accepted -> if (++accepted == 3) return MetaAiAnswer.Accepted
                else -> accepted = 0
            }
        }
    }

    private suspend fun look(view: WebView): String? = suspendCancellableCoroutine { next ->
        view.evaluateJavascript(LOOK) { if (next.isActive) next.resume(it) }
    }
}
