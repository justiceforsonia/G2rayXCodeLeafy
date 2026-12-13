package com.g2ray.client.vpn

import com.g2ray.client.data.SecureKeyValueStore
import com.g2ray.client.network.RouteEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EdgeHintsTest {
    private var raw: String? = null
    private val prefs = VpnEnginePreferences(object : SecureKeyValueStore {
        override fun getString(key: String, defaultValue: String?) = raw ?: defaultValue
        override fun putString(key: String, value: String?) { raw = value }
        override fun putStrings(values: Map<String, String?>) = error("unexpected settings write")
        override fun remove(vararg keys: String) = error("unexpected settings deletion")
    })
    private val endpoint = RouteEndpoint("example.org", 443)
    private val targets = listOf(endpoint)
    private val now = 1_800_000_000_000L
    private val ips = listOf("20.85.77.48")

    @Test
    fun lifetimeIsExclusiveAndInvalidTimestampsCannotPoisonFutureReads() {
        assertFalse(prefs.rememberEdgeHints(endpoint, ips, 0))
        assertTrue(prefs.rememberEdgeHints(endpoint, ips, now))
        assertEquals(ips, prefs.edgeHints(targets, now + 86_399_999L)[endpoint])
        assertTrue(prefs.edgeHints(targets, now - 1L).isEmpty())
        assertTrue(prefs.edgeHints(targets, now + 86_400_000L).isEmpty())
        raw = "[bad"
        assertTrue(prefs.edgeHints(targets, now).isEmpty())
    }

    @Test
    fun normalizesDnsNameAndNeverMixesPortsOrNames() {
        assertTrue(prefs.rememberEdgeHints(RouteEndpoint(" EXAMPLE.Org. ", 443), ips, now))
        assertFalse(prefs.rememberEdgeHints(RouteEndpoint("1.2.3.4", 443), ips, now))
        assertFalse(prefs.rememberEdgeHints(endpoint.copy(port = 0), ips, now))
        assertEquals(mapOf(endpoint to ips), prefs.edgeHints(targets + endpoint.copy(port = 8443) +
            endpoint.copy(hostname = "www.example.org"), now))
    }

    @Test
    fun invalidReservedPrivateDuplicateAndExcessAddressesAreNotCandidates() {
        val invalid = listOf("10.0.0.1", "198.18.0.1", "192.0.2.8", "172.16.1.1", "100.64.1.1",
            "127.0.0.1", "224.0.0.1", "::1", "example.org", "008.8.8.8", "8.8.8.256", "169.254.1.1")
        val valid = (1..35).map { "20.85.77.$it" }
        assertTrue(prefs.rememberEdgeHints(endpoint, invalid + valid.first() + valid, now))
        assertFalse(prefs.rememberEdgeHints(endpoint, invalid, now + 1))
        assertEquals(valid.take(24), prefs.edgeHints(targets, now + 2)[endpoint])
        val serialized = requireNotNull(raw)
        raw = serialized.replace("20.85.77.1\"", "127.0.0.1\"")
        assertEquals(valid.take(24).drop(1), prefs.edgeHints(targets, now + 3)[endpoint])
    }

    @Test
    fun oneBoundedEncryptedRecordKeepsOnlyMostRecentOrigins() {
        val keys = (1..32).map { endpoint.copy(port = it) }
        keys.forEachIndexed { i, key -> prefs.rememberEdgeHints(key, ips, now + i) }
        assertEquals(keys.takeLast(16).toSet(), prefs.edgeHints(keys, now + 32).keys)
    }

    @Test
    fun failedDiscoveryDoesNotRepeatOnEveryHealthConfirmation() {
        val gate = EdgeRefreshCooldown()
        assertTrue(gate.claim(endpoint, 7L, 500L))
        assertFalse(gate.claim(endpoint, 7L, 300_499L))
        assertTrue(gate.claim(endpoint, 7L, 300_500L))
        assertTrue(gate.claim(endpoint, 8L, 300_501L))
        assertTrue(gate.claim(endpoint.copy(port = 8443), 8L, 300_502L))
    }

    @Test
    fun bypassPolicyCannotSpillDiscoveryOutsideTheTunnel() {
        assertTrue(TunnelEdgeRefresh.allowed(RoutingPolicy(bypassDomains = listOf("example.org"))))
        assertFalse(TunnelEdgeRefresh.allowed(RoutingPolicy(bypassDomains = listOf("google"))))
        assertFalse(TunnelEdgeRefresh.allowed(RoutingPolicy(bypassDomains = listOf("cloudflare-dns.com"))))
        assertFalse(TunnelEdgeRefresh.allowed(RoutingPolicy(customRulesEnabled = true,
            customRules = listOf(RoutingRule(RoutingAction.Direct, ip = listOf("geoip:private"))))))
    }
}
