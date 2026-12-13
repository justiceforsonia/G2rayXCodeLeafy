package com.g2ray.client.ui

import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.Transport
import com.g2ray.client.model.TunnelState
import com.g2ray.client.network.DiscoveredRouteCandidate
import com.g2ray.client.network.RouteEndpoint
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.vpn.DOWNLOAD_FAILURE_COOLDOWN_MS
import com.g2ray.client.vpn.RoutePerformanceSummary
import com.g2ray.client.vpn.XrayDelaySummary
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RouteOptimizationCandidatesTest {
    private fun candidate(ip: String, host: String = "demo-443.app.github.dev", port: Int = 443) =
        DiscoveredRouteCandidate(RouteEndpoint(host, port), ip, setOf("system_dns"))

    @Test
    fun discoveredIpsNeverCrossDialHostOrPortAndKeepBothVirtualHosts() {
        val first = profile("xhttp", "front.example")
        val second = VlessUriParser.parse(first.rawUri.replace("demo-443", "other-443")).getOrThrow()
        val third = VlessUriParser.parse(first.rawUri.replace(":443?", ":8443?")).getOrThrow()
        val generated = G2RayViewModel.generateRouteCandidates(
            listOf(profile("ws"), first, second, third),
            listOf(candidate("20.85.77.2", "front.example"), candidate("20.85.77.3", "front.example", 8443),
                candidate("20.85.77.4", "wrong.example"), candidate("20.85.77.5"))
        )
        assertEquals(listOf("20.85.77.2", "20.85.77.2", "20.85.77.3", "20.85.77.5"), generated.map { it.address })
        assertEquals(listOf(first, second, third, profile("ws")).map(VlessUriParser::transportTemplateKey),
            generated.map(VlessUriParser::transportTemplateKey))
    }

    private fun profile(type: String, address: String = "20.85.77.1") = VlessUriParser.parse(
        "vless://11111111-1111-4111-8111-111111111111@$address:443?encryption=none&security=tls" +
            "&sni=demo-443.app.github.dev&host=demo-443.app.github.dev&type=$type&path=%2F&mode=packet-up" +
            (if (type == "xhttp") "&alpn=h2" else "") + "#test"
    ).getOrThrow()

    private fun measured(id: String, delay: Long, type: String = "xhttp") = profile(type, "20.85.77.$id").let { parsed ->
        val stored = StoredG2RayProfile(
            id, "a", "Test $id", parsed.rawUri, parsed.transport, parsed.address, parsed.port,
            requireNotNull(parsed.sni), requireNotNull(parsed.hostHeader), parsed.path, false, 1, 1
        )
        Triple(stored, parsed, XrayDelaySummary(true, delay, delay, 0, 3, 3, null))
    }

    @Test
    fun fastFailedDownloadNeverBeatsAWorkingRouteOrRestoresItselfFromPing() {
        val routes = listOf(measured("1", 50), measured("2", 1600), measured("3", 30, "ws"))
        val complete = RoutePerformanceSummary(true, 4_000_000, 1_000_000)
        val failed = RoutePerformanceSummary(false, error = "Timed out")
        val samples = mapOf("1" to failed, "2" to complete, "3" to complete)
        for (selected in listOf("1", "2")) {
            assertEquals("2", G2RayViewModel.automaticRouteChoice(
                routes, selected, Transport.XHTTP, samples, 10_000, "cell"
            )?.id)
        }
        assertNull(G2RayViewModel.automaticRouteChoice(
            routes, "1", Transport.XHTTP, samples - "2", 10_000, "cell"
        ))
    }

    @Test
    fun fastPingAloneCannotReplaceARouteWithACompletedDownload() {
        val routes = listOf(measured("1", 1300), measured("2", 90))
        val sample = RoutePerformanceSummary(true, 4_000_000, 1_000_000)
        fun choice(samples: Map<String, RoutePerformanceSummary>) =
            G2RayViewModel.automaticRouteChoice(routes, "1", Transport.XHTTP, samples, 10_000, "cell")?.id
        assertEquals("1", choice(mapOf("1" to sample)))
        assertEquals("2", choice(mapOf("1" to sample, "2" to sample)))
        assertEquals("2", choice(emptyMap()))
    }

    @Test
    fun transferFailuresAreNetworkScopedAndExpireOrYieldToANewResult() {
        val first = measured("1", 50)
        val failed = first.copy(first = first.first.copy(
            lastThroughputTestedAt = 10_000, lastThroughputNetworkKey = "cell", lastThroughputError = "timeout"
        ))
        val routes = listOf(failed, measured("2", 1600))
        fun choice(age: Long, key: String, transfers: Map<String, RoutePerformanceSummary> = emptyMap()) =
            G2RayViewModel.automaticRouteChoice(routes, "2", Transport.XHTTP, transfers, 10_000 + age, key)?.id
        assertEquals("2", choice(DOWNLOAD_FAILURE_COOLDOWN_MS, "cell"))
        assertEquals("1", choice(DOWNLOAD_FAILURE_COOLDOWN_MS + 1, "cell"))
        assertEquals("1", choice(1, "wifi"))
        assertEquals("1", choice(1, "cell", mapOf("1" to RoutePerformanceSummary(true, 5_000_000, 100_000))))
    }

    @Test
    fun smallGainAndUnconfirmedRoutesDoNotDisplaceTheSelection() {
        val fast = measured("2", 30)
        val routes = listOf(measured("1", 280), measured("3", 260), fast.copy(third = fast.third.copy(totalSamples = 1)))
        assertEquals("1", G2RayViewModel.automaticRouteChoice(
            routes, "1", Transport.XHTTP, emptyMap(), 10_000, "cell"
        )?.id)
    }

    @Test
    fun largeDiscoverySharesBudgetBetweenWsAndXhttp() {
        val existing = listOf(profile("xhttp"), profile("ws"))
        val generated = G2RayViewModel.generateRouteCandidates(existing, (2..25).map { candidate("20.85.77.$it") })
        assertEquals(12, generated.size)
        assertEquals(6, generated.count { it.transport == Transport.XHTTP })
        assertEquals(6, generated.count { it.transport == Transport.WS })
        assertTrue(generated.none { it.address == "20.85.77.1" })
        generated.forEach {
            assertEquals(existing.first().uuid, it.uuid)
            assertEquals(existing.first().sni, it.sni)
            assertEquals(existing.first().hostHeader, it.hostHeader)
        }
    }

    @Test
    fun manualOptimizeIncludesEverySavedProfileAndTheBoundedDiscoveries() {
        val existing = (1..47).map { index ->
            val parsed = profile("xhttp", "20.85.77.$index")
            StoredG2RayProfile(
                id = "p$index", accountId = "a", displayName = "Test $index", rawUri = parsed.rawUri,
                transport = parsed.transport, address = parsed.address, port = parsed.port,
                sni = requireNotNull(parsed.sni), hostHeader = requireNotNull(parsed.hostHeader), path = parsed.path,
                isDefault = index == 1, createdAt = index.toLong(), updatedAt = index.toLong()
            ) to parsed
        }
        val discoveries = (48..65).map { profile("ws", "20.85.77.$it") }
        val manual = G2RayViewModel.routeOptimizationProbes(existing, discoveries, manual = true)
        val automatic = G2RayViewModel.routeOptimizationProbes(existing, discoveries, manual = false)
        assertEquals(existing.map { it.first.id }, manual.mapNotNull { it.stored?.id })
        assertEquals(discoveries, manual.filter { it.generated }.map { it.profile })
        assertEquals(30, automatic.size)
        assertEquals(existing.first().first, automatic.first().stored)
    }

    @Test
    fun duplicatesAndKnownEndpointsDoNotConsumeNewCandidateBudget() {
        val xhttp = profile("xhttp")
        val existing = listOf(xhttp, profile("ws"), profile("xhttp", "20.85.77.2"))
        val generated = G2RayViewModel.generateRouteCandidates(
            existing, listOf(1, 2, 2, 3).map { candidate("20.85.77.$it") }, 3
        )
        assertEquals(3, generated.size)
        assertEquals(Transport.WS, generated.first().transport)
        assertEquals(3, generated.map(VlessUriParser::semanticRouteKey).distinct().size)
    }

    @Test
    fun selectedDeadRouteCannotBeTheOnlyAutomaticReadinessCandidate() {
        val selected = profile("xhttp")
        val otherXhttp = profile("xhttp", "20.85.77.2")
        val ws = profile("ws", "20.85.77.3")
        val result = G2RayViewModel.optimizationGuardCandidates(selected, listOf(selected, otherXhttp, ws))
        assertEquals(listOf(selected, ws, otherXhttp), result)
        assertEquals(listOf(selected), G2RayViewModel.optimizationGuardCandidates(selected, listOf(selected, selected)))
    }

    @Test
    fun confirmationIsBoundedAndIncludesTheIncumbentAndAlternateTransport() {
        val selected = profile("xhttp", "20.85.77.10")
        val fastest = profile("xhttp", "20.85.77.11")
        val ws = profile("ws", "20.85.77.12")
        val next = profile("xhttp", "20.85.77.13")
        val summary = XrayDelaySummary(true, 120, 120, 0, 1, 1, null)
        val candidates = G2RayViewModel.optimizationConfirmationCandidates(selected, listOf(
            selected to summary.copy(medianMs = 350), fastest to summary.copy(medianMs = 80),
            ws to summary.copy(medianMs = 130), next to summary.copy(medianMs = 90), fastest to summary
        ))
        assertEquals(listOf(selected, ws, fastest), candidates)
    }

    @Test
    fun failedIncumbentAndInvalidDelaysDoNotConsumeConfirmationSlots() {
        val selected = profile("xhttp")
        val ws = profile("ws", "20.85.77.12")
        val valid = XrayDelaySummary(true, 100, 100, 0, 1, 1, null)
        val candidates = G2RayViewModel.optimizationConfirmationCandidates(selected, listOf(
            selected to valid.copy(success = false), ws to valid,
            profile("xhttp", "20.85.77.13") to valid.copy(medianMs = 0),
            profile("xhttp", "20.85.77.14") to valid.copy(medianMs = 10_000)
        ))
        assertEquals(listOf(ws), candidates)
        assertTrue(G2RayViewModel.optimizationConfirmationCandidates(null, emptyList()).isEmpty())
    }

    @Test
    fun optionalNativeTestsRequireAFullyStoppedTunnel() {
        val stopped = setOf(TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error)
        TunnelState.entries.forEach { state ->
            assertEquals(state.name, state in stopped, G2RayViewModel.optionalRouteTestsAllowed(state))
        }
    }

    @Test
    fun directGithubWakePermitsVerificationButOldOrFutureWakeDoesNot() {
        val now = 1_000_000L
        assertTrue(G2RayViewModel.hasOptimizationReadinessEvidence(now, emptyList(), now))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(now - 300_001, emptyList(), now))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(now + 1, emptyList(), now))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(null, emptyList(), now))
    }

    @Test
    fun freshSuccessfulPingPermitsAutomaticOptimizationButFailedOrStalePingDoesNot() {
        val now = 1_000_000L
        val stored = StoredG2RayProfile(
            id = "p", accountId = "a", displayName = "Test", rawUri = profile("ws").rawUri,
            transport = Transport.WS, address = "203.0.113.1", port = 443,
            sni = "demo-443.app.github.dev", hostHeader = "demo-443.app.github.dev", path = "/",
            isDefault = false, createdAt = 1, updatedAt = 1,
            lastDelayMs = 280, lastDelayTestedAt = now, lastDelayNetworkKey = "network-a"
        )
        assertTrue(G2RayViewModel.hasOptimizationReadinessEvidence(null, listOf(stored), now, "network-a"))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(null, listOf(stored.copy(delayFailureCount = 1)), now, "network-a"))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(null, listOf(stored.copy(lastDelayMs = null)), now, "network-a"))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(null, listOf(stored), now + ProfileHealth.DELAY_FRESHNESS_MS + 1, "network-a"))
        assertFalse(G2RayViewModel.hasOptimizationReadinessEvidence(null, listOf(stored), now, "network-b"))
    }
}
