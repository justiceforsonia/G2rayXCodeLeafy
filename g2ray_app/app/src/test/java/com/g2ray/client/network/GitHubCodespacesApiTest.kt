package com.g2ray.client.network

import com.g2ray.client.model.CodespaceWakeMode
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Headers.Companion.headersOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

class GitHubCodespacesApiTest {
    /** One early request like at the start of the VPN, then the recovery that follows it. */
    private suspend fun startsTwice(firstAnswer: Any, waitMs: Long, vararg later: String): Pair<Int, GitHubCodespaceOutcome> {
        var elapsed = 0L
        var starts = 0
        val states = ArrayDeque(listOf("Shutdown") + later)
        val api = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String) =
                Response.success(GitHubCodespaceResponse("demo", states.removeFirst(), false))
            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                if (++starts == 1 && firstAnswer is java.io.IOException) throw firstAnswer
                // GitHub's answer to an accepted start still calls it stopped.
                return Response.success(GitHubCodespaceResponse("demo", "Shutdown", false))
            }
        }
        val github = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
        github.ensureAvailable("demo", "token", maxAttempts = 1, requireExactIdentity = true)
        elapsed += waitMs
        return github.ensureAvailable("demo", "token", prioritizeIdleWake = true).let { starts to it }
    }

    @Test
    fun anAcceptedStartIsNotRepeatedWhileGitHubStillShowsTheOldState() = runTest {
        val (starts, outcome) = startsTwice(Unit, 0L, "Shutdown", "Shutdown", "Starting", "Available")
        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(1, starts)
        assertEquals("Only the operation that sent it", GitHubStartProvenance.NO_START_SENT, outcome.startProvenance)
    }

    @Test
    fun aLostStartIsRepeatedAtOnceAndAnUnheededOneAfterAWhile() = runTest {
        for ((answer, wait) in listOf(java.io.IOException("lost") to 0L, Unit to 10_000L)) {
            val (starts, outcome) = startsTwice(answer, wait, "Shutdown", "Available")
            assertTrue(outcome is GitHubCodespaceOutcome.Ready)
            assertEquals(2, starts)
        }
    }

    @Test
    fun aStartThatGitHubDroppedIsSentAgainDuringTheSameRecovery() = runTest {
        var now = 0L
        val api = FakeGitHubApi(
            ArrayDeque(List(30) { Response.success(GitHubCodespaceResponse("demo", "Shutdown", false)) }),
            ArrayDeque(List(2) { Response.success(GitHubCodespaceResponse("demo", "Starting", true)) })
        )
        val github = GitHubCodespaceCoordinator(api, nowMs = { now }, sleep = { now += it })
        github.ensureAvailable("demo", "token", maxAttempts = 1)
        assertEquals("The recovery waits for this one", 0L, now)
        val sentAt = mutableListOf<Long>()
        github.ensureAvailable("demo", "token", maxWaitMs = 25_000L, mayStart = { sentAt += now; true })
        assertEquals(2, api.startCalls)
        assertTrue("sent at $sentAt", sentAt.single() in 10_000L..12_000L)
    }

    @Test
    fun aLostOrRefusedEarlyStartIsNotFollowedByTheNextOneAtOnce() = runTest {
        for (refused in listOf(true, false)) {
            var now = 0L
            val api = FakeGitHubApi(
                ArrayDeque(listOf(Response.success(GitHubCodespaceResponse("demo", "Shutdown", false)))),
                ArrayDeque(listOf(error(400, "Too many codespaces starting at the same time.")))
            )
            if (!refused) api.startIOException = java.io.IOException("lost")
            GitHubCodespaceCoordinator(api, nowMs = { now }, sleep = { now += it })
                .ensureAvailable("demo", "token", maxAttempts = 1, requireExactIdentity = true)
            assertEquals(1, api.startCalls)
            assertEquals("refused=$refused", 3_000L, now)
        }
    }

    @Test
    fun aCancelBeforeTheStartIsNoStart() = runTest {
        var lost = 0
        val api = FakeGitHubApi(ArrayDeque(listOf(Response.success(GitHubCodespaceResponse("demo", "Shutdown", false)))))
        val job = launch {
            GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {}).ensureAvailable("demo", "token",
                mayStart = { kotlinx.coroutines.currentCoroutineContext().cancel(); true }, onStartLikelyOurs = { lost++ })
        }
        job.join()
        assertEquals("Whoever is told so stops the Codespace", 0, lost)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun aCodespaceThatRanMeanwhileIsStartedAgain() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(
            ArrayDeque(listOf("Shutdown", "Available", "Shutdown", "Available")
                .map { Response.success(GitHubCodespaceResponse("demo", it, false)) }),
            ArrayDeque(List(2) { Response.success(GitHubCodespaceResponse("demo", "Starting", true)) })
        )
        val github = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
        repeat(2) { assertTrue(github.ensureAvailable("demo", "token") is GitHubCodespaceOutcome.Ready) }
        assertEquals(2, api.startCalls)
    }

    @Test
    fun malformedStatusDoesNotReportReadinessOrRequestStart() = runTest {
        for (document in listOf(
            GitHubCodespaceResponse(name = "other-space", state = "Available"),
            GitHubCodespaceResponse(name = "demo", state = " ")
        )) {
            val api = FakeGitHubApi(ArrayDeque(listOf(Response.success(document))))
            val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }).ensureAvailable("demo", "token")
            assertTrue(result is GitHubCodespaceOutcome.Failed && result.controlPlaneUnavailable)
            assertEquals(1, api.getCalls)
            assertEquals(0, api.startCalls)
        }
    }

    @Test
    fun mismatchedStartReplyIsReconciledAgainstRequestedCodespace() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown")),
            Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))
        )), ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(name = "other-space", state = "Available"))
        )))
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Ready
        assertEquals("demo", result.response.name)
        assertEquals(2, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun deletedArchivedAndFailedCodespacesDoNotRetryForever() = runTest {
        for (state in listOf("Deleted", "Archived", "Failed")) {
            val api = FakeGitHubApi(ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(state = state)))))
            val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }).ensureAvailable("demo", "token")
                as GitHubCodespaceOutcome.Failed
            assertEquals(state, false, result.retryAllowed)
            assertEquals(1, api.getCalls)
            assertEquals(0, api.startCalls)
        }
    }

    @Test
    fun retryAfterOnStatusServerFailureIsNotBypassedByInternalPolling() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(error(503, "Try later", mapOf("Retry-After" to "180")))))
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertEquals(180_000L, result.retryAfterMs)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun datedRetryAfterOnStatusServerFailureIsPreservedWithoutPolling() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(error(503, "Try later", mapOf(
            "Retry-After" to "Tue, 01 Jan 2030 00:01:30 GMT"
        )))))
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }, nowEpochMs = { 1_893_456_000_500L })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertEquals(89_500L, result.retryAfterMs)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun retryAfterOnStartServerFailureIsNotBypassedByInternalPolling() = runTest {
        val api = FakeGitHubApi(
            ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(state = "Shutdown")))),
            ArrayDeque(listOf(error(503, "Try later", mapOf("Retry-After" to "180"))))
        )
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertEquals(180_000L, result.retryAfterMs)
        assertEquals(1, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun secondaryRateLimitPreservesAutomaticVpnRetryThroughDirectWake() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(error(403, "You have exceeded a secondary rate limit"))))
        val coordinator = CodespaceWakeCoordinator(
            workerWake = { _, _ -> error("Worker must not be used in direct mode") },
            githubWake = { _, _ -> GitHubCodespaceCoordinator(api, nowMs = { 0L }).ensureAvailable("demo", "token") },
            nowMs = { 0L }
        )
        val outcome = coordinator.ensureReady(CodespaceWakeRequest(
            CodespaceWakeMode.GITHUB_DIRECT, "demo", githubToken = "token"
        )) as CodespaceWakeOutcome.Failed
        assertEquals(403, outcome.httpCode)
        assertTrue(outcome.retryAllowed)
        assertEquals(60_000L, outcome.retryAfterMs)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun primaryRateLimitUsesEpochResetAndKeepsRetryEnabled() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(error(403, "API rate limit exceeded", mapOf(
            "X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "1600"
        )))))
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }, nowEpochMs = { 1_000_000L })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertEquals(600_000L, result.retryAfterMs)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun overlappingRateLimitsWaitForBothRetryAfterAndPrimaryReset() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(error(403, "API rate limit exceeded", mapOf(
            "X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "1600", "Retry-After" to "120"
        )))))
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }, nowEpochMs = { 1_000_000L })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertEquals(600_000L, result.retryAfterMs)
    }

    @Test
    fun suspendedAccountIsNamedAndNeverTakenForATokenOrRateProblem() = runTest {
        // GitHub's real answer on 2026-12-29, also once the hourly requests are used up.
        for (headers in listOf(emptyMap(), mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "1600"))) {
            val api = FakeGitHubApi(ArrayDeque(listOf(error(403, "Sorry. Your account was suspended", headers))))
            val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }, nowEpochMs = { 1_000_000L })
                .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
            assertTrue(result.message, result.message.startsWith("GitHub suspended this account"))
            assertEquals(false, "permission" in result.message)
            assertEquals(false, result.retryAllowed)
            assertEquals(null, result.retryAfterMs)
            assertEquals(1, api.getCalls)
            assertEquals(0, api.startCalls)
        }
    }

    @Test
    fun permissionAuthQuotaAndMissingCodespaceErrorsRemainTerminal() = runTest {
        for (code in listOf(400, 401, 402, 403, 404, 405, 410, 415, 422)) {
            val api = FakeGitHubApi(ArrayDeque(listOf(error(code, "Request rejected"))))
            val result = GitHubCodespaceCoordinator(api, nowMs = { 0L })
                .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
            assertEquals("HTTP $code", false, result.retryAllowed)
            assertEquals(null, result.retryAfterMs)
            assertEquals(1, api.getCalls)
            assertEquals(0, api.startCalls)
        }
    }

    // Two profiles of one phone wake the same Codespace at the same moment. GitHub tells one of
    // them this with a 400, and that profile stayed without internet until someone tapped Retry.
    @Test
    fun startRefusedBecauseAnotherOneIsUnderwayWaitsForTheCodespace() = runTest {
        var elapsed = 0L
        val busy = "You may have too many codespaces starting at the same time. Please stop some and try again."
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf("Shutdown", "Starting", "Available").map {
                Response.success(GitHubCodespaceResponse(name = "demo", state = it))
            }),
            startResponses = ArrayDeque(listOf(error(400, busy)))
        )
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Ready
        assertEquals(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS, result.startProvenance)
        assertEquals(1, api.startCalls)
        assertEquals(4_500L, elapsed)
    }

    @Test
    fun startRefusedBecauseOthersStartIsRepeatedEverMoreSlowlyWhileItStaysStopped() = runTest {
        var elapsed = 0L
        val starts = mutableListOf<Long>()
        val refused = List(5) { error(400, "You may have too many codespaces starting at the same time.") }
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(List(6) {
                Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown"))
            } + Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))),
            startResponses = ArrayDeque(refused +
                Response.success(202, GitHubCodespaceResponse(name = "demo", state = "Starting")))
        )
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it }).ensureAvailable(
            "demo", "token",
            onProgress = { if (it.phase == GitHubCodespacePhase.STARTING) starts += elapsed }
        ) as GitHubCodespaceOutcome.Ready
        assertEquals(GitHubStartProvenance.START_SENT_ACKNOWLEDGED, result.startProvenance)
        assertEquals(listOf(0L, 3_000L, 9_000L, 21_000L, 45_000L, 69_000L), starts)
    }

    @Test
    fun anyOtherRejectedStartRemainsTerminal() = runTest {
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown")))),
            startResponses = ArrayDeque(listOf(error(400, "Problems parsing JSON")))
        )
        val result = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertEquals(false, result.retryAllowed)
        assertTrue(result.message, result.message.endsWith("GitHub: Problems parsing JSON"))
    }

    private class FakeGitHubApi(
        private val getResponses: ArrayDeque<Response<GitHubCodespaceResponse>>,
        private val startResponses: ArrayDeque<Response<GitHubCodespaceResponse>> = ArrayDeque()
    ) : GitHubCodespacesApiService {
        var getCalls = 0
        var startCalls = 0
        var getCallsAtFirstStart: Int? = null
        var startIOException: java.io.IOException? = null
        var cancelBeforeStartIOException = false
        var statusDelayMs = 0L
        var startDelayMs = 0L

        override suspend fun getCodespace(
            codespaceName: String,
            authorization: String
        ): Response<GitHubCodespaceResponse> {
            getCalls++
            if (statusDelayMs > 0) kotlinx.coroutines.delay(statusDelayMs)
            return getResponses.removeFirst()
        }

        override suspend fun startCodespace(
            codespaceName: String,
            authorization: String
        ): Response<GitHubCodespaceResponse> {
            startCalls++
            if (getCallsAtFirstStart == null) getCallsAtFirstStart = getCalls
            if (startDelayMs > 0) kotlinx.coroutines.delay(startDelayMs)
            if (cancelBeforeStartIOException) kotlinx.coroutines.currentCoroutineContext().cancel()
            startIOException?.let { throw it }
            return startResponses.removeFirst()
        }
    }

    @Test
    fun availableCodespaceDoesNotReceiveDuplicateStartRequest() = runTest {
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(state = "Available"))))
        )
        val coordinator = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})

        val outcome = coordinator.ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun idlePriorityStatusDoesNotBlockNormalRecoveryOnSlowGitHub() = runTest {
        val api = FakeGitHubApi(ArrayDeque()).apply { statusDelayMs = 12_000L }
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { testScheduler.currentTime })
            .ensureAvailable("demo", "token", prioritizeIdleWake = true)

        assertTrue((outcome as GitHubCodespaceOutcome.TimedOut).idlePreflightOnly)
        assertEquals(3_000L, testScheduler.currentTime)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun idleMetadataRateLimitBlocksWakeUntilItsDeadlineWithoutBlockingAnotherCredential() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(ArrayDeque(listOf(
            error(429, "Rate limited", mapOf("Retry-After" to "12")),
            Response.success(GitHubCodespaceResponse(name = "other", state = "Available")),
            Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))
        )))
        val coordinator = GitHubCodespaceCoordinator(api, nowMs = { elapsed })

        assertNull(coordinator.readIdleStatus("demo", "token"))
        elapsed = 2_000L
        val deferred = coordinator.ensureAvailable("demo", "token", prioritizeIdleWake = true) as GitHubCodespaceOutcome.Failed
        assertEquals(10_000L, deferred.retryAfterMs)
        assertTrue(deferred.retryAllowed)
        assertEquals(1, api.getCalls)
        assertTrue(coordinator.ensureAvailable("other", "different-token") is GitHubCodespaceOutcome.Ready)
        elapsed = 12_000L
        assertTrue(coordinator.ensureAvailable("demo", "token") is GitHubCodespaceOutcome.Ready)
        assertEquals(3, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun idleMetadataReadCannotBypassCooldownLearnedDuringNormalWake() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(ArrayDeque(listOf(
            error(503, "Try later", mapOf("Retry-After" to "12")),
            Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))
        )))
        val coordinator = GitHubCodespaceCoordinator(api, nowMs = { elapsed })

        val failed = coordinator.ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertEquals(12_000L, failed.retryAfterMs)
        elapsed = 11_999L
        assertNull(coordinator.readIdleStatus("demo", "token"))
        assertEquals(1, api.getCalls)
        elapsed = 12_000L
        assertEquals("demo", coordinator.readIdleStatus("demo", "token")?.name)
        assertEquals(2, api.getCalls)
    }

    @Test
    fun successfulIdleMetadataReadCanSpendTheLastRequestInTheRateWindow() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(Response.success(
            GitHubCodespaceResponse(name = "demo", state = "Available"),
            headersOf("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "1012")
        ))))
        val coordinator = GitHubCodespaceCoordinator(api, nowMs = { 0L }, nowEpochMs = { 1_000_000L })

        assertEquals("demo", coordinator.readIdleStatus("demo", "token")?.name)
        val deferred = coordinator.ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertEquals(12_000L, deferred.retryAfterMs)
        assertTrue(deferred.retryAllowed)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun idleWakeDeadlineDuringStartIsNotAReadOnlyTimeout() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown", pending_operation = false))
        ))).apply { startDelayMs = 10_000L }
        val github = GitHubCodespaceCoordinator(api, nowMs = { testScheduler.currentTime })
        val wake = CodespaceWakeCoordinator(
            workerWake = { _, _ -> error("Direct mode does not call the Worker") },
            githubWake = { request, progress ->
                github.ensureAvailable(
                    request.codespaceName, request.token, request.maxWaitMs,
                    prioritizeIdleWake = request.prioritizeIdleWake, onProgress = progress
                )
            },
            nowMs = { testScheduler.currentTime }
        )
        val outcome = wake.ensureReady(
            CodespaceWakeRequest(CodespaceWakeMode.GITHUB_DIRECT, "demo", githubToken = "token"),
            maxWaitMs = 5_000L,
            prioritizeIdleWake = true
        ) as CodespaceWakeOutcome.TimedOut

        assertEquals(false, outcome.idlePreflightOnly)
        assertEquals(5_000L, testScheduler.currentTime)
        assertEquals(1, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun idlePriorityLeavesAnAvailableHostRunning() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))
        )))
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L })
            .ensureAvailable("demo", "token", prioritizeIdleWake = true) as GitHubCodespaceOutcome.Ready

        assertTrue(outcome.alreadyAvailable)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun idlePriorityOnlyStartsAfterMatchingStoppedStatus() = runTest {
        val api = FakeGitHubApi(
            ArrayDeque(listOf(Response.success(
                GitHubCodespaceResponse(name = "demo", state = "Shutdown", pending_operation = false)
            ))),
            ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))))
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L })
            .ensureAvailable("demo", "token", prioritizeIdleWake = true) as GitHubCodespaceOutcome.Ready

        assertEquals(false, outcome.alreadyAvailable)
        assertEquals(1, api.getCallsAtFirstStart)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun idlePriorityDefersWhenAStoppedHostMayHaveAPendingOperation() = runTest {
        for (pending in listOf(null, true)) {
            val api = FakeGitHubApi(ArrayDeque(listOf(
                Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown", pending_operation = pending))
            )))
            val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L })
                .ensureAvailable("demo", "token", prioritizeIdleWake = true, maxAttempts = 1)

            assertEquals(0, api.startCalls)
            assertEquals(1, api.getCalls)
            assertTrue(outcome is GitHubCodespaceOutcome.TimedOut && outcome.idlePreflightOnly)
        }
    }

    @Test
    fun aCallerCanKeepAStoppedCodespaceStoppedAndIsOnlyAskedThen() = runTest {
        for ((state, asked) in listOf("Shutdown" to 1, "Available" to 0)) {
            val api = FakeGitHubApi(ArrayDeque(listOf(
                Response.success(GitHubCodespaceResponse(name = "demo", state = state, pending_operation = false))
            )))
            var questions = 0
            val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }).ensureAvailable(
                "demo", "token", maxAttempts = 1, requireExactIdentity = true, mayStart = { questions++; false }
            )
            assertEquals(asked, questions)
            assertEquals(0, api.startCalls)
            assertEquals(GitHubStartProvenance.NO_START_SENT, outcome.startProvenance)
            assertEquals(state == "Available", outcome is GitHubCodespaceOutcome.Ready)
        }
    }

    @Test
    fun idlePriorityRejectsUnidentifiedStoppedStatusWithoutStarting() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(state = "Shutdown")))))
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L })
            .ensureAvailable("demo", "token", prioritizeIdleWake = true)

        assertTrue(outcome is GitHubCodespaceOutcome.Failed)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun runningCodespaceWithoutPendingOperationIsReady() = runTest {
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                listOf(Response.success(GitHubCodespaceResponse(state = "running", pending_operation = false)))
            )
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {}).ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(1, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun availableCodespaceWithPendingOperationIsPolledUntilSettled() = runTest {
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                listOf(
                    Response.success(GitHubCodespaceResponse(state = "Available", pending_operation = true)),
                    Response.success(GitHubCodespaceResponse(state = "Available", pending_operation = false))
                )
            )
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})
            .ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(2, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun stoppedCodespaceWithPendingOperationIsNotStartedAgain() = runTest {
        val api = FakeGitHubApi(ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(state = "Shutdown", pending_operation = true)),
            Response.success(GitHubCodespaceResponse(state = "Available", pending_operation = false))
        )))
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})
            .ensureAvailable("demo", "token")
        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(2, api.getCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun aStoppingCodespaceIsStartedSoonAfterItHasStopped() = runTest {
        val pauses = mutableListOf<Long>()
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf("ShuttingDown", "ShuttingDown", "Shutdown", "Available").map {
                Response.success(GitHubCodespaceResponse(name = "demo", state = it, pending_operation = false))
            }),
            startResponses = ArrayDeque(listOf(Response.success(202, GitHubCodespaceResponse(state = "Queued"))))
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = { pauses += it })
            .ensureAvailable("demo", "token")
        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(1, api.startCalls)
        assertEquals(3, api.getCallsAtFirstStart)
        assertEquals(listOf(1_500L, 1_500L), pauses.take(2))
    }

    @Test
    fun aStartThatAnotherRequestSentIsFollowedClosely() = runTest {
        val pauses = mutableListOf<Long>()
        val api = FakeGitHubApi(ArrayDeque(listOf("Queued", "Starting", "Available").map {
            Response.success(GitHubCodespaceResponse(name = "demo", state = it, pending_operation = false))
        }))
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = { pauses += it })
            .ensureAvailable("demo", "token")
        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(0, api.startCalls)
        assertEquals(listOf(1_500L, 1_500L), pauses)
    }

    @Test
    fun stoppedCodespaceStartsAfterItsPendingOperationClears() = runTest {
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf(
                Response.success(GitHubCodespaceResponse(state = "Stopped", pending_operation = true)),
                Response.success(GitHubCodespaceResponse(state = "Stopped", pending_operation = false)),
                Response.success(GitHubCodespaceResponse(state = "Available", pending_operation = false))
            )),
            startResponses = ArrayDeque(listOf(Response.success(202, GitHubCodespaceResponse(state = "Starting"))))
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})
            .ensureAvailable("demo", "token")
        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(3, api.getCalls)
        assertEquals(1, api.startCalls)
        assertEquals(2, api.getCallsAtFirstStart)
    }

    @Test
    fun lostStartResponseChecksStatusAndAcceptsAnAlreadyRunningCodespace() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(state = "Shutdown")),
            Response.success(GitHubCodespaceResponse(state = "Starting", pending_operation = true)),
            Response.success(GitHubCodespaceResponse(state = "Available", pending_operation = false))
        ))).apply { startIOException = java.io.IOException("response lost") }
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token")
        assertTrue(result is GitHubCodespaceOutcome.Ready)
        assertEquals(1, api.startCalls)
        assertEquals(3, api.getCalls)
    }

    @Test
    fun cancelledStartIoFailureDoesNotPollOrReturnARecoveryResult() = runTest {
        var returned = false
        val api = FakeGitHubApi(ArrayDeque(listOf(Response.success(GitHubCodespaceResponse(state = "Shutdown")))))
            .apply { startIOException = java.io.IOException("cancelled"); cancelBeforeStartIOException = true }
        val job = launch {
            GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {}).ensureAvailable("demo", "token")
            returned = true
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(false, returned)
        assertEquals(1, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun lostStartResponseDoesNotRepeatStartWhileStopped() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(ArrayDeque(List(3) {
            Response.success(GitHubCodespaceResponse(state = "Shutdown", pending_operation = false))
        })).apply { startIOException = java.io.IOException("response lost") }
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertTrue(result.controlPlaneUnavailable)
        assertEquals(3_000L, result.retryAfterMs)
        assertEquals(1, api.startCalls)
        assertEquals(3, api.getCalls)
        assertEquals(6_000L, elapsed)
    }

    @Test
    fun lostStartResponseStillHonorsStatusRateLimits() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(ArrayDeque(listOf(
            Response.success(GitHubCodespaceResponse(state = "Shutdown")),
            error(429, "rate limit", mapOf("Retry-After" to "120"))
        ))).apply { startIOException = java.io.IOException("response lost") }
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token") as GitHubCodespaceOutcome.Failed
        assertEquals(429, result.httpCode)
        assertEquals(120_000L, result.retryAfterMs)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun uncertainWorkerWakeNeverImmediatelyStartsStoppedCodespace() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(ArrayDeque(List(2) {
            Response.success(GitHubCodespaceResponse(state = "Shutdown", pending_operation = false))
        }))
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token", reconcileUncertainWorkerWake = true) as GitHubCodespaceOutcome.Failed
        assertTrue(result.retryAllowed)
        assertEquals(3_000L, result.retryAfterMs)
        assertEquals(0, api.startCalls)
        assertEquals(2, api.getCalls)
    }

    @Test
    fun startResponseWithPendingOperationIsNotReportedReadyEarly() = runTest {
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                listOf(Response.success(GitHubCodespaceResponse(state = "Shutdown"))) +
                    listOf(Response.success(GitHubCodespaceResponse(state = "Available", pending_operation = false)))
            ),
            startResponses = ArrayDeque(
                listOf(Response.success(202, GitHubCodespaceResponse(state = "Available", pending_operation = true)))
            )
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})
            .ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(2, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun matchingRunningStartResponseDoesNotAddAnotherPoll() = runTest {
        val stopped = GitHubCodespaceResponse(name = "demo", state = "Shutdown")
        val running = GitHubCodespaceResponse(name = "demo", state = "Running", pending_operation = false)
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf(Response.success(stopped), Response.success(running))),
            startResponses = ArrayDeque(listOf(Response.success(running)))
        )
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { 0L }, sleep = {})
            .ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(1, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun coldWakeWithShutdownReplyAndQueuedTransitionPollsUntilAvailableWithoutReposting() = runTest {
        val stopped = GitHubCodespaceResponse(name = "demo", state = "Shutdown", pending_operation = false)
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(listOf(
                Response.success(stopped),
                Response.success(stopped.copy(state = "Queued", pending_operation = true)),
                Response.success(stopped.copy(state = "Available"))
            )),
            startResponses = ArrayDeque(listOf(Response.success(stopped)))
        )
        var elapsed = 0L
        val outcome = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token", prioritizeIdleWake = true) as GitHubCodespaceOutcome.Ready
        assertEquals(false, outcome.alreadyAvailable)
        assertEquals(3, api.getCalls)
        assertEquals(1, api.startCalls)
        assertEquals(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS, outcome.startProvenance)
    }

    @Test
    fun shutdownCodespaceStartsOnceThenPollsUntilAvailable() = runTest {
        var elapsed = 0L
        val pollDelays = mutableListOf<Long>()
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                listOf(
                    Response.success(GitHubCodespaceResponse(state = "Shutdown")),
                    Response.success(GitHubCodespaceResponse(state = "Starting")),
                    Response.success(GitHubCodespaceResponse(state = "Available"))
                )
            ),
            startResponses = ArrayDeque(
                listOf(Response.success(202, GitHubCodespaceResponse(state = "Starting")))
            )
        )
        val coordinator = GitHubCodespaceCoordinator(
            api,
            nowMs = { elapsed },
            sleep = { pollDelays += it; elapsed += it }
        )

        val outcome = coordinator.ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(3, api.getCalls)
        assertEquals(1, api.startCalls)
        assertEquals(listOf(1_000L, 2_000L), pollDelays)
        assertEquals(3_000L, elapsed)
    }

    @Test
    fun nonReadyStartResponsesRespectRetryAfterBeforePolling() = runTest {
        val startResponses = listOf(
            Response.success(GitHubCodespaceResponse(state = "Starting"), headersOf("Retry-After", "12")),
            error(409, "Already transitioning", mapOf("Retry-After" to "12"))
        )
        for (startResponse in startResponses) {
            var elapsed = 0L
            val api = FakeGitHubApi(
                ArrayDeque(listOf(
                    Response.success(GitHubCodespaceResponse(state = "Shutdown")),
                    Response.success(GitHubCodespaceResponse(state = "Available"))
                )),
                ArrayDeque(listOf(startResponse))
            )
            val outcome = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
                .ensureAvailable("demo", "token")

            assertTrue(outcome is GitHubCodespaceOutcome.Ready)
            assertEquals(12_000L, elapsed)
            assertEquals(2, api.getCalls)
            assertEquals(1, api.startCalls)
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun acceptedStartPreservesDatedRetryAfterAcrossWakeDeadline() = runTest {
        val api = FakeGitHubApi(
            ArrayDeque(listOf(
                Response.success(GitHubCodespaceResponse(state = "Shutdown")),
                Response.success(GitHubCodespaceResponse(state = "Available"))
            )),
            ArrayDeque(listOf(Response.success(
                GitHubCodespaceResponse(state = "Starting"),
                headersOf("Retry-After", "Tue, 01 Jan 2030 00:01:30 GMT")
            )))
        )
        val github = GitHubCodespaceCoordinator(
            api,
            nowMs = { testScheduler.currentTime },
            nowEpochMs = { 1_893_456_000_000L + testScheduler.currentTime }
        )
        val coordinator = CodespaceWakeCoordinator(
            workerWake = { _, _ -> error("Worker must not be used in direct mode") },
            githubWake = { request, progress ->
                github.ensureAvailable("demo", "token", maxWaitMs = request.maxWaitMs, onProgress = progress)
            },
            nowMs = { testScheduler.currentTime }
        )
        val outcome = coordinator.ensureReady(
            CodespaceWakeRequest(CodespaceWakeMode.GITHUB_DIRECT, "demo", githubToken = "token"),
            maxWaitMs = 5_000L
        ) as CodespaceWakeOutcome.TimedOut

        assertEquals(5_000L, testScheduler.currentTime)
        assertEquals(85_000L, outcome.retryAfterMs)
        assertNull(github.readIdleStatus("demo", "token"))
        assertEquals(1, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun transientStartServerErrorIsReconciledWithoutRetryingTheStartPost() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                listOf(
                    Response.success(GitHubCodespaceResponse(state = "Shutdown")),
                    Response.success(GitHubCodespaceResponse(state = "Shutdown")),
                    Response.success(GitHubCodespaceResponse(state = "Available"))
                )
            ),
            startResponses = ArrayDeque(
                listOf(
                    error(503, "temporarily unavailable"),
                    Response.success(202, GitHubCodespaceResponse(state = "Starting"))
                )
            )
        )
        val coordinator = GitHubCodespaceCoordinator(
            api,
            nowMs = { elapsed },
            sleep = { elapsed += it }
        )

        val outcome = coordinator.ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Ready)
        assertEquals(3, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun retryNowAfterAnUncertainStartOnlyRepeatsStatusChecks() = runTest {
        val api = FakeGitHubApi(
            ArrayDeque(listOf(
                Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown", pending_operation = false)),
                Response.success(GitHubCodespaceResponse(name = "demo", state = "Shutdown")),
                Response.success(GitHubCodespaceResponse(name = "demo", state = "Available"))
            )),
            ArrayDeque(listOf(error(503, "Try again", mapOf("Retry-After" to "0"))))
        )
        var elapsed = 0L
        val result = GitHubCodespaceCoordinator(api, nowMs = { elapsed }, sleep = { elapsed += it })
            .ensureAvailable("demo", "token", prioritizeIdleWake = true)

        assertTrue(result is GitHubCodespaceOutcome.Ready)
        assertEquals(3, api.getCalls)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun uncertainStartServerErrorFailsWithoutRepeatingTheStartPost() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                List(3) { Response.success(GitHubCodespaceResponse(state = "Shutdown")) }
            ),
            startResponses = ArrayDeque(
                List(3) { error(503, "temporarily unavailable") }
            )
        )
        val coordinator = GitHubCodespaceCoordinator(
            api,
            nowMs = { elapsed },
            sleep = { elapsed += it }
        )

        val outcome = coordinator.ensureAvailable("demo", "token")

        assertTrue(outcome is GitHubCodespaceOutcome.Failed)
        assertTrue((outcome as GitHubCodespaceOutcome.Failed).controlPlaneUnavailable)
        assertEquals(null, outcome.httpCode)
        assertTrue(outcome.message.contains("HTTP 503"))
        assertEquals(1, api.startCalls)
    }

    @Test
    fun authenticationAndQuotaFailuresAreNotReportedAsNetworkOutages() = runTest {
        val unauthorized = GitHubCodespaceCoordinator(
            FakeGitHubApi(ArrayDeque(listOf(error(401, "invalid token")))),
            nowMs = { 0L },
            sleep = {}
        ).ensureAvailable("demo", "bad")
        val quota = GitHubCodespaceCoordinator(
            FakeGitHubApi(ArrayDeque(listOf(error(402, "quota")))),
            nowMs = { 0L },
            sleep = {}
        ).ensureAvailable("demo", "token")

        assertTrue(unauthorized is GitHubCodespaceOutcome.Failed)
        assertEquals(false, (unauthorized as GitHubCodespaceOutcome.Failed).controlPlaneUnavailable)
        assertEquals(401, unauthorized.httpCode)
        assertTrue((quota as GitHubCodespaceOutcome.Failed).message.contains("quota", ignoreCase = true))
        assertEquals(402, quota.httpCode)
    }

    @Test
    fun transitionalStateTimesOutWithoutRepeatedStartRequests() = runTest {
        var elapsed = 0L
        val api = FakeGitHubApi(
            getResponses = ArrayDeque(
                listOf(Response.success(GitHubCodespaceResponse(state = "Shutdown"))) +
                    List(10) { Response.success(GitHubCodespaceResponse(state = "Starting")) }
            ),
            startResponses = ArrayDeque(
                listOf(Response.success(202, GitHubCodespaceResponse(state = "Starting")))
            )
        )
        val coordinator = GitHubCodespaceCoordinator(
            api,
            nowMs = { elapsed },
            sleep = { elapsed += it }
        )

        val outcome = coordinator.ensureAvailable("demo", "token", maxWaitMs = 6_000L, maxAttempts = 10)

        assertTrue(outcome is GitHubCodespaceOutcome.TimedOut)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun autoModeFallsBackToDirectOnlyWhenWorkerControlPlaneIsUnavailable() = runTest {
        var workerCalls = 0
        var githubCalls = 0
        val coordinator = CodespaceWakeCoordinator(
            workerWake = { _, _ ->
                workerCalls++
                WorkerRouteOutcome.Failed("offline", controlPlaneUnavailable = true)
            },
            githubWake = { _, _ ->
                githubCalls++
                GitHubCodespaceOutcome.Ready(GitHubCodespaceResponse(state = "Available"))
            }
        )

        val outcome = coordinator.ensureReady(
            CodespaceWakeRequest(
                mode = CodespaceWakeMode.AUTO,
                githubCodespaceName = "demo",
                workerBaseUrls = listOf("https://worker.example"),
                workerSecret = "wake",
                githubToken = "token"
            )
        )

        assertTrue(outcome is CodespaceWakeOutcome.Ready)
        assertEquals(WakeControlBackend.GITHUB_DIRECT, (outcome as CodespaceWakeOutcome.Ready).backend)
        assertEquals(1, workerCalls)
        assertEquals(1, githubCalls)
    }

    @Test
    fun selectorHonorsExplicitBackendModes() {
        assertEquals(
            listOf(WakeControlBackend.WORKER, WakeControlBackend.GITHUB_DIRECT),
            WakeBackendSelector.order(CodespaceWakeMode.AUTO, true, true)
        )
        assertEquals(
            listOf(WakeControlBackend.GITHUB_DIRECT),
            WakeBackendSelector.order(CodespaceWakeMode.GITHUB_DIRECT, true, true)
        )
        assertTrue(WakeBackendSelector.order(CodespaceWakeMode.WORKER, false, true).isEmpty())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun wakeDeadlineIncludesTimeAlreadySpentOnWorkerBeforeDirectFallback() = runTest {
        var directCancelled = false
        val coordinator = CodespaceWakeCoordinator(
            workerWake = { _, _ ->
                kotlinx.coroutines.delay(400L)
                WorkerRouteOutcome.Failed("offline", controlPlaneUnavailable = true)
            },
            githubWake = { _, progress ->
                progress(GitHubCodespaceProgress(GitHubCodespacePhase.WAITING, "waiting", 1))
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    directCancelled = true
                }
            }
        )
        val result = coordinator.ensureReady(
            CodespaceWakeRequest(
                CodespaceWakeMode.AUTO, "demo",
                workerBaseUrls = listOf("https://worker.example"),
                workerSecret = "wake", githubToken = "token"
            ),
            maxWaitMs = 500L
        )
        assertTrue(result is CodespaceWakeOutcome.TimedOut)
        assertEquals(WakeControlBackend.GITHUB_DIRECT, (result as CodespaceWakeOutcome.TimedOut).backend)
        assertTrue(directCancelled)
        assertEquals(500L, testScheduler.currentTime)
    }

    private companion object {
        fun error(code: Int, message: String, headers: Map<String, String> = emptyMap()): Response<GitHubCodespaceResponse> {
            val body = "{\"message\":\"$message\"}"
                .toResponseBody("application/json".toMediaType())
            val response = okhttp3.Response.Builder()
                .request(okhttp3.Request.Builder().url("https://api.github.com/user/codespaces/demo").build())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(code)
                .message("API response")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
            return Response.error(body, response)
        }
    }
}
