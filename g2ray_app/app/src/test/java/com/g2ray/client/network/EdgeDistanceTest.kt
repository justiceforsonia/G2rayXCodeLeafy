package com.g2ray.client.network

import com.g2ray.client.parser.VlessUriParser
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EdgeDistanceTest {
    private fun profile(address: String, type: String = "xhttp") = VlessUriParser.parse(
        "vless://11111111-1111-4111-8111-111111111111@$address:443?encryption=none&security=tls" +
            "&sni=demo-443.app.github.dev&host=demo-443.app.github.dev&type=$type&path=%2F&mode=packet-up" +
            (if (type == "xhttp") "&alpn=h2" else "") + "#test"
    ).getOrThrow()

    @Test
    fun keepsTheShortestConnectOfEachEdgeAndSkipsNamesAndDeadEdges() {
        val tries = ConcurrentHashMap<String, AtomicInteger>()
        val measured = runBlocking {
            EdgeDistance.measure(listOf(
                profile("20.85.77.1"), profile("20.85.77.1", "ws"), profile("20.85.77.2"), profile("20.85.77.3"),
                profile("demo-443.app.github.dev"), profile("10.0.0.1")
            )) { address, port ->
                assertEquals(443, port)
                when (val attempt = tries.getOrPut(address) { AtomicInteger() }.incrementAndGet()) {
                    1 -> if (address == "20.85.77.3") null else 1_200L // a lost first packet
                    else -> if (address == "20.85.77.3") null else 100L * address.last().digitToInt() + attempt
                }
            }
        }
        assertEquals(mapOf("20.85.77.1:443" to 102L, "20.85.77.2:443" to 202L), measured)
        assertEquals(setOf("20.85.77.1", "20.85.77.2", "20.85.77.3"), tries.keys.toSet())
        assertEquals(6, tries.getValue("20.85.77.1").get())
    }
}
