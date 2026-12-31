package com.g2ray.client.vpn

import android.annotation.SuppressLint
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.g2ray.client.model.TunnelState
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal fun ConnectivityManager.activeVpn(): Network? =
    activeNetwork?.takeIf { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }

/**
 * Opens meta.ai the way a visitor does, because its server answers only real browsers. Meta says
 * "isn't available yet in your country" with a mark inside the page, also for addresses in the US.
 */
internal object MetaAiCheck {
    private const val PAGE = "https://www.meta.ai/"
    private const val LIMIT_MS = 45_000L
    private const val FIRST_LIMIT_MS = 15_000L
    // Until the old browser process is gone.
    private const val PAUSE_MS = 3_000L
    private const val LOOK = "(function(){var h=document.documentElement.innerHTML;" +
        "return [document.readyState==='complete',h.indexOf('ECTO_GEO_REFUSAL')>=0," +
        "/isAllowed\\\\?\":true/.test(h)].join()})()"

    /** Null while the page is still loading, or when it says nothing about the address. */
    internal fun read(answer: String?): MetaAiAnswer? {
        val marks = answer?.trim('"')?.split(',')?.map { it == "true" }?.takeIf { it.size == 3 } ?: return null
        val (complete, refusal, allowed) = marks
        return when {
            refusal -> MetaAiAnswer.Refused
            complete && allowed -> MetaAiAnswer.Accepted
            else -> null
        }
    }

    internal fun staysOnPage(host: String?) = host != null && (host == "meta.ai" || host.endsWith(".meta.ai"))

    /**
     * The page normally answers within five seconds, but once in a while a connection gets stuck and never does.
     * So a new browser with new connections asks again, and that one gets the time a slow line needs.
     */
    internal suspend fun askTwice(ask: suspend (limitMs: Long) -> MetaAiAnswer): MetaAiAnswer {
        val first = ask(FIRST_LIMIT_MS)
        if (first != MetaAiAnswer.Unclear) return first
        delay(PAUSE_MS)
        return ask(LIMIT_MS)
    }

    /** Asks the [MetaAiProbe]. The process of the VPN never opens a page itself. */
    suspend fun run(context: Context, states: Flow<TunnelState>, limitMs: Long = LIMIT_MS): MetaAiAnswer = coroutineScope {
        val answer = CompletableDeferred<MetaAiAnswer>()
        val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            answer.complete(MetaAiAnswer.entries.getOrElse(message.what) { MetaAiAnswer.Unclear })
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                try {
                    Messenger(service).send(Message.obtain().apply { replyTo = replies })
                } catch (_: RemoteException) {
                    answer.complete(MetaAiAnswer.Unclear)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) { answer.complete(MetaAiAnswer.Unclear) }
        }
        val ended = async {
            states.first { it in setOf(TunnelState.Stopping, TunnelState.Disconnected, TunnelState.Disabled, TunnelState.Error) }
            MetaAiAnswer.NoVpn
        }
        try {
            if (!context.bindService(Intent(context, MetaAiProbe::class.java), connection, Context.BIND_AUTO_CREATE)) MetaAiAnswer.Unclear
            else withTimeoutOrNull(limitMs + 5_000L) {
                select { ended.onAwait { it }; answer.onAwait { it } }
            } ?: MetaAiAnswer.Unclear
        } finally {
            ended.cancel()
            runCatching { context.unbindService(connection) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal suspend fun open(context: Context, page: String = PAGE): MetaAiAnswer {
        val crashed = CompletableDeferred<MetaAiAnswer>()
        val view = try { WebView(context) } catch (_: RuntimeException) { return MetaAiAnswer.Unclear }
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

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
                true.also { crashed.complete(MetaAiAnswer.Unclear) }
        }
        view.layout(0, 0, 1080, 1920)
        view.loadUrl(page)
        return withTimeoutOrNull(LIMIT_MS) {
            val judged = async { judge(view) }
            select { judged.onAwait { it }; crashed.onAwait { it } }.also { judged.cancel() }
        } ?: MetaAiAnswer.Unclear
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

/**
 * The browser runs in ":probe", for two reasons. Android's "Block connections without VPN" never blocks
 * the VPN app itself, so a page that is open when the VPN ends would go on with the phone's real address.
 * This whole process is tied to the VPN's network instead: without it, nothing in here has a connection.
 * And if the browser crashes or needs a lot of memory, the VPN does not notice.
 */
class MetaAiProbe : Service() {
    private val scope = MainScope()
    private val questions by lazy {
        Messenger(Handler(Looper.getMainLooper()) { question ->
            val asker = question.replyTo
            scope.launch {
                val answer = if (tieToVpn()) MetaAiCheck.open(this@MetaAiProbe) else MetaAiAnswer.NoVpn
                runCatching { asker.send(Message.obtain(null, answer.ordinal)) }
            }
            true
        })
    }

    override fun onCreate() {
        super.onCreate()
        forget()
        // Two processes must not share one browser folder.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { WebView.setDataDirectorySuffix("probe") }
    }

    override fun onBind(intent: Intent?): IBinder = questions.binder

    override fun onDestroy() {
        scope.cancel()
        forget()
        // The browser engine and all its connections end with the process.
        Process.killProcess(Process.myPid())
    }

    private fun tieToVpn(): Boolean {
        val networks = getSystemService(ConnectivityManager::class.java) ?: return false
        return networks.activeVpn()?.let(networks::bindProcessToNetwork) == true
    }

    /** Every check is a first visit, and nothing of it stays on the phone. No other part of the app uses a browser. */
    private fun forget() {
        for (folder in listOf(File(applicationInfo.dataDir), cacheDir)) {
            folder.listFiles { file -> file.name.startsWith("app_webview") || file.name.startsWith("WebView") }
                ?.forEach(File::deleteRecursively)
        }
    }
}
