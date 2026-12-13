package com.g2ray.client.vpn

import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.G2RayAccount
import com.g2ray.client.model.G2RayApiKey
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.Transport
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceOutcome
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.GitHubCodespacesApiService
import com.g2ray.client.network.GitHubStartProvenance
import com.g2ray.client.network.confirmsRunningSession
import com.g2ray.client.parser.VlessUriParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Headers.Companion.headersOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class StandbyBackupCyclingTest {
    @Test
    fun retiringTrafficGetsQuietWindowWithoutHoldingNewConnections() = runTest {
        var time = 0L
        suspend fun drain(bytes: () -> Long?, current: () -> Boolean = { true }) =
            StandbyBackupHandoff.drainRetiringRoute(bytes, current, { time }, { time += it })
        assertEquals(0L, drain({ null }))
        assertEquals(0L, drain({ error("cancelled") }, { false }))
        assertEquals(1500L, drain({ 7 }))
        time = 0L
        assertEquals(3500L, drain({ minOf(time, 2000L) }))
        time = 0L
        assertEquals(8000L, drain({ time }))
        time = 0L
        assertEquals(500L, drain({ time }, { time < 500L }))
        time = 0L
        assertEquals(500L, drain({ 1000L - time }))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun hungStopLeavesTimeForStrictConfirmationWithoutReplayingEitherPost() = runTest {
        var sends = 0
        val stopped = GitHubCodespaceResponse("peer", "Shutdown", pending_operation = false)
        val backup = StandbyBackupShutdownCoordinator.stopAndConfirm("peer", BackupStopCallbacks(
            stopBackup = { sends++; awaitCancellation() },
            readStatus = { stopped },
            nowMs = { testScheduler.currentTime }, delayMs = { delay(it) }
        ))
        assertTrue(backup)
        assertEquals(1, sends)
        assertEquals(15_000L, testScheduler.currentTime)

        val result = PrimaryCodespaceResetCoordinator.resetPrimary("peer", PrimaryResetCallbacks(
            stopPrimary = { sends++; awaitCancellation() },
            readStatus = { stopped },
            wakePrimary = { GitHubCodespaceOutcome.Ready(stopped.copy(state = "Available")) },
            waitEndpointReady = { true }, isStillCurrent = { true },
            nowMs = { testScheduler.currentTime }, delayMs = { delay(it) }
        ))
        assertTrue(result is PrimaryResetOutcome.Ready)
        assertEquals(2, sends)
        assertEquals(30_000L, testScheduler.currentTime)
    }


    private fun sampleProfile(
        transport: Transport = Transport.XHTTP,
        path: String = "/xhttp-path",
        host: String = "cs-backup-443.app.github.dev",
        address: String = host,
        port: Int = if (transport == Transport.XHTTP) 443 else 8443
    ): G2RayProfile {
        val typeQuery = if (transport == Transport.XHTTP) {
            "type=xhttp&mode=packet-up&alpn=h2"
        } else {
            "type=ws"
        }
        val rawUri = "vless://11111111-1111-1111-1111-111111111111@$address:$port?" +
            "encryption=none&security=tls&sni=$host&host=$host&$typeQuery&path=$path#test"
        return VlessUriParser.parse(rawUri).getOrThrow()
    }

    private fun samplePrimaryProfile(): G2RayProfile =
        sampleProfile(host = "cs-primary-443.app.github.dev", address = "203.0.113.2", port = 443)

    private fun samplePrimaryCandidate() = StandbyBackupCandidate(
        accountId = "acc-primary",
        codespaceName = "cs-primary",
        displayName = "Primary",
        profile = samplePrimaryProfile(),
        githubToken = "fixture-primary"
    )

    private fun sampleCandidate(): Pair<StandbyBackupCandidate, Pair<G2RayAccount, StoredG2RayProfile>> {
        val account = G2RayAccount(
            id = "backup-acc",
            displayName = "Backup CS",
            workerBaseUrl = "https://worker.example.com",
            codespaceName = "cs-backup",
            isDefault = false,
            createdAt = 1L,
            updatedAt = 1L
        )
        val profile = sampleProfile(host = "cs-backup-443.app.github.dev", address = "203.0.113.3", port = 443)
        val stored = StoredG2RayProfile(
            id = "prof-backup",
            accountId = "backup-acc",
            displayName = "Backup XHTTP",
            rawUri = profile.rawUri,
            transport = Transport.XHTTP,
            address = profile.address,
            port = profile.port,
            sni = profile.sni.orEmpty(),
            hostHeader = profile.hostHeader.orEmpty(),
            path = profile.path,
            isDefault = true,
            createdAt = 1L,
            updatedAt = 1L
        )
        val candidate = StandbyBackupCandidate(
            accountId = account.id,
            codespaceName = "cs-backup",
            displayName = account.displayName,
            profile = profile,
            githubToken = "ghp_backup_token"
        )
        return candidate to (account to stored)
    }

    @Test
    fun idleTimerEntersStandbyPrewarmWindowAndResetsForFreshCycle() {
        val timer = CodespaceIdleWakeTimer()
        val target = IdleWakeTarget(1L, "acc-1", "cs-primary")
        val wallMs = 1_893_456_000_000L
        val elapsedMs = 10_000L
        val initial = GitHubCodespaceResponse(
            name = "cs-primary",
            state = "Available",
            pending_operation = false,
            last_used_at = "2030-01-01T00:00:00Z",
            idle_timeout_minutes = 89
        )
        timer.observe(target, initial, wallMs, elapsedMs)
        val dueMs = elapsedMs + 89 * 60_000L

        assertFalse(timer.isInStandbyPrewarmWindow(target, dueMs - 3 * 60_000L - 1L))
        assertTrue(timer.isInStandbyPrewarmWindow(target, dueMs - 3 * 60_000L))
        assertTrue(timer.isInStandbyPrewarmWindow(target, dueMs + 60_000L))
        assertFalse(timer.isInStandbyPrewarmWindow(target, dueMs + 60_000L + 1L))

        val resetAtElapsed = dueMs - 60_000L
        val resetAtWall = wallMs + (resetAtElapsed - elapsedMs)
        timer.resetForFreshCycle(
            target,
            GitHubCodespaceResponse(
                name = "cs-primary",
                state = "Available",
                pending_operation = false,
                last_used_at = null,
                idle_timeout_minutes = 89
            ),
            resetAtWall,
            resetAtElapsed
        )
        assertFalse(timer.isInStandbyPrewarmWindow(target, resetAtElapsed + 60_000L))
        val nextDue = resetAtElapsed + 89 * 60_000L
        assertTrue(timer.isInStandbyPrewarmWindow(target, nextDue - 2 * 60_000L))
    }

    @Test
    fun endpointReadinessMatchesXhttp261031AndWsExpectations() {
        val xhttpProfile = sampleProfile(transport = Transport.XHTTP, path = "/xhttp-secret")
        val xhttpReq = StandbyBackupHandoff.buildEndpointReadinessRequest(xhttpProfile)
        assertTrue(xhttpReq.startsWith("OPTIONS /xhttp-secret HTTP/1.1\r\n"))
        assertTrue(xhttpReq.contains("Access-Control-Request-Method: POST\r\n"))

        assertTrue(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.XHTTP, 200))
        assertFalse(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.XHTTP, 404))
        assertFalse(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.XHTTP, 405))
        assertFalse(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.XHTTP, 502))

        val wsProfile = sampleProfile(transport = Transport.WS, path = "/ws-path")
        val wsReq = StandbyBackupHandoff.buildEndpointReadinessRequest(wsProfile)
        assertTrue(wsReq.startsWith("HEAD /ws-path HTTP/1.1\r\n"))
        assertTrue(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.WS, 200))
        assertTrue(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.WS, 400))
        assertTrue(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.WS, 426))
        assertFalse(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.WS, 404))
        assertFalse(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.WS, 403))
        assertFalse(StandbyBackupHandoff.isEndpointHttpStatusReady(Transport.WS, 502))
        assertTrue(StandbyBackupHandoff.acceptsStatusLine(Transport.XHTTP, "HTTP/1.1 200 OK"))
        assertFalse(StandbyBackupHandoff.acceptsStatusLine(Transport.XHTTP, "error 200"))
        assertFalse(StandbyBackupHandoff.acceptsStatusLine(Transport.WS, "HTTP/1.1 404 Not Found"))
        assertTrue(runCatching {
            StandbyBackupHandoff.buildEndpointReadinessRequest(wsProfile.copy(path = "/x\r\nOther: y"))
        }.isFailure)
    }

    @Test
    fun staleAccountSelectionDoesNotAuthorizeLifecycleChanges() {
        assertNull(StandbyBackupHandoff.resolvePeerAccountId("a", null, "b", "c"))
        assertNull(StandbyBackupHandoff.resolvePeerAccountId("b", "Backup", "c", "a"))
    }

    @Test
    fun cancelledResetNeverStopsTheActiveBackup() = runBlocking {
        val backup = sampleCandidate().first
        var stops = 0
        val result = runCatching {
            StandbyBackupHandoff.execute(samplePrimaryProfile(), backup, StandbyHandoffCallbacks(
                onStatus = { _, _ -> },
                prepareBackup = { BackupPreparationOutcome.Ready(BackupOrigin.STARTED_BY_HANDOFF) },
                hotSwapToBackup = { _, _ -> true },
                hotSwapToPrimary = { _, _ -> error("No handback") },
                resetPrimary = { throw CancellationException("network changed") },
                stopBackupCodespace = { stops++; true },
                isStillDesired = { true }
            ))
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(0, stops)
    }

    @Test
    fun ambiguousStopPollsWithoutSendingAnotherStop() = runBlocking {
        var clock = 0L
        var stops = 0
        assertFalse(StandbyBackupShutdownCoordinator.stopAndConfirm("cs-backup", BackupStopCallbacks(
            stopBackup = { stops++; false },
            readStatus = { GitHubCodespaceResponse(name = "cs-backup", state = "Available", pending_operation = false) },
            nowMs = { clock }, delayMs = { clock += it }
        )))
        assertEquals(1, stops)
        stops = 0
        val failed = PrimaryCodespaceResetCoordinator.resetPrimary("cs-primary", PrimaryResetCallbacks(
            stopPrimary = { stops++; false },
            readStatus = { GitHubCodespaceResponse(name = "cs-primary", state = "Available", pending_operation = false) },
            wakePrimary = { error("No confirmed shutdown") },
            waitEndpointReady = { error("No confirmed shutdown") },
            isStillCurrent = { true }, nowMs = { clock }, delayMs = { clock += it }
        ))
        assertTrue(failed is PrimaryResetOutcome.Failed)
        assertEquals(1, stops)
    }

    @Test
    fun strictStartRequiresStoppedEvidenceAndNeverClaimsAnUnrelatedState() = runBlocking {
        for (pending in listOf(null, false)) {
            var clock = 0L
            var starts = 0
            val api = object : GitHubCodespacesApiService {
                override suspend fun getCodespace(codespaceName: String, authorization: String) =
                    Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Shutdown", pending_operation = pending))
                override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    starts++
                    return Response.success(GitHubCodespaceResponse(name = codespaceName, state = "ShuttingDown"))
                }
            }
            val outcome = GitHubCodespaceCoordinator(api, nowMs = { clock }, sleep = { clock += it })
                .ensureAvailable("cs-backup", "fixture", requireExactIdentity = true, maxAttempts = 2)
            assertEquals(if (pending == false) 1 else 0, starts)
            assertFalse(outcome.startProvenance == GitHubStartProvenance.START_SENT_ACKNOWLEDGED)
        }
    }

    @Test
    fun stopDeadlineRejectsALateConfirmationEvenIfTheServerEventuallyStopped() = runBlocking {
        var clock = 0L
        val result = PrimaryCodespaceResetCoordinator.resetPrimary("cs-primary", PrimaryResetCallbacks(
            stopPrimary = { true },
            readStatus = {
                clock += PrimaryCodespaceResetCoordinator.STOP_CONFIRM_TIMEOUT_MS + 1
                GitHubCodespaceResponse(name = "cs-primary", state = "Shutdown", pending_operation = false)
            },
            wakePrimary = { error("Stale confirmation must not authorize start") },
            waitEndpointReady = { error("Stale confirmation must not authorize handback") },
            isStillCurrent = { true }, nowMs = { clock }, delayMs = { clock += it }
        ))
        assertEquals(PrimaryResetFailureStage.SHUTDOWN_NOT_CONFIRMED, (result as PrimaryResetOutcome.Failed).stage)
    }

    @Test
    fun ambiguousStartOutcomeNeverStopsBackup() = runBlocking {
        val (candidate, _) = sampleCandidate()
        var stopCalls = 0
        val statuses = mutableListOf<String>()
        val result = StandbyBackupHandoff.execute(
            primaryProfile = samplePrimaryProfile(),
            backup = candidate,
            callbacks = StandbyHandoffCallbacks(
                onStatus = { _, msg -> statuses.add(msg) },
                prepareBackup = { BackupPreparationOutcome.FailedWithUnknownStartOutcome("HTTP 502") },
                hotSwapToBackup = { _, _ -> true },
                hotSwapToPrimary = { _, _ -> true },
                resetPrimary = { PrimaryResetOutcome.Ready(GitHubCodespaceResponse(name = "cs-primary", state = "Available")) },
                stopBackupCodespace = {
                    stopCalls++
                    true
                },
                isStillDesired = { true }
            )
        )
        assertFalse(result)
        assertEquals(0, stopCalls)
        assertTrue(statuses.any { it.contains("leaving backup untouched", ignoreCase = true) })
    }

    @Test
    fun preExistingBackupIsNeverStoppedAfterRestoreOrFailure() = runBlocking {
        val (candidate, _) = sampleCandidate()
        var stopCalls = 0
        val result = StandbyBackupHandoff.execute(
            primaryProfile = samplePrimaryProfile(),
            backup = candidate,
            callbacks = StandbyHandoffCallbacks(
                onStatus = { _, _ -> },
                prepareBackup = { BackupPreparationOutcome.Ready(origin = BackupOrigin.PRE_EXISTING) },
                hotSwapToBackup = { _, _ -> true },
                hotSwapToPrimary = { _, _ -> true },
                resetPrimary = { PrimaryResetOutcome.Ready(GitHubCodespaceResponse(name = "cs-primary", state = "Available")) },
                stopBackupCodespace = {
                    stopCalls++
                    true
                },
                isStillDesired = { true }
            )
        )
        assertTrue(result)
        assertEquals(0, stopCalls)
    }

    @Test
    fun backupNearItsOwnIdleDeadlineCannotCoverADeliberateReset() {
        val peer = sampleCandidate().first
        val epoch = 1_893_456_000_000L
        val available = GitHubCodespaceResponse(
            name = peer.codespaceName, state = "Available", pending_operation = false,
            last_used_at = java.time.Instant.ofEpochMilli(epoch).toString(), idle_timeout_minutes = 89
        )
        val due = epoch + 89 * 60_000L
        val limit = due - PrimaryCodespaceResetCoordinator.TOTAL_RESET_BUDGET_MS - 30_000L
        fun allowed(now: Long, doc: GitHubCodespaceResponse = available) =
            StandbyBackupHandoff.canCoverReset(peer, doc, now)
        assertTrue(allowed(epoch))
        assertTrue(allowed(limit - 1L))
        assertFalse(allowed(limit))
        assertFalse(allowed(due + 11_000L))
        assertFalse(allowed(epoch, available.copy(name = "cs-primary")))
        assertFalse(allowed(epoch, available.copy(pending_operation = null)))
        assertFalse(allowed(epoch, available.copy(last_used_at = null)))
        assertFalse(allowed(epoch, available.copy(state = "ShuttingDown")))
    }

    @Test
    fun onlyAnAcknowledgedFreshBootCanSupplyTheStandbyTimeFloor() {
        val peer = sampleCandidate().first
        val now = 1_893_456_000_000L
        val stale = GitHubCodespaceResponse(
            name = peer.codespaceName, state = "Available", pending_operation = false,
            last_used_at = "2029-12-31T20:00:00Z", idle_timeout_minutes = 89
        )
        fun owned(doc: GitHubCodespaceResponse, spent: Long = 42_000L) =
            StandbyBackupHandoff.canCoverReset(peer, doc, now, BackupOrigin.STARTED_BY_HANDOFF, spent)
        val skewed = stale.copy(last_used_at = "2030-01-01T00:00:02Z")
        assertTrue(owned(stale))
        assertTrue(owned(skewed))
        assertFalse(StandbyBackupHandoff.canCoverReset(peer, stale, now))
        assertFalse(StandbyBackupHandoff.canCoverReset(peer, skewed, now))
        assertFalse(owned(stale.copy(name = "wrong")))
        assertFalse(owned(stale.copy(pending_operation = true)))
        assertFalse(owned(stale.copy(pending_operation = null)))
        assertFalse(owned(stale.copy(state = "ShuttingDown")))
        assertFalse(owned(stale.copy(idle_timeout_minutes = null)))
        assertFalse(owned(stale.copy(idle_timeout_minutes = 5)))
        assertFalse(owned(stale.copy(idle_timeout_minutes = 6), 60_000L))
        assertFalse(owned(stale, -1L))
        assertFalse(owned(stale, 89 * 60_000L))
    }

    @Test
    fun simulatedHandoffFromClosingPeerRequiresVerifiedReturnBeforeCleanup() = runBlocking {
        val backup = sampleCandidate().first
        val primary = samplePrimaryCandidate()
        val target = IdleWakeTarget(1L, primary.accountId, primary.codespaceName)
        val epoch = 1_893_456_000_000L
        val minute = 60_000L
        for (startAck in listOf("Starting", "Available")) {
            for (scenario in listOf("success", "slow shutdown", "stop timeout", "billing denied", "endpoint unavailable", "handback failed")) {
                var now = 0L
                val events = mutableListOf<String>()
                val timer = CodespaceIdleWakeTimer()
                fun running(name: String) = GitHubCodespaceResponse(
                    name = name, state = "Available", pending_operation = false,
                    last_used_at = java.time.Instant.ofEpochMilli(epoch + now).toString(), idle_timeout_minutes = 89
                )
                val initial = running(primary.codespaceName)
                timer.observe(target, initial, epoch, now)
                now = 86 * minute
                assertTrue(timer.confirmsIdleWindow(target, initial, epoch + now, now))
                var carrying = primary
                val api = object : GitHubCodespacesApiService {
                    var reads = 0
                    override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                        assertEquals(backup.codespaceName, codespaceName)
                        val doc = running(codespaceName)
                        return Response.success(when (++reads) {
                            1 -> doc.copy(state = "ShuttingDown", pending_operation = true)
                            2 -> doc.copy(state = "Shutdown")
                            else -> doc
                        })
                    }
                    override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                        assertEquals(2, reads)
                        events += "start peer"
                        return Response.success(running(codespaceName).copy(state = startAck, pending_operation = startAck == "Starting"))
                    }
                }
                val coordinator = GitHubCodespaceCoordinator(api, nowMs = { now }, sleep = { now += it })
                val restored = StandbyBackupHandoff.execute(primary.profile, backup, StandbyHandoffCallbacks(
                    onStatus = { _, _ -> },
                    prepareBackup = { peer ->
                        val result = coordinator.ensureAvailable(peer.codespaceName, peer.githubToken, requireExactIdentity = true)
                        assertTrue(result is GitHubCodespaceOutcome.Ready)
                        val owned = result.startProvenance == GitHubStartProvenance.START_SENT_ACKNOWLEDGED
                        assertEquals(startAck == "Starting", owned)
                        BackupPreparationOutcome.Ready(if (owned) BackupOrigin.STARTED_BY_HANDOFF else BackupOrigin.PRE_EXISTING)
                    },
                    hotSwapToBackup = { peer, _ ->
                        events += "verify peer"
                        carrying = peer
                        true
                    },
                    resetPrimary = {
                        assertTrue(timer.confirmsIdleWindow(target, initial, epoch + now, now))
                        val stopAt = now
                        // A real stop took about 62s, past the old confirmation deadline.
                        val shutdownDelay = if (scenario == "slow shutdown") 62_100L else 10_000L
                        PrimaryCodespaceResetCoordinator.resetPrimary(primary.codespaceName, PrimaryResetCallbacks(
                            stopPrimary = {
                                assertEquals(backup, carrying)
                                events += "stop primary"
                                true
                            },
                            readStatus = {
                                if (scenario == "stop timeout" || now - stopAt < shutdownDelay)
                                    initial.copy(state = "ShuttingDown", pending_operation = true)
                                else initial.copy(state = "Shutdown")
                            },
                            wakePrimary = {
                                assertTrue(now - stopAt >= shutdownDelay)
                                events += "wake primary"
                                if (scenario == "billing denied") GitHubCodespaceOutcome.Failed("billing", httpCode = 402)
                                else GitHubCodespaceOutcome.Ready(running(primary.codespaceName))
                            },
                            waitEndpointReady = { scenario != "endpoint unavailable" },
                            isStillCurrent = { carrying == backup },
                            nowMs = { now }, delayMs = { now += it }
                        ))
                    },
                    onPrimaryResetConfirmed = { timer.resetForFreshCycle(target, it, epoch + now, now) },
                    hotSwapToPrimary = { profile, _ ->
                        assertEquals(primary.profile, profile)
                        events += "verify primary"
                        (scenario != "handback failed").also { if (it) carrying = primary }
                    },
                    stopBackupCodespace = {
                        assertEquals(primary, carrying)
                        events += "stop peer"
                        true
                    },
                    isStillDesired = { true }
                ))
                assertEquals("$startAck / $scenario", scenario in setOf("success", "slow shutdown"), restored)
                assertEquals(if (restored) primary else backup, carrying)
                val expected = mutableListOf("start peer", "verify peer", "stop primary")
                if (scenario != "stop timeout") expected += "wake primary"
                if (restored || scenario == "handback failed") {
                    expected += "verify primary"
                    assertFalse(timer.isNear(now))
                    assertTrue(timer.isInStandbyPrewarmWindow(target, now + 86 * minute))
                }
                if (restored && startAck == "Starting") expected += "stop peer"
                assertEquals("$startAck / $scenario", expected, events)
            }
        }
    }

    @Test
    fun slowBackupShutdownCanBeConfirmedAfterSixtySecondsWithoutAnotherStop() = runBlocking {
        var clock = 0L
        var stops = 0
        var reads = 0
        val confirmed = StandbyBackupShutdownCoordinator.stopAndConfirm("cs-backup", BackupStopCallbacks(
            stopBackup = { stops++; false },
            readStatus = {
                reads++
                when {
                    clock < 10_000L -> null
                    clock < 62_100L -> GitHubCodespaceResponse(name = "cs-backup", state = "ShuttingDown", pending_operation = true)
                    else -> GitHubCodespaceResponse(name = "cs-backup", state = "Shutdown", pending_operation = false)
                }
            },
            nowMs = { clock }, delayMs = { clock += it }
        ))
        assertTrue(confirmed)
        assertEquals(1, stops)
        assertTrue(clock in 62_100L..67_100L)
        assertTrue(reads in 1..30)
    }

    @Test
    fun handoffStartedBackupIsStoppedAfterPrimaryRestore() = runBlocking {
        val (candidate, _) = sampleCandidate()
        var stopCalls = 0
        var confirmedReset = false
        val result = StandbyBackupHandoff.execute(
            primaryProfile = samplePrimaryProfile(),
            backup = candidate,
            callbacks = StandbyHandoffCallbacks(
                onStatus = { _, _ -> },
                prepareBackup = { BackupPreparationOutcome.Ready(origin = BackupOrigin.STARTED_BY_HANDOFF) },
                hotSwapToBackup = { _, _ -> true },
                hotSwapToPrimary = { _, _ -> true },
                resetPrimary = { PrimaryResetOutcome.Ready(GitHubCodespaceResponse(name = "cs-primary", state = "Available")) },
                onPrimaryResetConfirmed = { confirmedReset = true },
                stopBackupCodespace = {
                    stopCalls++
                    true
                },
                isStillDesired = { true }
            )
        )
        assertTrue(result)
        assertTrue(confirmedReset)
        assertEquals(1, stopCalls)
    }

    @Test
    fun cancellationDuringPrewarmStopsBackupOnlyWhenStartWasConfirmed() = runBlocking {
        val (candidate, _) = sampleCandidate()
        var stopCallsAmbiguous = 0
        try {
            StandbyBackupHandoff.execute(
                primaryProfile = samplePrimaryProfile(),
                backup = candidate,
                callbacks = StandbyHandoffCallbacks(
                    onStatus = { _, _ -> },
                    prepareBackup = { throw CancellationException("cancelled") },
                    hotSwapToBackup = { _, _ -> true },
                    hotSwapToPrimary = { _, _ -> true },
                    resetPrimary = { PrimaryResetOutcome.Cancelled() },
                    stopBackupCodespace = {
                        stopCallsAmbiguous++
                        true
                    },
                    isStillDesired = { true },
                    wasBackupStartConfirmed = { false }
                )
            )
        } catch (_: CancellationException) {
            // Expected
        }
        assertEquals(0, stopCallsAmbiguous)

        var stopCallsConfirmed = 0
        try {
            StandbyBackupHandoff.execute(
                primaryProfile = samplePrimaryProfile(),
                backup = candidate,
                callbacks = StandbyHandoffCallbacks(
                    onStatus = { _, _ -> },
                    prepareBackup = { throw CancellationException("cancelled") },
                    hotSwapToBackup = { _, _ -> true },
                    hotSwapToPrimary = { _, _ -> true },
                    resetPrimary = { PrimaryResetOutcome.Cancelled() },
                    stopBackupCodespace = {
                        stopCallsConfirmed++
                        true
                    },
                    isStillDesired = { true },
                    wasBackupStartConfirmed = { true }
                )
            )
        } catch (_: CancellationException) {
            // Expected
        }
        assertEquals(1, stopCallsConfirmed)
    }

    @Test
    fun primaryResetRejectsNullPendingOperationAndConfirmsStrictShutdown() = runBlocking {
        var clockMs = 0L
        var pollIndex = 0
        val responses = listOf(
            GitHubCodespaceResponse(name = "cs-primary", state = "Shutdown", pending_operation = null),
            GitHubCodespaceResponse(name = "cs-primary", state = "Shutdown", pending_operation = true),
            GitHubCodespaceResponse(name = "cs-primary", state = "Shutdown", pending_operation = false)
        )
        val outcome = PrimaryCodespaceResetCoordinator.resetPrimary(
            expectedCodespaceName = "cs-primary",
            callbacks = PrimaryResetCallbacks(
                stopPrimary = { true },
                readStatus = { responses[pollIndex++.coerceAtMost(responses.lastIndex)] },
                wakePrimary = {
                    GitHubCodespaceOutcome.Ready(
                        GitHubCodespaceResponse(name = "cs-primary", state = "Available", pending_operation = false)
                    )
                },
                waitEndpointReady = { true },
                isStillCurrent = { true },
                nowMs = { clockMs },
                delayMs = { clockMs += it }
            )
        )
        assertTrue(outcome is PrimaryResetOutcome.Ready)
        assertEquals(3, pollIndex)
    }

    @Test
    fun backupShutdownCoordinatorRequiresStrictFalsePendingOperation() = runBlocking {
        var clockMs = 0L
        var reads = 0
        val confirmed = StandbyBackupShutdownCoordinator.stopAndConfirm(
            expectedCodespaceName = "cs-backup",
            callbacks = BackupStopCallbacks(
                stopBackup = { true },
                readStatus = {
                    reads++
                    if (reads == 1) {
                        GitHubCodespaceResponse(name = "cs-backup", state = "Shutdown", pending_operation = null)
                    } else {
                        GitHubCodespaceResponse(name = "cs-backup", state = "Shutdown", pending_operation = false)
                    }
                },
                nowMs = { clockMs },
                delayMs = { clockMs += it }
            )
        )
        assertTrue(confirmed)
        assertEquals(2, reads)
    }

    @Test
    fun coldStartReturningShutdownRequiresNewProviderTimeAndMatchingAvailableRead() = runBlocking {
        val previous = "2026-12-12T20:45:49Z"
        val started = "2026-12-13T00:20:11+03:30"
        val httpDate = "Sat, 12 Dec 2026 20:50:12 GMT"
        suspend fun runCase(
            postState: String = "Shutdown",
            postTime: String? = started,
            session: String? = started,
            postName: String? = "cs-backup",
            serverDate: String = httpDate,
            pending: Boolean? = false,
            queuedTime: String? = started
        ): GitHubStartProvenance {
            var clock = 0L
            var starts = 0
            var reads = 0
            val events = mutableListOf<GitHubStartProvenance>()
            val api = object : GitHubCodespacesApiService {
                override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    assertFalse(events.contains(GitHubStartProvenance.START_SENT_ACKNOWLEDGED))
                    return Response.success(when (++reads) {
                        1 -> GitHubCodespaceResponse(codespaceName, "Shutdown", false, previous)
                        2 -> GitHubCodespaceResponse(codespaceName, "Queued", false, queuedTime)
                        else -> GitHubCodespaceResponse(codespaceName, "Available", pending, session)
                    })
                }
                override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                    starts++
                    return Response.success(GitHubCodespaceResponse(postName, postState, false, postTime),
                        headersOf("Date", serverDate))
                }
            }
            val result = GitHubCodespaceCoordinator(api, nowMs = { clock }, sleep = { clock += it })
                .ensureAvailable("cs-backup", "fixture", requireExactIdentity = true, maxAttempts = 4,
                    onStartProvenance = { events.add(it) })
            assertEquals(1, starts)
            return result.startProvenance
        }
        assertEquals(GitHubStartProvenance.START_SENT_ACKNOWLEDGED, runCase())
        assertEquals(GitHubStartProvenance.START_SENT_ACKNOWLEDGED, runCase(postState = "Queued"))
        val ambiguous = GitHubStartProvenance.START_OUTCOME_AMBIGUOUS
        assertEquals(ambiguous, runCase(postTime = previous))
        assertEquals(ambiguous, runCase(postTime = null))
        assertEquals(ambiguous, runCase(postName = "wrong"))
        assertEquals(ambiguous, runCase(postState = "Available"))
        assertEquals(ambiguous, runCase(postState = "ShuttingDown"))
        assertEquals(ambiguous, runCase(pending = null))
        assertEquals(ambiguous, runCase(pending = true))
        assertEquals(ambiguous, runCase(session = "2026-12-12T20:52:01Z"))
        assertEquals(ambiguous, runCase(queuedTime = previous))
        assertEquals(ambiguous, runCase(serverDate = "Sat, 12 Dec 2026 21:50:12 GMT"))
        assertEquals(ambiguous, runCase(serverDate = "invalid"))
    }

    @Test
    fun standbyCleanupRejectsSupersededOrUnknownSession() {
        val session = "2026-12-12T20:50:11Z"
        val running = GitHubCodespaceResponse("cs-backup", "Available", false, session)
        assertTrue(running.confirmsRunningSession("cs-backup", session))
        for (status in listOf(null, running.copy(state = "Shutdown"), running.copy(pending_operation = true),
            running.copy(pending_operation = null), running.copy(name = "another"), running.copy(last_used_at = null),
            running.copy(last_used_at = "2026-12-12T20:51:11Z"))) {
            assertFalse(status.confirmsRunningSession("cs-backup", session))
        }
    }

    @Test
    fun githubCoordinatorTracksAcknowledgedVsAmbiguousStartProvenance() = runBlocking {
        var clock = 0L
        val acknowledgedApi = object : GitHubCodespacesApiService {
            var getCalls = 0
            override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                getCalls++
                return if (getCalls == 1) {
                    Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Shutdown", pending_operation = false))
                } else {
                    Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Available", pending_operation = false))
                }
            }
            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> =
                Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Starting", pending_operation = true))
        }
        val ackCoordinator = GitHubCodespaceCoordinator(acknowledgedApi, nowMs = { clock }, sleep = { clock += it })
        val ackOutcome = ackCoordinator.ensureAvailable("cs-backup", "token", requireExactIdentity = true)
        assertTrue(ackOutcome is GitHubCodespaceOutcome.Ready)
        assertEquals(GitHubStartProvenance.START_SENT_ACKNOWLEDGED, ackOutcome.startProvenance)

        val ambiguousApi = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> =
                Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Shutdown", pending_operation = false))
            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> =
                throw IOException("connection reset")
        }
        val ambCoordinator = GitHubCodespaceCoordinator(ambiguousApi, nowMs = { clock }, sleep = { clock += it })
        val ambOutcome = ambCoordinator.ensureAvailable("cs-backup", "token", requireExactIdentity = true)
        assertTrue(ambOutcome is GitHubCodespaceOutcome.Failed)
        assertEquals(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS, ambOutcome.startProvenance)

        val conflictApi = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> =
                Response.success(GitHubCodespaceResponse(name = codespaceName, state = "Shutdown", pending_operation = false))
            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> =
                Response.error(409, """{"message":"conflict"}""".toResponseBody("application/json".toMediaType()))
        }
        val conflictCoordinator = GitHubCodespaceCoordinator(conflictApi, nowMs = { clock }, sleep = { clock += it })
        val conflictOutcome = conflictCoordinator.ensureAvailable("cs-backup", "token", maxAttempts = 2, requireExactIdentity = true)
        assertEquals(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS, conflictOutcome.startProvenance)
    }

    @Test
    fun selectCandidateAcceptsValidDistinctBackupAndRejectsInvalidOnes() {
        val (_, pair) = sampleCandidate()
        val (backupAccount, backupStored) = pair
        val primaryProfile = samplePrimaryProfile()
        val key = G2RayApiKey(
            id = "k1",
            accountId = "backup-acc",
            label = "GH",
            kind = ApiKeyKind.GITHUB_TOKEN,
            encryptedValue = "ghp_backup_token",
            enabled = true,
            priority = 0,
            createdAt = 1L,
            updatedAt = 1L,
            lastUsedAt = null
        )

        // Positive case: distinct Codespace with valid XHTTP alpn=h2 + matching SNI/Host origin
        val picked = StandbyBackupHandoff.selectCandidate(
            primaryAccountId = "primary-acc",
            primaryCodespaceName = "cs-primary",
            primaryProfile = primaryProfile,
            standbyAccountId = "backup-acc",
            accounts = listOf(backupAccount),
            profiles = listOf(backupStored),
            apiKeys = listOf(key),
            isQuotaBlocked = { false }
        )
        assertNotNull(picked)
        assertEquals("backup-acc", picked?.accountId)
        assertEquals("cs-backup", picked?.codespaceName)

        // Rejects same account, quota-blocked, missing token, same Codespace name (case-insensitive)
        assertNull(
            StandbyBackupHandoff.selectCandidate(
                primaryAccountId = "backup-acc",
                primaryCodespaceName = "cs-primary",
                primaryProfile = primaryProfile,
                standbyAccountId = "backup-acc",
                accounts = listOf(backupAccount),
                profiles = listOf(backupStored),
                apiKeys = listOf(key),
                isQuotaBlocked = { false }
            )
        )
        assertNull(
            StandbyBackupHandoff.selectCandidate(
                primaryAccountId = "primary-acc",
                primaryCodespaceName = "cs-primary",
                primaryProfile = primaryProfile,
                standbyAccountId = "backup-acc",
                accounts = listOf(backupAccount),
                profiles = listOf(backupStored),
                apiKeys = listOf(key),
                isQuotaBlocked = { true }
            )
        )
        assertNull(
            StandbyBackupHandoff.selectCandidate(
                primaryAccountId = "primary-acc",
                primaryCodespaceName = "cs-primary",
                primaryProfile = primaryProfile,
                standbyAccountId = "backup-acc",
                accounts = listOf(backupAccount),
                profiles = listOf(backupStored),
                apiKeys = emptyList(),
                isQuotaBlocked = { false }
            )
        )
        assertNull(
            StandbyBackupHandoff.selectCandidate(
                primaryAccountId = "primary-acc",
                primaryCodespaceName = "CS-BACKUP",
                primaryProfile = sampleProfile(host = "cs-backup-443.app.github.dev"),
                standbyAccountId = "backup-acc",
                accounts = listOf(backupAccount),
                profiles = listOf(backupStored),
                apiKeys = listOf(key),
                isQuotaBlocked = { false }
            )
        )
    }

    @Test
    fun rejectsBackupWhoseProfilePointsToPrimaryOrigin() {
        val primaryProfile = samplePrimaryProfile()
        val aliasedStored = StoredG2RayProfile(
            id = "prof-aliased",
            accountId = "backup-acc",
            displayName = "Aliased Primary Profile",
            rawUri = primaryProfile.rawUri,
            transport = Transport.XHTTP,
            address = primaryProfile.address,
            port = primaryProfile.port,
            sni = primaryProfile.sni.orEmpty(),
            hostHeader = primaryProfile.hostHeader.orEmpty(),
            path = primaryProfile.path,
            isDefault = true,
            createdAt = 1L,
            updatedAt = 1L
        )
        val backupAccount = G2RayAccount(
            id = "backup-acc",
            displayName = "Backup CS",
            workerBaseUrl = "https://worker.example.com",
            codespaceName = "cs-backup",
            isDefault = false,
            createdAt = 1L,
            updatedAt = 1L
        )
        val key = G2RayApiKey(
            id = "k1",
            accountId = "backup-acc",
            label = "GH",
            kind = ApiKeyKind.GITHUB_TOKEN,
            encryptedValue = "ghp_backup_token",
            enabled = true,
            priority = 0,
            createdAt = 1L,
            updatedAt = 1L,
            lastUsedAt = null
        )
        assertNull(
            StandbyBackupHandoff.selectCandidate(
                primaryAccountId = "primary-acc",
                primaryCodespaceName = "cs-primary",
                primaryProfile = primaryProfile,
                standbyAccountId = "backup-acc",
                accounts = listOf(backupAccount),
                profiles = listOf(aliasedStored),
                apiKeys = listOf(key),
                isQuotaBlocked = { false }
            )
        )
    }

    // -------------------------------------------------------------------------
    // 7. Bidirectional peer selection & return-to-primary handoff
    // -------------------------------------------------------------------------

    @Test
    fun resolvePeerAccountIdSupportsPrimaryToStandbyAndStandbyToSavedPrimary() {
        assertEquals(
            "acc-standby",
            StandbyBackupHandoff.resolvePeerAccountId(
                currentAccountId = "acc-primary",
                activeStandbyName = null,
                configuredStandbyAccountId = "acc-standby",
                savedPrimaryAccountId = "acc-primary"
            )
        )
        assertEquals(
            "acc-primary",
            StandbyBackupHandoff.resolvePeerAccountId(
                currentAccountId = "acc-standby",
                activeStandbyName = "Standby",
                configuredStandbyAccountId = "acc-standby",
                savedPrimaryAccountId = "acc-primary"
            )
        )
        assertNull(
            StandbyBackupHandoff.resolvePeerAccountId(
                currentAccountId = "acc-standby",
                activeStandbyName = "Standby",
                configuredStandbyAccountId = null,
                savedPrimaryAccountId = "acc-primary"
            )
        )
        assertNull(
            StandbyBackupHandoff.resolvePeerAccountId(
                currentAccountId = "acc-primary",
                activeStandbyName = "Standby",
                configuredStandbyAccountId = "acc-standby",
                savedPrimaryAccountId = "acc-primary"
            )
        )
    }

    @Test
    fun executeReturnToPrimarySwapsBackCleanlyWithoutStoppingPrimary() = runBlocking {
        val targetPrimary = samplePrimaryCandidate()
        var stopped = false
        var swappedTo: String? = null
        val returned = StandbyBackupHandoff.executeReturnToPrimary(
            targetPrimary = targetPrimary,
            callbacks = StandbyReturnToPrimaryCallbacks(
                onStatus = { _, _ -> },
                preparePrimary = { BackupPreparationOutcome.Ready(BackupOrigin.STARTED_BY_HANDOFF) },
                hotSwapToPrimary = { candidate, _ ->
                    swappedTo = candidate.accountId
                    true
                },
                stopPrimaryCodespace = {
                    stopped = true
                    true
                },
                isStillDesired = { true }
            )
        )

        assertTrue(returned)
        assertEquals("acc-primary", swappedTo)
        assertFalse(stopped)
    }

    @Test
    fun executeReturnToPrimaryStopsNewlyStartedPrimaryOnlyWhenConfirmed() = runBlocking {
        val targetPrimary = samplePrimaryCandidate()

        var stoppedStarted = false
        val startedFailed = StandbyBackupHandoff.executeReturnToPrimary(
            targetPrimary = targetPrimary,
            callbacks = StandbyReturnToPrimaryCallbacks(
                onStatus = { _, _ -> },
                preparePrimary = {
                    BackupPreparationOutcome.StartedButEndpointUnavailable(
                        detail = "endpoint timeout",
                        origin = BackupOrigin.STARTED_BY_HANDOFF
                    )
                },
                hotSwapToPrimary = { _, _ -> false },
                stopPrimaryCodespace = {
                    stoppedStarted = true
                    true
                },
                isStillDesired = { true }
            )
        )
        assertFalse(startedFailed)
        assertTrue(stoppedStarted)

        var stoppedPreExisting = false
        val preExistingFailed = StandbyBackupHandoff.executeReturnToPrimary(
            targetPrimary = targetPrimary,
            callbacks = StandbyReturnToPrimaryCallbacks(
                onStatus = { _, _ -> },
                preparePrimary = {
                    BackupPreparationOutcome.StartedButEndpointUnavailable(
                        detail = "endpoint timeout",
                        origin = BackupOrigin.PRE_EXISTING
                    )
                },
                hotSwapToPrimary = { _, _ -> false },
                stopPrimaryCodespace = {
                    stoppedPreExisting = true
                    true
                },
                isStillDesired = { true }
            )
        )
        assertFalse(preExistingFailed)
        assertFalse(stoppedPreExisting)

        var stoppedAmbiguous = false
        val ambiguousFailed = StandbyBackupHandoff.executeReturnToPrimary(
            targetPrimary = targetPrimary,
            callbacks = StandbyReturnToPrimaryCallbacks(
                onStatus = { _, _ -> },
                preparePrimary = { BackupPreparationOutcome.FailedWithUnknownStartOutcome("HTTP 502") },
                hotSwapToPrimary = { _, _ -> false },
                stopPrimaryCodespace = {
                    stoppedAmbiguous = true
                    true
                },
                isStillDesired = { true }
            )
        )
        assertFalse(ambiguousFailed)
        assertFalse(stoppedAmbiguous)
    }

    @Test
    fun executeReturnToPrimaryCancellationRespectsStartProvenance() = runBlocking {
        val targetPrimary = samplePrimaryCandidate()

        var stoppedConfirmed = false
        val confirmedCancelled = try {
            StandbyBackupHandoff.executeReturnToPrimary(
                targetPrimary = targetPrimary,
                callbacks = StandbyReturnToPrimaryCallbacks(
                    onStatus = { _, _ -> },
                    preparePrimary = { throw CancellationException("cancelled") },
                    hotSwapToPrimary = { _, _ -> false },
                    stopPrimaryCodespace = {
                        stoppedConfirmed = true
                        true
                    },
                    isStillDesired = { true },
                    wasPrimaryStartConfirmed = { true }
                )
            )
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(confirmedCancelled)
        assertTrue(stoppedConfirmed)

        var stoppedUnconfirmed = false
        val unconfirmedCancelled = try {
            StandbyBackupHandoff.executeReturnToPrimary(
                targetPrimary = targetPrimary,
                callbacks = StandbyReturnToPrimaryCallbacks(
                    onStatus = { _, _ -> },
                    preparePrimary = { throw CancellationException("cancelled") },
                    hotSwapToPrimary = { _, _ -> false },
                    stopPrimaryCodespace = {
                        stoppedUnconfirmed = true
                        true
                    },
                    isStillDesired = { true },
                    wasPrimaryStartConfirmed = { false }
                )
            )
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(unconfirmedCancelled)
        assertFalse(stoppedUnconfirmed)
    }
}
