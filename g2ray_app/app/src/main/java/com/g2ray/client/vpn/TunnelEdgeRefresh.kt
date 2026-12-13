package com.g2ray.client.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.g2ray.client.network.NetworkDnsResolver
import com.g2ray.client.network.RouteCandidateDiscovery
import com.g2ray.client.network.RouteEndpoint
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient

internal class EdgeRefreshCooldown {
    private var previous: RouteEndpoint? = null
    private var network = 0L
    private var attemptedAt = 0L

    @Synchronized
    fun claim(endpoint: RouteEndpoint, generation: Long, elapsedMs: Long): Boolean {
        if (previous == endpoint && network == generation && elapsedMs - attemptedAt in 0 until 300_000L) return false
        previous = endpoint
        network = generation
        attemptedAt = elapsedMs
        return true
    }
}

/** Only resolve through this VPN. A torn-down VPN must never fall back to carrier sockets. */
internal object TunnelEdgeRefresh {
    fun allowed(policy: RoutingPolicy): Boolean {
        // An arbitrary direct rule can include an IP range. Do not override user routing.
        if (policy.activeRules.any { it.action == RoutingAction.Direct }) return false
        return policy.bypassDomains.none { suffix ->
            listOf("cloudflare-dns.com", "dns.google").any { it == suffix || it.endsWith(".$suffix") }
        }
    }

    suspend fun discover(
        connectivity: ConnectivityManager,
        endpoint: RouteEndpoint,
        current: () -> Boolean
    ): List<String> {
        val vpn = connectivity.activeNetwork ?: return emptyList()
        fun verified() = current() && connectivity.activeNetwork == vpn &&
            connectivity.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (!verified()) return emptyList()
        val resolver = NetworkDnsResolver(timeoutMs = 2_500)
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(vpn.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = resolver.lookup(vpn, hostname)
            })
            .retryOnConnectionFailure(false)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        try {
            // No system answer for the dial host and no replay of historical hints.
            val addresses = withTimeoutOrNull(6_000L) {
                RouteCandidateDiscovery(client) { emptyList() }
                    .discover(mapOf(endpoint to emptyList())).map { it.address }
            }.orEmpty()
            currentCoroutineContext().ensureActive()
            return if (verified()) addresses else emptyList()
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
        }
    }
}
