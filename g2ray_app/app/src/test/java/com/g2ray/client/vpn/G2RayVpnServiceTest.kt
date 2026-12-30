package com.g2ray.client.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.Transport
import com.g2ray.client.network.interruptibleDnsLookup
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class G2RayVpnServiceTest {
    @Test
    fun slowPrimaryDoesNotBlockReadyCompatibleBackup() = runBlocking {
        val primary = liveProfile("primary.example")
        val backup = liveProfile("203.0.113.2")
        val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = withTimeout(2_000) {
            G2RayVpnService.resolveRuntimeProfilesForStartup(listOf(primary, backup), optionalGraceMs = 150) {
                interruptibleDnsLookup {
                    if (it == primary.address) {
                        try { Thread.sleep(10_000) } catch (error: InterruptedException) {
                            interrupted.set(true)
                            throw error
                        }
                    }
                    listOf(it)
                }
            }
        }
        assertEquals(listOf(backup), result)
        assertTrue(interrupted.get())
    }

    @Test
    fun primaryKeepsPriorityWhenItResolvesWithinBackupGrace() = runBlocking {
        val primary = liveProfile("primary.example")
        val backup = liveProfile("203.0.113.2")
        val result = G2RayVpnService.resolveRuntimeProfilesForStartup(listOf(primary, backup), optionalGraceMs = 500) {
            if (it == primary.address) delay(50)
            listOf(it)
        }
        assertEquals(listOf(primary, backup), result)
    }

    @Test
    fun selectedProfileGetsASeparateGraceBeforeAReadyBackupWins() = runBlocking {
        val primary = liveProfile("primary.example")
        val backup = liveProfile("203.0.113.2")
        val result = withTimeout(10_000) { // only against hanging; a busy PC needs longer than usual
            G2RayVpnService.resolveRuntimeProfilesForStartup(
                listOf(primary, backup),
                optionalGraceMs = 50
            ) {
                if (it == primary.address) delay(700)
                listOf(it)
            }
        }
        assertEquals(listOf(primary, backup), result)
    }

    @Test
    fun startupDoesNotWaitForSlowOptionalDnsAndKeepsReadyBackup() = runBlocking {
        val selected = liveProfile("203.0.113.1")
        val slow = liveProfile("slow.example")
        val backup = liveProfile("203.0.113.2")
        var cancelled = false
        val result = withTimeout(1_500) {
            G2RayVpnService.resolveRuntimeProfilesForStartup(
                listOf(selected, slow, backup), optionalGraceMs = 100
            ) {
                if (it == slow.address) {
                    try { delay(10_000) } finally { cancelled = true }
                }
                listOf(it)
            }
        }
        assertEquals(listOf(selected, backup), result)
        assertTrue(cancelled)
    }

    @Test
    fun readySelectedEndpointDoesNotSpendTheSlowOptionalDnsBudget() = runBlocking {
        val selected = liveProfile("203.0.113.1")
        val slow = liveProfile("slow.example")
        G2RayVpnService.selectSeamlessRouteProfiles(selected, emptyList())
        var cancelled = false
        val started = System.nanoTime()
        val result = withTimeout(1_000L) {
            G2RayVpnService.resolveRuntimeProfilesForStartup(listOf(selected, slow), optionalGraceMs = 2_000L) {
                if (it == slow.address) {
                    try { delay(10_000L) } finally { cancelled = true }
                }
                listOf(it)
            }
        }
        assertTrue("Ready primary waited for optional DNS", (System.nanoTime() - started) / 1_000_000 < 1_000L)
        assertEquals(listOf(selected), result)
        assertTrue(cancelled)
    }

    @Test
    fun startupUsesCompatibleBackupWhenPrimaryFailsAndBoundsOtherLookups() = runBlocking {
        val selected = liveProfile("primary.example")
        val backup = liveProfile("203.0.113.2")
        val slow = liveProfile("slow.example")
        val result = withTimeout(1_500) {
            G2RayVpnService.resolveRuntimeProfilesForStartup(
                listOf(selected, backup, slow), optionalGraceMs = 50, fallbackWaitMs = 100
            ) {
                when (it) {
                    selected.address -> throw java.net.UnknownHostException("Primary DNS failed")
                    slow.address -> { delay(10_000); listOf(it) }
                    else -> listOf(it)
                }
            }
        }
        assertEquals(listOf(backup), result)
    }

    @Test
    fun singleProfileStartupBudgetDoesNotResolveOptionalBackups() = runBlocking {
        val selected = liveProfile("203.0.113.1")
        val backup = liveProfile("backup.example")
        val lookups = mutableListOf<String>()
        val result = G2RayVpnService.resolveRuntimeProfilesForStartup(
            profiles = listOf(selected, backup),
            maxProfiles = 1
        ) {
            lookups += it
            listOf(it)
        }

        assertEquals(listOf(selected), result)
        assertEquals(listOf(selected.address), lookups)
    }

    @Test
    fun optionalBlockingLookupIsInterruptedWhenItsGraceExpires() = runBlocking {
        val selected = liveProfile("203.0.113.1")
        val slow = liveProfile("slow.example")
        val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = withTimeout(2_000) {
            G2RayVpnService.resolveRuntimeProfilesForStartup(listOf(selected, slow), optionalGraceMs = 150) {
                interruptibleDnsLookup {
                    if (it == slow.address) {
                        try { Thread.sleep(10_000) } catch (error: InterruptedException) {
                            interrupted.set(true)
                            throw error
                        }
                    }
                    listOf(it)
                }
            }
        }
        assertEquals(listOf(selected), result)
        assertTrue(interrupted.get())
    }

    @Test
    fun allFailedStartupLookupsPreserveThePrimaryError() = runBlocking {
        val primary = liveProfile("primary.example")
        val backup = liveProfile("backup.example")
        val error = runCatching {
            G2RayVpnService.resolveRuntimeProfilesForStartup(listOf(primary, backup), fallbackWaitMs = 100) {
                throw java.net.UnknownHostException(if (it == primary.address) "Primary failed" else "Backup failed")
            }
        }.exceptionOrNull()
        assertTrue(error is java.net.UnknownHostException)
        assertEquals("Primary failed", error?.message)
    }

    @Test
    fun startupDoesNotResolveUnrelatedTemplatesAndDeduplicatesHostLookups() = runBlocking {
        val selected = liveProfile("front.example")
        val sameHost = selected.copy()
        val unrelated = liveProfile("other.example").copy(uuid = "00000000-0000-4000-8000-000000000002")
        val lookups = mutableListOf<String>()
        val result = G2RayVpnService.resolveRuntimeProfilesForStartup(listOf(selected, sameHost, unrelated)) {
            lookups += it
            listOf("203.0.113.1")
        }
        assertEquals(listOf("front.example"), lookups)
        assertEquals(selected.copy(address = "203.0.113.1"), result.first())
        assertTrue(result.none { it.uuid == unrelated.uuid })
    }

    @Test
    fun stoppingStartupCancelsEndpointLookups() = runBlocking {
        var primaryCancelled = false
        var backupCancelled = false
        val job = launch {
            G2RayVpnService.resolveRuntimeProfilesForStartup(
                listOf(liveProfile("primary.example"), liveProfile("backup.example"))
            ) {
                try { delay(10_000); listOf(it) } finally {
                    if (it == "primary.example") primaryCancelled = true else backupCancelled = true
                }
            }
        }
        delay(50)
        job.cancelAndJoin()
        assertTrue(primaryCancelled)
        assertTrue(backupCancelled)
    }

    @Test
    fun legacyTimestampWithoutNetworkProvenanceCannotVerifyAStandbyRoute() {
        val legacy = storedProfile("legacy", "203.0.113.2", 80).copy(
            lastDelayTestedAt = 9_000L,
            lastDelayNetworkKey = null,
            lastDelaySuccessfulSamples = 3,
            lastDelaySampleCount = 3
        )
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(legacy, 10_000L))
    }

    @Test
    fun automaticReconnectHonorsServerWaitWithoutRemovingLocalBackoff() {
        assertEquals(180_000L, G2RayVpnService.reconnectDelayMs(0, 180_000L))
        assertEquals(60_000L, G2RayVpnService.reconnectDelayMs(4, 10_000L))
        assertEquals(5_000L, G2RayVpnService.reconnectDelayMs(0, -1L))
        assertEquals(com.g2ray.client.network.MAX_WAKE_RETRY_DELAY_MS,
            G2RayVpnService.reconnectDelayMs(0, Long.MAX_VALUE))
    }

    @Test
    fun repeatedProbeFailuresEventuallyRecoverEvenWithBackgroundPayload() {
        assertFalse(G2RayVpnService.routeHealthFailureRequiresRecovery(2, false))
        assertTrue(G2RayVpnService.routeHealthFailureRequiresRecovery(3, false))
        assertFalse(G2RayVpnService.routeHealthFailureRequiresRecovery(3, true))
        assertTrue(G2RayVpnService.routeHealthFailureRequiresRecovery(6, true))
    }

    @Test
    fun optionalEndpointDnsFailureDoesNotBreakSelectedRoute() {
        val selected = liveProfile("203.0.113.1")
        val backup = liveProfile("backup.example")
        val workingBackup = liveProfile("203.0.113.2")
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected, backup, workingBackup)) {
            if (it == backup.address) throw java.net.UnknownHostException("DNS unavailable")
            listOf(it)
        }
        assertEquals(listOf(selected, workingBackup), result)
    }

    @Test
    fun selectedEndpointDnsFailureKeepsACompatibleIpBackup() {
        val selected = liveProfile("selected.example")
        val backup = liveProfile("203.0.113.2")
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected, backup)) {
            if (it == selected.address) throw java.net.UnknownHostException("DNS unavailable")
            listOf(it)
        }
        assertEquals(listOf(backup), result)
    }

    @Test
    fun bootstrapDnsAlternativesPreserveTheCompleteTransportTemplate() {
        val selected = liveProfile("front.example").copy(
            xhttpExtraJson = "{\"scMaxEachPostBytes\":60000}",
            finalMaskJson = "{\"tcp\":[]}",
            cipherSuites = "TLS_AES_128_GCM_SHA256"
        )
        val addresses = listOf("203.0.113.1", "203.0.113.2", "203.0.113.3", "203.0.113.4")
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected)) { addresses }
        assertEquals(addresses.take(3).map { selected.copy(address = it) }, result)
    }

    @Test
    fun bootstrapAlternativesDoNotConsumeSlotsReservedForVerifiedBackups() {
        val selected = liveProfile("front.example")
        val backups = listOf(liveProfile("203.0.113.2"), liveProfile("203.0.113.3"))
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected) + backups) {
            if (it == selected.address) listOf("203.0.113.1", "203.0.113.4", "203.0.113.5") else listOf(it)
        }
        assertEquals(listOf("203.0.113.1", "203.0.113.2", "203.0.113.3"), result.map { it.address })
    }

    @Test
    fun bootstrapAddressesAreDeduplicatedBoundedAndHonorSingleRouteMode() {
        val selected = liveProfile("front.example")
        val answers = listOf("", "203.0.113.1", "203.0.113.1", "203.0.113.2", "203.0.113.3", "203.0.113.4")
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected)) { answers }
        assertEquals(listOf("203.0.113.1", "203.0.113.2", "203.0.113.3"), result.map { it.address })
        val single = G2RayVpnService.resolveRuntimeProfiles(listOf(selected), maxProfiles = 1) { answers }
        assertEquals(listOf(selected.copy(address = "203.0.113.1")), single)
    }

    @Test
    fun primaryDnsFailureCannotPromoteAnUnrelatedProfile() {
        val selected = liveProfile("front.example")
        val unrelated = liveProfile("203.0.113.2").copy(uuid = "00000000-0000-4000-8000-000000000002")
        var unrelatedResolved = false
        val error = runCatching {
            G2RayVpnService.resolveRuntimeProfiles(listOf(selected, unrelated)) {
                if (it == selected.address) throw java.net.UnknownHostException("Primary DNS failed")
                unrelatedResolved = true
                listOf(it)
            }
        }.exceptionOrNull()
        assertTrue(error is java.net.UnknownHostException)
        assertEquals("Primary DNS failed", error?.message)
        assertFalse(unrelatedResolved)
    }

    @Test
    fun emptyPrimaryDnsAnswersCanUseACompatibleIpBackup() {
        val selected = liveProfile("front.example")
        val backup = liveProfile("203.0.113.2")
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected, backup)) {
            if (it == selected.address) emptyList() else listOf(it)
        }
        assertEquals(listOf(backup), result)
    }

    @Test(expected = java.net.UnknownHostException::class)
    fun selectedEndpointDnsFailureStillReportsFailure() {
        G2RayVpnService.resolveRuntimeProfiles(listOf(liveProfile("selected.example"))) {
            throw java.net.UnknownHostException("Selected endpoint unavailable")
        }
    }

    @Test
    fun resolvingAnAliasDoesNotDuplicateTheSameLiveEndpoint() {
        val selected = liveProfile("203.0.113.1")
        val result = G2RayVpnService.resolveRuntimeProfiles(listOf(selected, liveProfile("alias.example"))) {
            listOf("203.0.113.1")
        }
        assertEquals(listOf(selected), result)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun backupEndpointResolutionPreservesCancellation() {
        G2RayVpnService.resolveRuntimeProfiles(listOf(liveProfile("203.0.113.1"), liveProfile("backup.example"))) {
            if (it == "backup.example") throw kotlinx.coroutines.CancellationException("VPN stopped")
            listOf(it)
        }
    }

    @Test
    fun routeHealthClassificationSeparatesPacketEngineXrayAndBindingFailures() {
        val fullFailure = RunningRouteResult(
            success = false,
            error = "full path timeout",
            failureScope = RouteFailureScope.PacketEngine
        )
        val xraySuccess = RunningRouteResult(success = true, latencyMs = 80L)
        val xrayFailure = RunningRouteResult(success = false, error = "SOCKS route timeout")

        val packetEngine = G2RayVpnService.classifyVpnRouteHealth(fullFailure, xraySuccess)
        assertEquals(RouteFailureScope.PacketEngine, packetEngine.failureScope)
        assertTrue(packetEngine.error.orEmpty().contains("Xray/Codespaces route is reachable"))

        val xrayRoute = G2RayVpnService.classifyVpnRouteHealth(fullFailure, xrayFailure)
        assertEquals(RouteFailureScope.XrayRoute, xrayRoute.failureScope)
        assertTrue(xrayRoute.error.orEmpty().contains("SOCKS route timeout"))

        val successfulRouteIgnoresStaleBindingFailure = G2RayVpnService.classifyVpnRouteHealth(
            fullPath = RunningRouteResult(success = true),
            xrayRoute = xraySuccess,
            dialerFailure = "selected network bind failed"
        )
        assertTrue(successfulRouteIgnoresStaleBindingFailure.success)
        assertEquals(RouteFailureScope.None, successfulRouteIgnoresStaleBindingFailure.failureScope)

        val binding = G2RayVpnService.classifyVpnRouteHealth(
            fullPath = fullFailure,
            xrayRoute = xrayFailure,
            dialerFailure = "selected network bind failed"
        )
        assertEquals(RouteFailureScope.DialerBinding, binding.failureScope)
        assertEquals("selected network bind failed", binding.error)
    }

    private fun storedProfile(
        id: String,
        address: String,
        delayMs: Long,
        rawUri: String = "vless://$id@$address:443"
    ): StoredG2RayProfile {
        return StoredG2RayProfile(
            id = id,
            accountId = "account",
            displayName = id,
            rawUri = rawUri,
            transport = Transport.XHTTP,
            address = address,
            port = 443,
            sni = "space-443.app.github.dev",
            hostHeader = "space-443.app.github.dev",
            path = "/",
            isDefault = false,
            createdAt = delayMs,
            updatedAt = delayMs,
            lastDelayMs = delayMs,
            lastDelayTestedAt = System.currentTimeMillis(),
            lastDelayNetworkKey = "test-network"
        )
    }

    @Test
    fun startRequestDuringCleanupIsQueued() {
        assertTrue(G2RayVpnService.shouldQueueStartRequest(cleanupActive = true))
        assertFalse(G2RayVpnService.shouldQueueStartRequest(cleanupActive = false))
    }

    @Test
    fun tunnelEndpointResolverRecognizesOnlyValidNumericAddresses() {
        assertTrue(SocketProtector.isNumericAddress("20.125.70.28"))
        assertTrue(SocketProtector.isNumericAddress("2001:db8::1"))
        assertTrue(SocketProtector.isNumericAddress("[2001:db8::1]"))
        assertTrue(SocketProtector.isNumericAddress("::ffff:192.0.2.1"))
        assertFalse(SocketProtector.isNumericAddress("999.125.70.28"))
        assertFalse(SocketProtector.isNumericAddress("codespace-443.app.github.dev"))
        assertFalse(SocketProtector.isNumericAddress("codespace.example:443"))
        assertFalse(SocketProtector.isNumericAddress("192.0.2.1:443"))
        assertFalse(SocketProtector.isNumericAddress("[2001:db8::1]:443"))
        assertFalse(SocketProtector.isNumericAddress("2001:db8:::1"))
        assertFalse(SocketProtector.isNumericAddress("\u0661.2.3.4"))
    }

    @Test
    fun underlyingNetworkSelectionRejectsVpnAndPrefersValidatedPhysicalNetwork() {
        assertEquals(
            Int.MIN_VALUE,
            G2RayVpnService.underlyingNetworkPreferenceScore(
                hasInternet = true,
                isNotVpn = false,
                isValidated = true,
                isNotMetered = true,
                transportScore = 40
            )
        )
        assertTrue(
            G2RayVpnService.underlyingNetworkPreferenceScore(
                hasInternet = true,
                isNotVpn = true,
                isValidated = true,
                isNotMetered = false,
                transportScore = 20
            ) >
                G2RayVpnService.underlyingNetworkPreferenceScore(
                    hasInternet = true,
                    isNotVpn = true,
                    isValidated = false,
                    isNotMetered = true,
                    transportScore = 40
                )
        )
    }

    @Test
    fun underlyingNetworkSnapshotMergePreservesCallbacksAndSkipsLostNetworks() {
        val merged = G2RayVpnService.mergeUnderlyingNetworkCandidates(
            callbackObserved = mapOf(
                "wifi" to "callback-current"
            ),
            callbackLost = setOf("stale-cellular"),
            snapshot = mapOf(
                "wifi" to "older-snapshot",
                "stale-cellular" to "stale-snapshot",
                "ethernet" to "snapshot-current"
            )
        )

        assertEquals("callback-current", merged["wifi"])
        assertEquals("snapshot-current", merged["ethernet"])
        assertFalse(merged.containsKey("stale-cellular"))
    }

    @Test
    fun localSocksConnectionRefusalTriggersImmediateRecovery() {
        assertTrue(
            G2RayVpnService.shouldRecoverImmediatelyForLocalSocksFailure(
                "failed to connect to /127.0.0.1 (port 45277): isConnected failed: ECONNREFUSED"
            )
        )
    }

    @Test
    fun remoteOrGenericFailuresStillRequireTheNormalTwoProbeThreshold() {
        assertFalse(G2RayVpnService.shouldRecoverImmediatelyForLocalSocksFailure("upstream timeout"))
        assertFalse(
            G2RayVpnService.shouldRecoverImmediatelyForLocalSocksFailure(
                "failed to connect to 203.0.113.1:443: ECONNREFUSED"
            )
        )
    }

    @Test
    fun nativeStartupConfirmationIsLimitedToARetryablePacketPathDiagnosis() {
        val packetFailure = RunningRouteResult(false, "packet path unavailable", failureScope = RouteFailureScope.PacketEngine)
        assertTrue(G2RayVpnService.shouldConfirmNativeStartupPacketFailure(ActiveVpnEngine.XrayNative, packetFailure))
        assertFalse(G2RayVpnService.shouldConfirmNativeStartupPacketFailure(ActiveVpnEngine.Hev, packetFailure))
        assertFalse(G2RayVpnService.shouldConfirmNativeStartupPacketFailure(ActiveVpnEngine.XrayNative, packetFailure.copy(retryAllowed = false)))
        assertFalse(G2RayVpnService.shouldConfirmNativeStartupPacketFailure(ActiveVpnEngine.XrayNative, RunningRouteResult(true)))
        listOf(RouteFailureScope.Configuration, RouteFailureScope.DialerBinding, RouteFailureScope.XrayRoute, RouteFailureScope.Unknown).forEach { scope ->
            assertFalse(G2RayVpnService.shouldConfirmNativeStartupPacketFailure(ActiveVpnEngine.XrayNative, packetFailure.copy(failureScope = scope)))
        }
    }

    @Test
    fun transitionFailuresAreConfirmedBeforeDisruptiveRecovery() {
        assertTrue(
            G2RayVpnService.shouldConfirmTransitionRouteFailure(
                RunningRouteResult(false, "upstream timeout")
            )
        )
        assertFalse(
            G2RayVpnService.shouldConfirmTransitionRouteFailure(
                RunningRouteResult(
                    false,
                    "failed to connect to /127.0.0.1:12345: ECONNREFUSED"
                )
            )
        )
        assertFalse(
            G2RayVpnService.shouldConfirmTransitionRouteFailure(
                RunningRouteResult(true)
            )
        )
    }

    @Test
    fun failedHealthChecksUseFastConfirmationsWithoutIncreasingNormalProbeTraffic() {
        assertEquals(
            5_000L,
            G2RayVpnService.routeHealthCheckDelayMs(
                routeSuccess = false,
                trafficIsAdvancing = false,
                routeFailureCount = 1
            )
        )
        assertEquals(
            30_000L,
            G2RayVpnService.routeHealthCheckDelayMs(
                routeSuccess = true,
                trafficIsAdvancing = false,
                routeFailureCount = 0
            )
        )
        assertEquals(
            30_000L,
            G2RayVpnService.routeHealthCheckDelayMs(
                routeSuccess = false,
                trafficIsAdvancing = true,
                routeFailureCount = 1
            )
        )
    }

    @Test
    fun lossNearIdleQuicklyRechecksDespiteTrafficButDoesNotSpeedUpHealthyProbes() {
        assertEquals(5_000L, G2RayVpnService.routeHealthCheckDelayMs(
            routeSuccess = false, trafficIsAdvancing = true, routeFailureCount = 1, idleRouteLoss = true
        ))
        assertEquals(30_000L, G2RayVpnService.routeHealthCheckDelayMs(
            routeSuccess = true, trafficIsAdvancing = true, routeFailureCount = 0, idleRouteLoss = true
        ))
    }

    @Test
    fun lifecycleGuardInvalidatesStaleStartOrRecoveryWork() {
        val guard = TunnelLifecycleGuard()
        val first = guard.begin()

        assertTrue(guard.isCurrent(first))
        guard.invalidate()
        assertFalse(guard.isCurrent(first))

        val second = guard.begin()
        assertTrue(guard.isCurrent(second))
        assertFalse(guard.isCurrent(first))
    }

    @Test
    fun periodicHealthChecksPauseWhileAndroidHasNoUnderlyingNetwork() {
        assertTrue(G2RayVpnService.shouldPauseRouteHealthChecks(waitingForUnderlyingNetwork = true))
        assertFalse(G2RayVpnService.shouldPauseRouteHealthChecks(waitingForUnderlyingNetwork = false))
    }

    @Test
    fun networkReturnRecoversAStoppedCoreInsteadOfSilentlySkippingIt() {
        assertEquals(
            NetworkHandoffAction.RecoverCore,
            G2RayVpnService.networkHandoffAction(
                coroutineActive = true,
                hasVpnInterface = true,
                coreState = TunnelCoreState.Error
            )
        )
        assertEquals(
            NetworkHandoffAction.VerifyRoute,
            G2RayVpnService.networkHandoffAction(
                coroutineActive = true,
                hasVpnInterface = true,
                coreState = TunnelCoreState.Connected
            )
        )
        assertEquals(
            NetworkHandoffAction.Defer,
            G2RayVpnService.networkHandoffAction(
                coroutineActive = true,
                hasVpnInterface = true,
                coreState = TunnelCoreState.Starting
            )
        )
        assertEquals(
            NetworkHandoffAction.Ignore,
            G2RayVpnService.networkHandoffAction(
                coroutineActive = false,
                hasVpnInterface = true,
                coreState = TunnelCoreState.Connected
            )
        )
    }

    @Test
    fun recoveryRetriesOnlyWhenTheUnderlyingNetworkChanged() {
        assertTrue(
            G2RayVpnService.shouldRetryAfterNetworkChange(
                recoveryNetworkGeneration = 4,
                currentNetworkGeneration = 5,
                waitingForUnderlyingNetwork = false
            )
        )
        assertTrue(
            G2RayVpnService.shouldRetryAfterNetworkChange(
                recoveryNetworkGeneration = 5,
                currentNetworkGeneration = 5,
                waitingForUnderlyingNetwork = true
            )
        )
        assertFalse(
            G2RayVpnService.shouldRetryAfterNetworkChange(
                recoveryNetworkGeneration = 5,
                currentNetworkGeneration = 5,
                waitingForUnderlyingNetwork = false
            )
        )
    }

    @Test
    fun repeatedAppResumeDoesNotQueueOverlappingRouteReverification() {
        assertTrue(
            G2RayVpnService.shouldStartRouteReverification(
                routeRecoveryInProgress = false,
                routeRecoveryActive = false,
                routeReverifyActive = false,
                networkHandoffActive = false,
                startActive = false,
                cleanupActive = false
            )
        )
        assertFalse(
            G2RayVpnService.shouldStartRouteReverification(
                routeRecoveryInProgress = false,
                routeRecoveryActive = false,
                routeReverifyActive = true,
                networkHandoffActive = false,
                startActive = false,
                cleanupActive = false
            )
        )
        assertFalse(
            G2RayVpnService.shouldStartRouteReverification(
                routeRecoveryInProgress = true,
                routeRecoveryActive = false,
                routeReverifyActive = false,
                networkHandoffActive = false,
                startActive = false,
                cleanupActive = false
            )
        )
        assertFalse(
            G2RayVpnService.shouldStartRouteReverification(
                routeRecoveryInProgress = false,
                routeRecoveryActive = false,
                routeReverifyActive = false,
                networkHandoffActive = true,
                startActive = false,
                cleanupActive = false
            )
        )
    }

    @Test
    fun startupNetworkChangeRequiresTransitionAwareRouteConfirmation() {
        assertTrue(
            G2RayVpnService.shouldReverifyAfterStartupNetworkChange(
                routeSuccess = true,
                startupNetworkGeneration = 7,
                currentNetworkGeneration = 8
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterStartupNetworkChange(
                routeSuccess = true,
                startupNetworkGeneration = 7,
                currentNetworkGeneration = 7
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterStartupNetworkChange(
                routeSuccess = false,
                startupNetworkGeneration = 7,
                currentNetworkGeneration = 8
            )
        )
    }

    @Test
    fun appResumeRecoversEveryPersistedTunnelStateWithoutStoppingTheStickyService() {
        assertEquals(
            AppResumeAction.VerifyRoute,
            G2RayVpnService.appResumeAction(
                coreState = TunnelCoreState.Connected,
                hasVpnInterface = true,
                hasActiveProfile = true,
                cleanupActive = false
            )
        )
        assertEquals(
            AppResumeAction.KeepAlive,
            G2RayVpnService.appResumeAction(
                coreState = TunnelCoreState.Starting,
                hasVpnInterface = true,
                hasActiveProfile = true,
                cleanupActive = false
            )
        )
        assertEquals(
            AppResumeAction.RecoverCore,
            G2RayVpnService.appResumeAction(
                coreState = TunnelCoreState.Error,
                hasVpnInterface = true,
                hasActiveProfile = true,
                cleanupActive = false
            )
        )
        assertEquals(
            AppResumeAction.RestartTunnel,
            G2RayVpnService.appResumeAction(
                coreState = TunnelCoreState.Disconnected,
                hasVpnInterface = false,
                hasActiveProfile = false,
                cleanupActive = false
            )
        )
        assertEquals(
            AppResumeAction.QueueRestart,
            G2RayVpnService.appResumeAction(
                coreState = TunnelCoreState.Connected,
                hasVpnInterface = true,
                hasActiveProfile = true,
                cleanupActive = true
            )
        )
        assertEquals(
            AppResumeAction.QueueRestart,
            G2RayVpnService.appResumeAction(
                coreState = TunnelCoreState.Stopping,
                hasVpnInterface = true,
                hasActiveProfile = true,
                cleanupActive = false
            )
        )
    }

    @Test
    fun platformChoosesTheBestPhysicalNetworkOnAndroid12AndNewer() {
        assertFalse(G2RayVpnService.shouldUsePlatformBestUnderlyingNetwork(30))
        assertTrue(G2RayVpnService.shouldUsePlatformBestUnderlyingNetwork(31))
        assertTrue(G2RayVpnService.shouldUsePlatformBestUnderlyingNetwork(36))
    }

    @Test
    fun aBackupWhoseDownloadJustFailedIsUsedLast() {
        val now = System.currentTimeMillis()
        val stalled = storedProfile("stalled", "20.0.0.1", 30).copy(
            lastThroughputTestedAt = now, lastThroughputNetworkKey = "test-network",
            lastThroughputError = "download timeout")
        val working = storedProfile("working", "20.0.0.2", 240)
        fun order(rows: List<StoredG2RayProfile>, time: Long = now) = G2RayVpnService.selectAlternativeProfiles(
            rows, "account", "vless://current", 2, networkKey = "test-network", nowMs = time).map { it.id }
        assertEquals(listOf("working", "stalled"), order(listOf(stalled, working)))
        assertEquals(listOf("stalled"), order(listOf(stalled)))
        assertEquals(listOf("stalled", "working"), order(listOf(stalled, working), now + DOWNLOAD_FAILURE_COOLDOWN_MS + 1))
        assertEquals(listOf("stalled", "working"), order(listOf(stalled.copy(lastThroughputNetworkKey = "other"), working)))
    }

    @Test
    fun backupSelectionTriesDifferentEdgeAddressesBeforeTransportVariants() {
        val currentRawUri = "vless://current@20.0.0.9:443"
        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles = listOf(
                storedProfile("current", "20.0.0.9", 1, currentRawUri),
                storedProfile("edge-a-xhttp", "20.0.0.1", 10),
                storedProfile("edge-a-ws-h2", "20.0.0.1", 11),
                storedProfile("edge-a-ws-h1", "20.0.0.1", 12),
                storedProfile("edge-b", "20.0.0.2", 20),
                storedProfile("edge-c", "20.0.0.3", 30)
            ),
            accountId = "account",
            currentRawUri = currentRawUri,
            maxCandidates = 4
        )

        assertEquals(
            listOf("20.0.0.1", "20.0.0.2", "20.0.0.3"),
            selected.take(3).map { it.address }
        )
        assertEquals(4, selected.size)
        assertFalse(selected.any { it.rawUri == currentRawUri })
    }

    @Test
    fun withoutRecentResultsTheLastKnownBestRouteIsTheFirstBackup() {
        val yesterday = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        val far = storedProfile("far", "20.0.0.1", 900).copy(createdAt = 1L, lastDelayTestedAt = yesterday)
        val near = storedProfile("near", "20.0.0.2", 300).copy(createdAt = 2L, lastDelayTestedAt = yesterday)
        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles = listOf(far, near),
            accountId = "account",
            currentRawUri = "vless://current@20.0.0.9:443",
            maxCandidates = 1,
            networkKey = "test-network"
        )

        assertEquals(listOf("near"), selected.map { it.id })
    }

    @Test
    fun preWakeBackupSelectionIsBoundedToOneMeasuredRoute() {
        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles = listOf(
                storedProfile("edge-a", "20.0.0.1", 10),
                storedProfile("edge-b", "20.0.0.2", 20)
            ),
            accountId = "account",
            currentRawUri = "vless://current@20.0.0.9:443",
            maxCandidates = 1
        )

        assertEquals(listOf("20.0.0.1"), selected.map { it.address })
    }

    @Test
    fun liveSessionFailureMovesAStaleFastRouteBehindAnUntriedRoute() {
        val staleFast = storedProfile("stale-fast", "20.0.0.1", 10)
        val untried = storedProfile("untried", "20.0.0.2", 80)

        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles = listOf(staleFast, untried),
            accountId = "account",
            currentRawUri = "vless://current@20.0.0.9:443",
            maxCandidates = 2,
            sessionHealth = mapOf(
                staleFast.rawUri to SessionProfileHealth(
                    consecutiveFailures = 1,
                    observedAtMs = 100L
                )
            )
        )

        assertEquals(listOf("untried", "stale-fast"), selected.map { it.id })
    }

    @Test
    fun liveSessionSuccessOverridesAnOldPersistedFailure() {
        val recovered = storedProfile("recovered", "20.0.0.1", 500).copy(
            lastDelayMs = null,
            lastDelayError = "old timeout",
            delayFailureCount = 4
        )
        val previouslyFast = storedProfile("previously-fast", "20.0.0.2", 20)

        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles = listOf(previouslyFast, recovered),
            accountId = "account",
            currentRawUri = "vless://current@20.0.0.9:443",
            maxCandidates = 2,
            sessionHealth = mapOf(
                recovered.rawUri to SessionProfileHealth(
                    lastAttemptSucceeded = true,
                    lastSuccessLatencyMs = 45L,
                    observedAtMs = 200L
                )
            )
        )

        assertEquals(listOf("recovered", "previously-fast"), selected.map { it.id })
    }

    @Test
    fun backupSelection_penalizesPersistedTailLatencyAndJitter() {
        val stable = storedProfile("stable", "20.0.0.1", 100).copy(
            lastDelayP95Ms = 110L,
            lastDelayJitterMs = 5L
        )
        val unstable = storedProfile("unstable", "20.0.0.2", 100).copy(
            lastDelayP95Ms = 500L,
            lastDelayJitterMs = 100L
        )

        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles = listOf(unstable, stable),
            accountId = "account",
            currentRawUri = "vless://current@20.0.0.9:443",
            maxCandidates = 2,
            networkKey = "test-network"
        )

        assertEquals(listOf("stable", "unstable"), selected.map { it.id })
    }

    @Test
    fun sessionProfileHealthLearnsFailuresAndResetsAfterSuccess() {
        val firstFailure = G2RayVpnService.updatedSessionProfileHealth(
            previous = null,
            success = false,
            latencyMs = null,
            observedAtMs = 100L
        )
        val secondFailure = G2RayVpnService.updatedSessionProfileHealth(
            previous = firstFailure,
            success = false,
            latencyMs = null,
            observedAtMs = 200L
        )
        val recovered = G2RayVpnService.updatedSessionProfileHealth(
            previous = secondFailure,
            success = true,
            latencyMs = 42L,
            observedAtMs = 300L
        )

        assertEquals(2, secondFailure.consecutiveFailures)
        assertEquals(null, secondFailure.lastSuccessLatencyMs)
        assertEquals(0, recovered.consecutiveFailures)
        assertEquals(42L, recovered.lastSuccessLatencyMs)
        assertEquals(300L, recovered.observedAtMs)
    }

    @Test
    fun staleSessionProfileHealthExpiresSoRecoveredRoutesCanBeTriedAgain() {
        val fresh = SessionProfileHealth(consecutiveFailures = 1, observedAtMs = 900L)
        val stale = SessionProfileHealth(consecutiveFailures = 2, observedAtMs = 100L)

        val observations = G2RayVpnService.freshSessionProfileHealth(
            observations = mapOf("fresh" to fresh, "stale" to stale),
            nowMs = 1_000L,
            maxAgeMs = 500L
        )

        assertEquals(mapOf("fresh" to fresh), observations)
    }

    @Test
    fun onlyRealAnswersProveTheRouteStillCarriesResponses() {
        val previous = TrafficBytes(rxBytes = 100L, txBytes = 200L, rxTcpPayloadBytes = 50L)

        assertTrue(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.Hev,
                previous,
                TrafficBytes(rxBytes = 101L, txBytes = 200L, rxTcpPayloadBytes = 51L)
            )
        )
        assertFalse(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.Hev,
                previous,
                TrafficBytes(rxBytes = 100L, txBytes = 201L, rxTcpPayloadBytes = 50L)
            )
        )
        assertTrue(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.XrayNative,
                previous,
                TrafficBytes(rxBytes = 40_000L, txBytes = 200L, rxTcpPayloadBytes = 50L + 32_768L)
            )
        )
        assertFalse(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.XrayNative,
                previous,
                TrafficBytes(rxBytes = 900_000L, txBytes = 200L, rxTcpPayloadBytes = 50L)
            )
        )
        assertTrue(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.XrayNative,
                TrafficBytes(rxBytes = 10_000L, txBytes = 200L),
                TrafficBytes(rxBytes = 18_192L, txBytes = 200L)
            )
        )
        assertFalse(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.XrayNative,
                TrafficBytes(rxBytes = 10_000L, txBytes = 200L),
                TrafficBytes(rxBytes = 18_191L, txBytes = 70_000L)
            )
        )
        assertFalse(
            G2RayVpnService.measuredResponseTrafficAdvanced(
                ActiveVpnEngine.Hev,
                previous,
                null
            )
        )
    }

    @Test
    fun failedReverificationDoesNotRestartAHevTunnelWhoseResponsesResumed() {
        val previous = TrafficBytes(rxBytes = 100L, txBytes = 200L, rxTcpPayloadBytes = 50L)
        val resumed = TrafficBytes(rxBytes = 101L, txBytes = 220L, rxTcpPayloadBytes = 51L)

        assertTrue(
            G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(
                route = RunningRouteResult(
                    success = false,
                    error = "public probe timed out",
                    failureScope = RouteFailureScope.XrayRoute
                ),
                engine = ActiveVpnEngine.Hev,
                previousTraffic = previous,
                currentTraffic = resumed
            )
        )
        assertFalse(
            G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(
                route = RunningRouteResult(
                    success = false,
                    error = "dialer binding failed",
                    failureScope = RouteFailureScope.DialerBinding
                ),
                engine = ActiveVpnEngine.Hev,
                previousTraffic = previous,
                currentTraffic = resumed
            )
        )
        assertFalse(
            G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(
                route = RunningRouteResult(
                    success = false,
                    error = "ECONNREFUSED at 127.0.0.1",
                    failureScope = RouteFailureScope.XrayRoute
                ),
                engine = ActiveVpnEngine.Hev,
                previousTraffic = previous,
                currentTraffic = resumed
            )
        )
    }

    @Test
    fun nativeUidTrafficCannotVerifyAFailedRoute() {
        val failed = RunningRouteResult(false, "public probe failed", failureScope = RouteFailureScope.XrayRoute)
        val before = TrafficBytes(1_000L, 1_000L)
        val directGithubResponse = TrafficBytes(90_000L, 2_000L)
        assertFalse(G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(
            failed, ActiveVpnEngine.XrayNative, before, directGithubResponse
        ))
        assertTrue(G2RayVpnService.shouldAllowRouteActivityGrace(
            failed, ActiveVpnEngine.XrayNative, before, directGithubResponse
        ))
        assertTrue(G2RayVpnService.routeHealthFailureRequiresRecovery(6, true))
    }

    @Test
    fun localSynAckAndAckPacketsCannotProveUpstreamHealth() {
        val previous = TrafficBytes(0L, 0L, rxTcpPayloadBytes = 0L)
        val localSynAck = TrafficBytes(44L, 40L, 1L, 1L, rxTcpPayloadBytes = 0L)
        assertFalse(G2RayVpnService.measuredResponseTrafficAdvanced(ActiveVpnEngine.Hev, previous, localSynAck))
        assertFalse(G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(
            RunningRouteResult(false, "route unavailable", failureScope = RouteFailureScope.XrayRoute),
            ActiveVpnEngine.Hev, previous, localSynAck
        ))
        assertFalse(G2RayVpnService.measuredResponseTrafficAdvanced(
            ActiveVpnEngine.Hev, TrafficBytes(0L, 0L), TrafficBytes(44L, 40L)
        ))
        assertFalse(G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(
            RunningRouteResult(false, "TUN unavailable", failureScope = RouteFailureScope.PacketEngine),
            ActiveVpnEngine.Hev, previous, localSynAck.copy(rxTcpPayloadBytes = 100L)
        ))
    }

    @Test
    fun alternateTransportGetsAReservedSlotEvenWithSixUnmeasuredXhttpIps() {
        val uuid = "00000000-0000-0000-0000-000000000000"
        fun uri(address: String, transport: String) =
            "vless://$uuid@$address:443?encryption=none&security=tls&sni=example.com&host=example.com&type=$transport&path=%2F&mode=packet-up&alpn=h2"
        val profiles = (1..8).map {
            storedProfile("xhttp-$it", "20.0.0.$it", it.toLong(), uri("20.0.0.$it", "xhttp"))
        } + storedProfile("working-ws", "20.0.0.1", 99L, uri("20.0.0.1", "ws"))
        val selected = G2RayVpnService.selectAlternativeProfiles(
            profiles, "account", uri("20.0.0.99", "xhttp"), maxCandidates = 6
        )
        assertEquals(6, selected.size)
        assertEquals("working-ws", selected[1].id)
    }

    @Test
    fun firstTrafficAfterIdleRequestsOnePromptRouteReverification() {
        assertTrue(
            G2RayVpnService.shouldReverifyAfterIdleTraffic(
                engine = ActiveVpnEngine.Hev,
                idleDurationMs = 60_000L,
                rxBps = 0L,
                txBps = 1L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterIdleTraffic(
                engine = ActiveVpnEngine.Hev,
                idleDurationMs = 59_999L,
                rxBps = 0L,
                txBps = 1L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterIdleTraffic(
                engine = ActiveVpnEngine.Hev,
                idleDurationMs = 60_000L,
                rxBps = 0L,
                txBps = 0L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterIdleTraffic(
                engine = ActiveVpnEngine.Hev,
                idleDurationMs = 60_000L,
                rxBps = 0L,
                txBps = 1L,
                timeSinceLastReverifyMs = 29_999L
            )
        )
        assertTrue(
            G2RayVpnService.shouldReverifyAfterIdleTraffic(
                engine = ActiveVpnEngine.XrayNative,
                idleDurationMs = 60_000L,
                rxBps = 1L,
                txBps = 0L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
    }

    @Test
    fun sustainedHevTransmitWithoutResponsesRequestsAProbeButNeverInfersFailureDirectly() {
        assertFalse(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.Hev,
                txBytesSinceLastRx = 32L * 1024L,
                txPacketsSinceLastRx = 0L,
                timeSinceLastRxMs = 5_000L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.Hev,
                txBytesSinceLastRx = 2L * 1024L,
                txPacketsSinceLastRx = 4L,
                timeSinceLastRxMs = 5_000L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
        assertTrue(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.Hev,
                txBytesSinceLastRx = 2L * 1024L,
                txPacketsSinceLastRx = 4L,
                timeSinceLastRxMs = 10_000L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.Hev,
                txBytesSinceLastRx = 32L * 1024L - 1L,
                txPacketsSinceLastRx = 3L,
                timeSinceLastRxMs = 10_000L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.Hev,
                txBytesSinceLastRx = 32L * 1024L,
                txPacketsSinceLastRx = 0L,
                timeSinceLastRxMs = 9_999L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.Hev,
                txBytesSinceLastRx = 32L * 1024L,
                txPacketsSinceLastRx = 0L,
                timeSinceLastRxMs = 10_000L,
                timeSinceLastReverifyMs = 9_999L
            )
        )
        assertFalse(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.XrayNative,
                txBytesSinceLastRx = 32L * 1024L,
                txPacketsSinceLastRx = 20L,
                timeSinceLastRxMs = 10_000L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
        assertTrue(
            G2RayVpnService.shouldProbeSuspectedActiveStall(
                engine = ActiveVpnEngine.XrayNative,
                txBytesSinceLastRx = 64L * 1024L,
                txPacketsSinceLastRx = 0L,
                timeSinceLastRxMs = 10_000L,
                timeSinceLastReverifyMs = 10_000L
            )
        )
    }

    @Test
    fun activeStallRouteFailuresRequireConfirmationExceptForHardLocalFailures() {
        val timeout = RunningRouteResult(
            success = false,
            error = "public probes timed out",
            failureScope = RouteFailureScope.XrayRoute
        )
        assertTrue(
            G2RayVpnService.shouldConfirmActiveStallFailure(
                RouteReverifyReason.ActiveStall,
                timeout
            )
        )
        assertFalse(
            G2RayVpnService.shouldConfirmActiveStallFailure(
                RouteReverifyReason.DeviceWake,
                timeout
            )
        )
        assertFalse(
            G2RayVpnService.shouldConfirmActiveStallFailure(
                RouteReverifyReason.ActiveStall,
                timeout.copy(
                    error = "ECONNREFUSED at 127.0.0.1",
                    failureScope = RouteFailureScope.XrayRoute
                )
            )
        )
        assertFalse(
            G2RayVpnService.shouldConfirmActiveStallFailure(
                RouteReverifyReason.ActiveStall,
                timeout.copy(failureScope = RouteFailureScope.DialerBinding)
            )
        )
    }

    @Test
    fun idleTimeBeforeSendingDoesNotTriggerAnImmediateStallProbeOnEitherEngine() {
        for (engine in listOf(ActiveVpnEngine.Hev, ActiveVpnEngine.XrayNative)) {
            val baseline = TrafficSpeed(rxTcpPayloadBytes = 0L)
            val initial = G2RayVpnService.trafficWindow(engine, null, baseline, 1_000L)
            val sent = baseline.copy(totalTxBytes = 65_536L, txBps = 65_536L)
            val window = requireNotNull(G2RayVpnService.trafficWindow(engine, initial, sent, 50_000L))
            fun probe(at: Long) = G2RayVpnService.shouldProbeTrafficWindow(engine, window, sent, at, 60_000L)
            assertFalse(probe(50_000L))
            assertFalse(probe(59_999L))
            assertTrue(probe(60_000L))
            val reply = sent.copy(totalRxBytes = 120L, rxTcpPayloadBytes = 20L)
            val reset = requireNotNull(G2RayVpnService.trafficWindow(engine, window, reply, 61_000L))
            assertEquals(null, reset.firstUnansweredTxAtMs)
            assertFalse(G2RayVpnService.shouldProbeTrafficWindow(engine, reset, reply, 95_000L, 60_000L))
        }
    }

    @Test
    fun errorRepliesOfADeadServerAreNoAnswersInTheNativeEngine() {
        // Measured: a stopped server went unnoticed for three minutes, because its gateway kept
        // answering with errors and each answer counted as received data.
        val engine = ActiveVpnEngine.XrayNative
        val failed = RunningRouteResult(false, "public probe failed", failureScope = RouteFailureScope.XrayRoute)
        val before = TrafficBytes(1_000L, 1_000L, rxTcpPayloadBytes = 700L)
        val errors = TrafficBytes(400_000L, 60_000L, rxTcpPayloadBytes = 700L)
        // A stopping server still answers a few small requests; that is no working route.
        val sporadic = errors.copy(rxTcpPayloadBytes = 700L + 20_000L)
        assertFalse(G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(failed, engine, before, sporadic))
        val answered = errors.copy(rxTcpPayloadBytes = 700L + 32_768L)
        assertFalse(G2RayVpnService.shouldAllowRouteActivityGrace(failed, engine, before, errors))
        assertFalse(G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(failed, engine, before, errors))
        assertTrue(G2RayVpnService.shouldAllowRouteActivityGrace(failed, engine, before, answered))
        assertTrue(G2RayVpnService.shouldSuppressRouteRecoveryAfterFailedReverification(failed, engine, before, answered))

        val idle = TrafficSpeed(rxTcpPayloadBytes = 700L)
        val start = G2RayVpnService.trafficWindow(engine, null, idle, 0L)
        val page = idle.copy(totalTxBytes = 3_000L, totalRxBytes = 9_000L, txBps = 3_000L, rxBps = 9_000L)
        val window = requireNotNull(G2RayVpnService.trafficWindow(engine, start, page, 1_000L))
        assertFalse(G2RayVpnService.shouldProbeTrafficWindow(engine, window, page, 10_900L, 60_000L))
        assertTrue(G2RayVpnService.shouldProbeTrafficWindow(engine, window, page, 11_000L, 60_000L))
        // An upload that the server takes is alive although no payload returns.
        val accepted = page.copy(totalTxBytes = 900_000L, rxTcpPayloadBytes = 701L)
        val upload = requireNotNull(G2RayVpnService.trafficWindow(engine, window, accepted, 9_000L))
        assertFalse(G2RayVpnService.shouldProbeTrafficWindow(engine, upload, accepted, 60_000L, 60_000L))
        // An older core cannot tell, so only a large silent request is suspicious there.
        val old = page.copy(rxTcpPayloadBytes = null, totalRxBytes = 0L)
        val oldWindow = requireNotNull(G2RayVpnService.trafficWindow(engine,
            G2RayVpnService.trafficWindow(engine, null, TrafficSpeed(), 0L), old, 1_000L))
        assertFalse(G2RayVpnService.shouldProbeTrafficWindow(engine, oldWindow, old, 60_000L, 60_000L))
    }

    @Test
    fun hevAckTrafficOnlyDefersBusyUploadsAndNeverProvesRouteHealth() {
        val engine = ActiveVpnEngine.Hev
        val initial = TrafficSpeed(rxTcpPayloadBytes = 0L)
        var window = G2RayVpnService.trafficWindow(engine, null, initial, 0L)
        for (tick in 1L..31L) {
            val upload = initial.copy(
                rxBps = 120L, txBps = 65_536L, totalTxBytes = tick * 65_536L,
                totalRxBytes = tick * 120L, rxPackets = tick * 2L, txPackets = tick * 45L
            )
            val now = tick * 1_000L
            val current = requireNotNull(G2RayVpnService.trafficWindow(engine, window, upload, now))
            window = current
            assertEquals(tick == 31L,
                G2RayVpnService.shouldProbeTrafficWindow(engine, current, upload, now, 60_000L))
            if (tick == 11L) {
                for (quiet in listOf(upload.copy(rxBps = 0L), upload.copy(txBps = 0L))) {
                    assertTrue(G2RayVpnService.shouldProbeTrafficWindow(engine, current, quiet, now, 60_000L))
                }
            }
        }
    }

    @Test
    fun slowUploadOnAWeakSignalGetsTheSameGraceAsAFastOne() {
        val engine = ActiveVpnEngine.Hev
        val sent = TrafficSpeed(rxTcpPayloadBytes = 0L, rxBps = 60L, txBps = 12_000L, totalTxBytes = 240_000L,
            totalRxBytes = 1_200L, rxPackets = 20L, txPackets = 180L)
        val start = G2RayVpnService.trafficWindow(engine, null, TrafficSpeed(rxTcpPayloadBytes = 0L), 0L)
        val window = requireNotNull(G2RayVpnService.trafficWindow(engine, start, sent, 1_000L))
        assertFalse(G2RayVpnService.shouldProbeTrafficWindow(engine, window, sent, 21_000L, 60_000L))
        assertTrue(G2RayVpnService.shouldProbeTrafficWindow(engine, window, sent, 31_000L, 60_000L))
        assertTrue(G2RayVpnService.shouldProbeTrafficWindow(engine, window, sent.copy(txBps = 100L), 21_000L, 60_000L))
    }

    @Test
    fun unavailableSamplesAndCounterResetsDiscardPreHandoffStallEvidence() {
        for (engine in listOf(ActiveVpnEngine.Hev, ActiveVpnEngine.XrayNative)) {
            val initial = TrafficSpeed(rxTcpPayloadBytes = 0L)
            val start = G2RayVpnService.trafficWindow(engine, null, initial, 0L)
            val sent = initial.copy(totalTxBytes = 131_072L)
            val busy = requireNotNull(G2RayVpnService.trafficWindow(engine, start, sent, 1_000L))
            val gap = G2RayVpnService.trafficWindow(engine, busy, sent.copy(sampleValid = false), 5_000L)
            assertEquals(null, gap)
            val recovered = requireNotNull(G2RayVpnService.trafficWindow(engine, gap, sent, 10_000L))
            assertFalse(G2RayVpnService.shouldProbeTrafficWindow(engine, recovered, sent, 60_000L, 60_000L))
            val restarted = requireNotNull(G2RayVpnService.trafficWindow(engine, busy, initial, 12_000L))
            assertEquals(null, restarted.firstUnansweredTxAtMs)
        }
    }

    @Test
    fun activeStallWindowResetsOnResponsesAndCounterRestarts() {
        val initial = ActiveStallWindow(
            lastRxBytes = 100L,
            lastTxBytes = 100L,
            lastRxPackets = 10L,
            lastTxPackets = 10L,
            txBytesAtLastRxProgress = 100L,
            txPacketsAtLastRxProgress = 10L,
            lastRxProgressAtMs = 1_000L
        )

        val transmitOnly = G2RayVpnService.advanceActiveStallWindow(
            current = initial,
            rxBytes = 100L,
            txBytes = 200L,
            rxPackets = 10L,
            txPackets = 14L,
            nowMs = 2_000L
        )
        assertEquals(100L, transmitOnly.txBytesAtLastRxProgress)
        assertEquals(1_000L, transmitOnly.lastRxProgressAtMs)

        val response = G2RayVpnService.advanceActiveStallWindow(
            current = transmitOnly,
            rxBytes = 101L,
            txBytes = 250L,
            rxPackets = 11L,
            txPackets = 16L,
            nowMs = 3_000L
        )
        assertEquals(250L, response.txBytesAtLastRxProgress)
        assertEquals(16L, response.txPacketsAtLastRxProgress)
        assertEquals(3_000L, response.lastRxProgressAtMs)

        val countersRestarted = G2RayVpnService.advanceActiveStallWindow(
            current = response,
            rxBytes = 0L,
            txBytes = 0L,
            rxPackets = 0L,
            txPackets = 0L,
            nowMs = 4_000L
        )
        assertEquals(0L, countersRestarted.txBytesAtLastRxProgress)
        assertEquals(4_000L, countersRestarted.lastRxProgressAtMs)
    }

    @Test
    fun screenWakeAfterIdleRequestsRouteReverificationOnlyForAVerifiedTunnel() {
        assertTrue(
            G2RayVpnService.shouldReverifyAfterDeviceWake(
                tunnelState = com.g2ray.client.model.TunnelState.Connected,
                tunnelVerified = true,
                screenIdleDurationMs = 60_000L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterDeviceWake(
                tunnelState = com.g2ray.client.model.TunnelState.Connected,
                tunnelVerified = false,
                screenIdleDurationMs = 60_000L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterDeviceWake(
                tunnelState = com.g2ray.client.model.TunnelState.Connected,
                tunnelVerified = true,
                screenIdleDurationMs = 59_999L,
                timeSinceLastReverifyMs = 30_000L
            )
        )
        assertFalse(
            G2RayVpnService.shouldReverifyAfterDeviceWake(
                tunnelState = com.g2ray.client.model.TunnelState.Connected,
                tunnelVerified = true,
                screenIdleDurationMs = 60_000L,
                timeSinceLastReverifyMs = 29_999L
            )
        )
    }

    @Test
    fun stoppedHevRuntimeIsDetectedWithoutMisclassifyingNativeOrInactiveEngines() {
        assertTrue(
            G2RayVpnService.packetEngineRuntimeStopped(
                engine = ActiveVpnEngine.Hev,
                packetEngineExpected = true,
                nativeRuntimeRunning = false
            )
        )
        assertFalse(
            G2RayVpnService.packetEngineRuntimeStopped(
                engine = ActiveVpnEngine.Hev,
                packetEngineExpected = true,
                nativeRuntimeRunning = true
            )
        )
        assertFalse(
            G2RayVpnService.packetEngineRuntimeStopped(
                engine = ActiveVpnEngine.Hev,
                packetEngineExpected = false,
                nativeRuntimeRunning = false
            )
        )
        assertFalse(
            G2RayVpnService.packetEngineRuntimeStopped(
                engine = ActiveVpnEngine.XrayNative,
                packetEngineExpected = true,
                nativeRuntimeRunning = false
            )
        )
    }

    @Test
    fun seamlessRoutePoolKeepsSelectedRouteAndOnlyCompatibleDistinctBackups() {
        val selected = liveProfile("20.0.0.1", mode = "packet-up")
        val compatibleFast = liveProfile("20.0.0.2", mode = "packet-up")
        val compatibleSecond = liveProfile("20.0.0.3", mode = "packet-up")
        val duplicateAddress = liveProfile("20.0.0.2", mode = "packet-up")
        val wrongMode = liveProfile("20.0.0.4", mode = "stream-up")
        val wrongCodespace = liveProfile("20.0.0.5", mode = "packet-up").copy(
            uuid = "11111111-1111-4111-8111-111111111111"
        )

        val selectedRoutes = G2RayVpnService.selectSeamlessRouteProfiles(
            selected = selected,
            rankedCandidates = listOf(
                compatibleFast,
                duplicateAddress,
                wrongMode,
                wrongCodespace,
                compatibleSecond
            ),
            maxProfiles = 3
        )

        assertEquals(
            listOf("20.0.0.1", "20.0.0.2", "20.0.0.3"),
            selectedRoutes.map { it.address }
        )
    }

    @Test
    fun seamlessRoutePoolCanBeBoundedToTheSelectedRouteOnly() {
        val selected = liveProfile("20.0.0.1")
        val selectedRoutes = G2RayVpnService.selectSeamlessRouteProfiles(
            selected = selected,
            rankedCandidates = listOf(liveProfile("20.0.0.2")),
            maxProfiles = 1
        )

        assertEquals(listOf("20.0.0.1"), selectedRoutes.map { it.address })
    }

    @Test
    fun seamlessRoutePoolOnlyTrustsFreshSuccessfulPersistedMeasurements() {
        val now = 10_000L
        val fresh = storedProfile("fresh", "20.0.0.1", 80).copy(
            lastDelayTestedAt = 9_000L, lastDelaySuccessfulSamples = 3, lastDelaySampleCount = 3
        )
        val stale = fresh.copy(id = "stale", lastDelayTestedAt = 1_000L)
        val future = fresh.copy(id = "future", lastDelayTestedAt = 11_000L)
        val failing = fresh.copy(id = "failing", delayFailureCount = 1)

        assertTrue(G2RayVpnService.persistedRouteMeasurementFresh(fresh, now, maxAgeMs = 2_000L, networkKey = "test-network"))
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(stale, now, maxAgeMs = 2_000L, networkKey = "test-network"))
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(future, now, maxAgeMs = 2_000L, networkKey = "test-network"))
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(failing, now, maxAgeMs = 2_000L, networkKey = "test-network"))
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(
            fresh.copy(lastDelaySuccessfulSamples = 1, lastDelaySampleCount = 3), now, networkKey = "test-network"
        ))
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(
            fresh.copy(lastDelaySuccessfulSamples = 1, lastDelaySampleCount = 1), now, networkKey = "test-network"
        ))
    }

    @Test
    fun liveRoutePoolExploresUnmeasuredPublicIpsWithoutTrustingKnownFailures() {
        val now = 10_000L
        val selected = liveProfile("20.0.0.1")
        val measured = liveProfile("20.0.0.2")
        val unmeasured = liveProfile("20.0.0.3")
        val failed = liveProfile("20.0.0.4")
        val hostname = liveProfile("edge.example")
        val measuredStored = storedProfile("measured", measured.address, 80, measured.rawUri).copy(
            lastDelayTestedAt = now - 100L,
            lastDelaySuccessfulSamples = 2,
            lastDelaySampleCount = 2,
            lastDelayNetworkKey = "test-network"
        )
        val unmeasuredStored = storedProfile("unmeasured", unmeasured.address, 0, unmeasured.rawUri)
        val failedStored = storedProfile("failed", failed.address, 20, failed.rawUri).copy(
            delayFailureCount = 1, lastDelayTestedAt = now, lastDelayNetworkKey = "test-network"
        )
        val hostnameStored = storedProfile("hostname", hostname.address, 10, hostname.rawUri)

        val selectedRoutes = G2RayVpnService.selectLiveRouteProfiles(
            selected = selected,
            candidates = listOf(
                unmeasuredStored to unmeasured,
                failedStored to failed,
                measuredStored to measured,
                hostnameStored to hostname
            ),
            sessionHealth = emptyMap(),
            nowMs = now,
            networkKey = "test-network",
            maxProfiles = 3
        )

        assertEquals(
            listOf(selected.address, measured.address, unmeasured.address),
            selectedRoutes.map { it.address }
        )
        assertFalse(selectedRoutes.any { it.address == failed.address })
    }

    @Test
    fun peerControlSlotUsesOnlyEligibleSavedAddressesAndKeepsPrimaryOrdering() {
        val selected = liveProfile("20.0.0.1")
        val candidates = listOf("20.0.0.2", "20.0.0.3", "20.0.0.4").map {
            val parsed = liveProfile(it)
            storedProfile(it, it, 0, parsed.rawUri) to parsed
        }
        fun pool(control: String?, peers: List<Pair<StoredG2RayProfile, G2RayProfile>> = candidates) =
            G2RayVpnService.selectLiveRouteProfiles(selected, peers, emptyMap(), 999L, "lte",
                peerControlAddress = control).map { it.address }
        assertEquals(listOf("20.0.0.1", "20.0.0.2", "20.0.0.3"), pool(null))
        assertEquals(listOf("20.0.0.1", "20.0.0.4", "20.0.0.2"), pool("20.0.0.4"))
        assertEquals(pool(null), pool("20.0.0.5"))
        val (stored, peer) = candidates.last()
        assertEquals(pool(null), pool(peer.address, candidates.dropLast(1) + (stored.copy(
            lastThroughputTestedAt = 999L, lastThroughputNetworkKey = "lte", lastThroughputError = "timeout"
        ) to peer)))
        assertEquals(pool(null), pool(peer.address, candidates.dropLast(1) + (stored to peer.copy(path = "/other"))))
    }

    @Test
    fun livePoolDoesNotUseAnOptionalEdgeWithARecentDownloadFailure() {
        val now = 100_000_000L
        val selected = liveProfile("20.0.0.1")
        val backup = liveProfile("20.0.0.2")
        val failed = storedProfile("backup", backup.address, 80, backup.rawUri).copy(
            lastDelayTestedAt = now, lastDelayNetworkKey = "lte",
            lastDelaySuccessfulSamples = 2, lastDelaySampleCount = 2,
            lastThroughputTestedAt = now, lastThroughputNetworkKey = "lte",
            lastThroughputError = "Download timeout"
        )
        val sample = G2RayVpnService.updatedSessionProfileHealth(null, true, 80L, now)
        val sessions = mapOf(backup.rawUri to sample)
        assertEquals(listOf(selected), G2RayVpnService.selectLiveRouteProfiles(
            selected, listOf(failed to backup), sessions, now, "lte"
        ))
        for (reconsidered in listOf(
            failed.copy(lastThroughputTestedAt = now - 15 * 60 * 1_000L - 1),
            failed.copy(lastThroughputNetworkKey = "wifi"),
            failed.copy(lastDownloadBps = 300_000L, lastThroughputError = "Upload timeout")
        )) {
            assertEquals(listOf(selected, backup), G2RayVpnService.selectLiveRouteProfiles(
                selected, listOf(reconsidered to backup), sessions, now, "lte"
            ))
        }
        assertEquals(listOf(backup), G2RayVpnService.selectLiveRouteProfiles(
            backup, listOf(failed to backup), sessions, now, "lte"
        ))
    }

    @Test
    fun liveRoutePoolKeepsAnUnmeasuredDomainFallbackForBlockedIpPaths() {
        assertTrue(G2RayVpnService.isExplorableLiveEndpoint("edge.example"))
        assertFalse(G2RayVpnService.isExplorableLiveEndpoint("2001:db8::1"))
        assertFalse(G2RayVpnService.isExplorableLiveEndpoint("192.168.1.1"))

        val selected = liveProfile("20.0.0.1")
        val hostname = liveProfile("edge.example")
        val failed = liveProfile("20.0.0.4")
        val hostnameStored = storedProfile("hostname", hostname.address, 10, hostname.rawUri)
        val failedStored = storedProfile("failed", failed.address, 20, failed.rawUri).copy(
            delayFailureCount = 1, lastDelayTestedAt = 10_000L, lastDelayNetworkKey = "test-network"
        )

        val selectedRoutes = G2RayVpnService.selectLiveRouteProfiles(
            selected = selected,
            candidates = listOf(failedStored to failed, hostnameStored to hostname),
            sessionHealth = emptyMap(),
            nowMs = 10_000L,
            networkKey = "test-network",
            maxProfiles = 3
        )

        assertEquals(listOf(selected.address, hostname.address), selectedRoutes.map { it.address })
    }

    @Test
    fun liveRouteExplorationDoesNotCarryFailuresAcrossNetworksOrExpiry() {
        val now = 100_000_000L
        val selected = liveProfile("20.0.0.1")
        val backup = liveProfile("20.0.0.2")
        val failed = storedProfile("failed", backup.address, 0, backup.rawUri).copy(
            lastDelayTestedAt = now - 10L, lastDelayNetworkKey = "wifi",
            lastDelayError = "timeout", delayFailureCount = 2
        )
        for (candidate in listOf(
            failed,
            failed.copy(lastDelayNetworkKey = "lte", lastDelayTestedAt = now - 6 * 60 * 60 * 1_000L - 1),
            failed.copy(lastDelayNetworkKey = null)
        )) {
            assertEquals(listOf(selected, backup), G2RayVpnService.selectLiveRouteProfiles(
                selected, listOf(candidate to backup), emptyMap(), now, "lte"
            ))
        }
        assertEquals(listOf(selected), G2RayVpnService.selectLiveRouteProfiles(
            selected, listOf(failed.copy(lastDelayNetworkKey = "lte") to backup), emptyMap(), now, "lte"
        ))
    }

    @Test
    fun sessionFailureOverridesAnEarlierSuccessfulPersistedMeasurement() {
        val now = 10_000L
        val selected = liveProfile("20.0.0.1")
        val backup = liveProfile("20.0.0.2")
        val stored = storedProfile("backup", backup.address, 80, backup.rawUri).copy(
            lastDelayTestedAt = now - 100L, lastDelayNetworkKey = "test-network",
            lastDelaySuccessfulSamples = 2, lastDelaySampleCount = 2
        )
        val failures = mapOf(stored.rawUri to G2RayVpnService.updatedSessionProfileHealth(null, false, null, now))
        assertEquals(listOf(selected), G2RayVpnService.selectLiveRouteProfiles(
            selected, listOf(stored to backup), failures, now, "test-network"
        ))
    }

    @Test
    fun otherNetworkHistoryCannotQualifyOrOutrankAMeasuredCurrentNetworkRoute() {
        val now = 10_000L
        val oldFast = storedProfile("old-fast", "203.0.113.1", 10).copy(lastDelayTestedAt = now, lastDelayNetworkKey = "old-network")
        val current = storedProfile("current", "203.0.113.2", 200).copy(lastDelayTestedAt = now)
        val chosen = G2RayVpnService.selectAlternativeProfiles(
            listOf(oldFast, current), "account", "vless://selected", maxCandidates = 2,
            networkKey = "test-network", nowMs = now
        )
        assertEquals(listOf("current", "old-fast"), chosen.map { it.id })
        assertEquals(Long.MAX_VALUE, G2RayVpnService.persistedRouteScore(oldFast, "test-network", now))
        assertEquals(Long.MAX_VALUE, G2RayVpnService.persistedRouteScore(current.copy(lastDelayTestedAt = now + 1L), "test-network", now))
        assertFalse(G2RayVpnService.persistedRouteMeasurementFresh(
            oldFast.copy(lastDelaySuccessfulSamples = 3, lastDelaySampleCount = 3), now, networkKey = "test-network"
        ))
    }

    @Test
    fun aBackupThatLostRequestsComesAfterAnEquallyFastOneWithoutLosses() {
        val now = 10_000L
        val (lossy, steady) = listOf("lossy" to 3, "steady" to 5).map { (id, answered) ->
            storedProfile(id, "203.0.113.$answered", if (id == "lossy") 190 else 200).copy(
                lastDelayTestedAt = now, lastDelaySuccessfulSamples = answered, lastDelaySampleCount = 5
            )
        }
        val chosen = G2RayVpnService.selectAlternativeProfiles(
            listOf(lossy, steady), "account", "vless://selected", maxCandidates = 2,
            networkKey = "test-network", nowMs = now
        )
        assertEquals(listOf("steady", "lossy"), chosen.map { it.id })
    }

    private fun liveProfile(address: String, mode: String = "packet-up"): G2RayProfile {
        return G2RayProfile(
            rawUri = "vless://00000000-0000-4000-8000-000000000000@$address:443",
            name = address,
            uuid = "00000000-0000-4000-8000-000000000000",
            address = address,
            port = 443,
            security = "tls",
            sni = "space-443.app.github.dev",
            hostHeader = "space-443.app.github.dev",
            alpn = listOf("h2"),
            fingerprint = "chrome",
            transport = Transport.XHTTP,
            path = "/",
            mode = mode,
            allowInsecure = false
        )
    }
}
