package com.g2ray.client.network

import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.Transport
import com.g2ray.client.vpn.SocketProtector
import com.g2ray.client.vpn.SocksRoutePerformanceProbe.Companion.executeCancellable
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Time of a small request over a connection that is already open, as every click travels while the
 * VPN runs. The server itself answers, so the way from the edge to the Codespace is included.
 *
 * A delay test cannot tell this: it opens a new connection, and at some edges only the TLS setup
 * takes a second. On 26 December such tests preferred a European edge that needed 0.48 s per
 * request to an American one that needed 0.25 s.
 */
internal object WarmDelay {
    // Carriers send about half of all connections over a slower path. The core races for a good one.
    private const val CONNECTIONS = 3
    private const val REQUESTS = 4
    private const val PARALLEL_EDGES = 3 // more would measure their own queue

    private val baseClient by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS).build()
    }

    fun key(profile: G2RayProfile): String = "${profile.address}:${profile.port}/${profile.sni}${profile.path}"

    /** Routes that did not answer as this server does are missing from the result. */
    suspend fun measure(
        profiles: List<G2RayProfile>,
        ask: suspend (G2RayProfile) -> List<Long> = ::askRepeatedly
    ): Map<String, Long> = withContext(Dispatchers.IO) {
        val routes = profiles.filter { it.transport == Transport.XHTTP && it.security == "tls" && !it.sni.isNullOrBlank() }
            .distinctBy(::key)
        val best = mutableMapOf<String, Long>()
        for (group in routes.chunked(PARALLEL_EDGES)) {
            currentCoroutineContext().ensureActive()
            coroutineScope {
                group.flatMap { route -> List(CONNECTIONS) { async { key(route) to ask(route) } } }.awaitAll()
            }.forEach { (route, times) ->
                if (times.isNotEmpty()) best[route] = minOf(times.sorted()[times.size / 2], best[route] ?: Long.MAX_VALUE)
            }
        }
        best
    }

    private suspend fun askRepeatedly(profile: G2RayProfile): List<Long> {
        val pool = ConnectionPool(1, 10, TimeUnit.SECONDS)
        val client = baseClient.newBuilder().connectionPool(pool).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (SocketProtector.isNumericAddress(profile.address)) listOf(InetAddress.getByName(profile.address))
                else Dns.SYSTEM.lookup(profile.address)
        }).build()
        return try {
            val url = HttpUrl.Builder().scheme("https").host(requireNotNull(profile.sni)).port(profile.port)
                .encodedPath("/" + profile.path.trim().substringBefore('?').trimStart('/')).build()
            val request = Request.Builder().url(url).method("OPTIONS", null)
                .header("Access-Control-Request-Method", "POST")
                .apply { profile.hostHeader?.takeIf { it.isNotBlank() }?.let { header("Host", it) } }.build()
            List(1 + REQUESTS) {
                val started = System.nanoTime()
                val code = executeCancellable(client.newCall(request)) { response -> response.code }
                if (code != 200) return emptyList()
                ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            }.drop(1) // the first one paid for the connection
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        } finally {
            pool.evictAll()
        }
    }
}
