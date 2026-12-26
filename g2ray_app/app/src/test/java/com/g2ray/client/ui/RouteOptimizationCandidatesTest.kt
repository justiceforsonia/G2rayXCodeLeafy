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

    @Test
    fun theScannerStartsWithTheNearestReachableEdges() {
        val found = listOf(candidate("20.85.77.2"), candidate("20.85.77.3"), candidate("20.85.77.4"))
        val edges = G2RayViewModel.edgesOf(listOf(profile("xhttp")), found + candidate("20.85.77.9", "wrong.example"))
        assertEquals(listOf("20.85.77.2", "20.85.77.3", "20.85.77.4"), edges.map { it.address })
        assertEquals(listOf("20.85.77.4", "20.85.77.2"), G2RayViewModel.nearestCandidates(found,
            mapOf("20.85.77.2:443" to 300L, "20.85.77.4:443" to 120L)).map { it.address })
        assertEquals(found, G2RayViewModel.nearestCandidates(found, emptyMap()))
    }

    @Test
    fun theScannerKeepsRoutesCloseToTheBestOneInOrder() {
        fun quick(ms: Long) = XrayDelaySummary(true, ms, ms, 0, 1, 1, null)
        fun checked(ms: Long) = XrayDelaySummary(true, ms, ms, 0, 3, 3, null)
        val failed = XrayDelaySummary(false, null, null, null, 0, 1, "timeout")
        fun route(last: Int) = profile("xhttp", "20.85.77.$last")
        val kept = G2RayViewModel.generatedRoutesToKeep(listOf(
            Triple(route(1), checked(300), false), Triple(route(2), quick(520), true), Triple(route(3), quick(700), true),
            Triple(route(4), quick(280), true), Triple(route(5), failed, true), Triple(route(6), checked(900), true)))
        assertEquals(listOf("20.85.77.4", "20.85.77.2", "20.85.77.6"), kept.map { it.address })
        assertEquals(10, G2RayViewModel.generatedRoutesToKeep((1..20).map { Triple(route(it), quick(300), true) }).size)
        assertTrue(G2RayViewModel.generatedRoutesToKeep(listOf(Triple(route(1), failed, true))).isEmpty())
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
    fun healthyTuningSurvivesSameEdgePingButNotFailuresOrFasterOtherEdges() {
        val current = measured("1", 500).let {
            it.copy(second = it.second.copy(xhttpExtraJson = """{"scMaxEachPostBytes":60000}"""))
        }
        val stock = measured("2", 100).let { it.copy(second = current.second.copy(xhttpExtraJson = null)) }
        val complete = RoutePerformanceSummary(true, 4_000_000, 1_000_000)
        val failed = RoutePerformanceSummary(false, error = "Timed out")
        val routes = listOf(current, stock)
        fun choice(samples: Map<String, RoutePerformanceSummary>, otherEdge: Boolean = false) =
            G2RayViewModel.automaticRouteChoice(
                if (otherEdge) routes + measured("3", 150) else routes,
                "1", Transport.XHTTP, samples, 10_000, "cell"
            )?.id
        assertEquals("1", choice(emptyMap()))
        assertEquals("1", choice(mapOf("1" to complete, "2" to complete)))
        assertEquals("2", choice(mapOf("1" to failed, "2" to complete)))
        assertEquals("2", choice(mapOf("1" to complete.copy(uploadBps = null), "2" to complete)))
        assertEquals("2", choice(mapOf("1" to complete, "2" to complete.copy(downloadBps = 8_000_000))))
        assertEquals("2", choice(mapOf("2" to complete)))
        assertEquals("3", choice(emptyMap(), otherEdge = true))
    }

    @Test
    fun smallGainAndUnconfirmedRoutesDoNotDisplaceTheSelection() {
        val fast = measured("2", 30)
        val routes = listOf(measured("1", 280), measured("3", 260), fast.copy(third = fast.third.copy(totalSamples = 1)))
        assertEquals("1", G2RayViewModel.automaticRouteChoice(
            routes, "1", Transport.XHTTP, emptyMap(), 10_000, "cell"
        )?.id)
    }

    // Measured on 25 December: server in the USA, phone line in Iran. "1" and "2" are
    // American edges, "3" and "4" European ones. These cold tests take about equally long, but over
    // open connections a page took 0.53 s through American and 0.84 s through European edges.
    private val overseas = listOf(measured("1", 960), measured("2", 990), measured("3", 1050), measured("4", 1060))
    private val distances = mapOf("20.85.77.1:443" to 188L, "20.85.77.2:443" to 185L,
        "20.85.77.3:443" to 104L, "20.85.77.4:443" to 118L)

    @Test
    fun theNearestEdgeIsConfirmedAndItsDownloadIsTested() {
        val quick = overseas.map { it.second to it.third }
        val confirmed = G2RayViewModel.optimizationConfirmationCandidates(overseas[0].second, quick, distances)
        assertEquals(listOf("1", "2", "4", "3"), confirmed.map { it.address.substringAfterLast('.') })
        assertTrue(confirmed.size <= 5)
        assertEquals(listOf("1", "3", "2", "4"),
            G2RayViewModel.transferTestOrder(overseas, "1", distances).map { it.first.id })
        assertEquals(listOf("3", "1", "2", "4"),
            G2RayViewModel.transferTestOrder(overseas, null, distances).map { it.first.id })
        assertEquals(listOf("4", "1", "2", "3"),
            G2RayViewModel.transferTestOrder(overseas, "4", emptyMap()).map { it.first.id })
    }

    @Test
    fun theShortestWholeWayWinsUnlessItsDownloadsAreWorse() {
        fun choice(selected: String, samples: Map<String, RoutePerformanceSummary>) = G2RayViewModel.automaticRouteChoice(
            overseas, selected, Transport.XHTTP, samples, 10_000, "cell", distances
        )?.id
        val near = RoutePerformanceSummary(true, 1_200_000, 300_000)
        val slow = RoutePerformanceSummary(true, 400_000, 100_000)
        val failed = RoutePerformanceSummary(false, error = "Timed out")
        assertEquals("3", choice("1", mapOf("1" to failed, "2" to failed, "3" to near)))
        assertEquals("3", choice("1", mapOf("1" to slow, "2" to failed, "3" to near)))
        assertEquals("3", choice("3", mapOf("1" to slow, "2" to slow, "3" to near)))
        assertEquals("1", choice("1", mapOf("1" to near, "3" to failed)))
        assertEquals("1", choice("3", mapOf("1" to near, "2" to near, "3" to near)))
    }

    // Measured on 26 December on the same line. TLS alone took 0.5 to 2.5 s at the American edge.
    @Test
    fun theMeasuredTimeOverOpenConnectionsBeatsTheEstimate() {
        fun route(id: String, delay: Long, p95: Long, warm: Long?) = measured(id, delay).let {
            it.copy(third = it.third.copy(p95Ms = p95, jitterMs = (p95 - delay) / 2, warmMs = warm))
        }
        val near = RoutePerformanceSummary(true, 1_200_000, 300_000)
        val distances = mapOf("20.85.77.1:443" to 235L, "20.85.77.3:443" to 130L)
        fun choice(american: Long?, european: Long?) = G2RayViewModel.automaticRouteChoice(
            listOf(route("1", 1_150, 2_900, american), route("3", 780, 900, european)), "3", Transport.XHTTP,
            mapOf("1" to near, "3" to near), 10_000, "cell", distances
        )?.id
        assertEquals("the estimate is misled", "3", choice(null, null))
        assertEquals("1", choice(250L, 480L))
        assertEquals("a small difference is no reason to switch", "3", choice(470L, 480L))
        fun choiceWith(american: RoutePerformanceSummary) = G2RayViewModel.automaticRouteChoice(
            listOf(route("1", 1_150, 2_900, 240L), route("3", 780, 900, 340L)), "3", Transport.XHTTP,
            mapOf("1" to american, "3" to RoutePerformanceSummary(true, 633_000, 124_500)), 10_000, "cell", distances
        )?.id
        assertEquals("one download says little about a gateway", "1",
            choiceWith(RoutePerformanceSummary(true, 438_000, 63_500)))
        assertEquals("unless it crawls", "3", choiceWith(RoutePerformanceSummary(true, 60_000, 20_000)))
        val order = listOf(route("1", 1_150, 2_900, 250L), route("2", 1_200, 2_900, 280L), route("3", 780, 900, 480L),
            route("4", 700, 800, 410L))
        assertEquals("the quickest routes are tried with a real transfer", listOf("3", "1", "2", "4"),
            G2RayViewModel.transferTestOrder(order, "3", emptyMap()).map { it.first.id })
        assertEquals("the nearest edge does not take the place of the quickest one", listOf("4", "1", "3", "2"),
            G2RayViewModel.transferTestOrder(order, "4", distances).map { it.first.id })
    }

    @Test
    fun aHostNameGetsTheNearestConnectTimeAndUnmeasuredEdgesChangeNothing() {
        assertEquals(188L, G2RayViewModel.edgeMs(overseas[0].second, distances))
        assertEquals(104L, G2RayViewModel.edgeMs(profile("xhttp", "demo-443.app.github.dev"), distances))
        assertNull(G2RayViewModel.edgeMs(overseas[0].second, emptyMap()))
        assertNull("an edge that did not answer earns no credit",
            G2RayViewModel.edgeMs(profile("xhttp", "20.85.77.9"), distances))
    }

    @Test
    fun largeDiscoverySharesBudgetBetweenWsAndXhttp() {
        val existing = listOf(profile("xhttp"), profile("ws"))
        val generated = G2RayViewModel.generateRouteCandidates(existing, (2..25).map { candidate("20.85.77.$it") })
        assertEquals(18, generated.size)
        assertEquals(9, generated.count { it.transport == Transport.XHTTP })
        assertEquals(9, generated.count { it.transport == Transport.WS })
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
        assertEquals(36, automatic.size)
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
    fun aVpnSessionThatJustEndedPermitsAutomaticOptimization() {
        val now = 10_000_000L
        fun evidence(endedAt: Long?) =
            G2RayViewModel.hasOptimizationReadinessEvidence(null, emptyList(), now, "cell", endedAt)
        assertTrue(evidence(now))
        assertTrue(evidence(now - ProfileHealth.DELAY_FRESHNESS_MS))
        assertFalse(evidence(now - ProfileHealth.DELAY_FRESHNESS_MS - 1))
        assertFalse(evidence(now + 1))
        assertFalse(evidence(null))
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
