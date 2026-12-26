package com.g2ray.client.network

import com.g2ray.client.parser.VlessUriParser
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WarmDelayTest {
    private fun profile(address: String, type: String = "xhttp") = VlessUriParser.parse(
        "vless://11111111-1111-4111-8111-111111111111@$address:443?encryption=none&security=tls" +
            "&sni=demo-443.app.github.dev&host=demo-443.app.github.dev&type=$type&path=%2F&mode=packet-up" +
            (if (type == "xhttp") "&alpn=h2" else "") + "#test"
    ).getOrThrow()

    @Test
    fun theBestConnectionCountsAndRoutesWithoutAnAnswerStayUnknown() = runTest {
        val connections = ConcurrentHashMap<String, AtomicInteger>()
        val open = AtomicInteger()
        val most = AtomicInteger()
        val routes = listOf("20.85.77.1", "20.85.77.2", "20.85.77.3", "20.85.77.4", "demo-443.app.github.dev").map(::profile)
        val measured = WarmDelay.measure(routes + profile("20.85.77.1") + profile("20.85.77.5", "ws")) { route ->
            val nth = connections.getOrPut(route.address) { AtomicInteger() }.incrementAndGet()
            most.accumulateAndGet(open.incrementAndGet(), ::maxOf)
            delay(5)
            open.decrementAndGet()
            when {
                route.address == "20.85.77.3" -> emptyList()
                nth == 1 -> listOf(900L, 950L, 2_000L, 920L) // a slow carrier path
                else -> listOf(250L, 240L, 1_500L, 260L) // one lost packet changes nothing
            }
        }
        assertEquals(setOf("20.85.77.1", "20.85.77.2", "20.85.77.4", "demo-443.app.github.dev"),
            measured.keys.mapTo(mutableSetOf()) { it.substringBefore(':') })
        assertEquals(setOf(260L), measured.values.toSet())
        assertEquals("every route once, WebSocket never", 5, connections.size)
        assertTrue(connections.values.all { it.get() == 3 })
        assertTrue("too many at a time measure their own queue: $most", most.get() <= 9)
        assertEquals(260L, measured[WarmDelay.key(routes[0])])
    }
}
