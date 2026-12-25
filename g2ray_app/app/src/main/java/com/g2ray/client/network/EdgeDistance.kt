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
 * Time of a plain TCP connect from this phone to each edge. A small request through
 * the tunnel takes about equally long over every edge, because the whole way stays
 * the same. But the phone's own provider carries the part up to the edge, and there
 * packets get lost: with a server in the USA, downloads over an American edge failed
 * where the same downloads over a European edge worked.
 */
internal object EdgeDistance {
    private const val ROUNDS = 3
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
                    group.map { edge -> async { key(edge) to connect(edge.address, edge.port) } }.awaitAll()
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
