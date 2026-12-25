package com.g2ray.client.network

import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.parser.VlessUriParser
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Time of a plain TCP connect from this phone to each edge. It finds the edges that this
 * network reaches at all, and it is the part of a delay test that the running VPN saves:
 * its connections to the edge are already open. The nearest edge is not always the best,
 * because the way from there to the Codespace counts as well.
 *
 * Mobile carriers send connections over different paths, chosen by the port numbers.
 * One path can be 100 ms longer, so every edge gets several attempts. The core opens
 * its own connections in the same way and also keeps the quickest.
 */
internal object EdgeDistance {
    private const val ROUNDS = 3
    private const val ATTEMPTS_PER_ROUND = 2
    private const val PARALLEL = 12
    private const val TIMEOUT_MS = 1_500

    fun key(profile: G2RayProfile): String = "${profile.address}:${profile.port}"

    suspend fun measure(
        profiles: List<G2RayProfile>,
        connect: (String, Int) -> Long? = ::connectMs
    ): Map<String, Long> = withContext(Dispatchers.IO) {
        val edges = profiles.filter { VlessUriParser.isUsablePublicIpv4(it.address) }.distinctBy(::key)
        val best = mutableMapOf<String, Long>()
        repeat(ROUNDS) {
            for (group in edges.chunked(PARALLEL)) {
                currentCoroutineContext().ensureActive()
                coroutineScope {
                    group.flatMap { edge ->
                        List(ATTEMPTS_PER_ROUND) { async { key(edge) to connect(edge.address, edge.port) } }
                    }.awaitAll()
                }.forEach { (edge, ms) ->
                    if (ms != null) best[edge] = minOf(ms, best[edge] ?: Long.MAX_VALUE)
                }
            }
        }
        best
    }

    private fun connectMs(address: String, port: Int): Long? = try {
        Socket().use { socket ->
            val started = System.nanoTime()
            socket.connect(InetSocketAddress(address, port), TIMEOUT_MS)
            ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
