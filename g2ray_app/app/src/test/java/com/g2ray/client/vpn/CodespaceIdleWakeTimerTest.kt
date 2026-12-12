package com.g2ray.client.vpn

import com.g2ray.client.network.GitHubCodespaceResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodespaceIdleWakeTimerTest {
    private val target = IdleWakeTarget(1, "account", "fixture-space")
    private val initialStatus = GitHubCodespaceResponse(
        name = target.codespaceName,
        state = "Available",
        last_used_at = "2030-01-01T03:30:00.123+03:30",
        idle_timeout_minutes = 89
    )
    private val wallMs = 1_893_456_000_000L
    private val elapsedMs = 12_000L
    private val minuteMs = 60_000L
    private val due = elapsedMs + 89 * minuteMs

    private fun timer() = CodespaceIdleWakeTimer().apply {
        observe(target, initialStatus, wallMs, elapsedMs)
    }

    @Test
    fun unavailableMetadataRetriesOnHealthyTicksOnlyAndStopsAfterSuccessOrBudget() {
        val timer = CodespaceIdleWakeTimer()
        assertTrue(timer.beginObservation(target, elapsedMs))
        assertFalse(timer.needsRefresh(elapsedMs + 29_999L))
        assertFalse(timer.beginObservation(target, elapsedMs + 1L))
        val retry = elapsedMs + 30_000L
        assertTrue(timer.needsRefresh(retry))
        assertTrue(timer.beginObservation(target, retry))
        timer.observe(target, initialStatus.copy(pending_operation = true), wallMs + 30_000L, retry)
        assertFalse(timer.needsRefresh(retry + 30_000L))
        assertTrue(timer.beginObservation(target, retry + 120_000L))
        assertFalse(timer.needsRefresh(due))
        assertFalse(timer.claimIfNear(target, due))
        timer.clear()
        assertFalse(timer.needsRefresh(due))
        assertTrue(timer.beginObservation(target, elapsedMs))
        assertTrue(timer.beginObservation(target, retry))
        timer.observe(target, initialStatus, wallMs + 30_000L, retry)
        assertFalse(timer.needsRefresh(retry + 120_000L))
        assertTrue(timer.isNear(due))
    }

    @Test
    fun missedDueRefreshCanRecoverNewActivityWithoutRearmingTheOldWindow() {
        val timer = timer()
        assertTrue(timer.beginObservation(target, due))
        assertTrue(timer.claimIfNear(target, due))
        assertTrue(timer.beginObservation(target, due + 30_000L))
        val fresh = initialStatus.copy(last_used_at = "2030-01-01T01:20:00Z")
        timer.observe(target, fresh, wallMs + 89 * minuteMs + 30_000L, due + 30_000L)
        assertFalse(timer.isNear(due))
        assertTrue(timer.isNear(due + 80 * minuteMs))
    }

    @Test
    fun staleRestartTimestampCannotAuthorizeAnotherResetAndNewEvidenceCanCorrectTheEstimate() {
        val timer = timer()
        val previous = initialStatus.copy(pending_operation = false)
        val reset = due - minuteMs
        val resetWall = wallMs + 88 * minuteMs
        timer.resetForFreshCycle(target, previous, resetWall, reset)
        assertNull(timer.confirmedRemainingMs(target, reset))
        assertFalse(timer.confirmsIdleWindow(target, previous, resetWall, reset))
        assertFalse(timer.isNear(reset))
        assertTrue(timer.beginObservation(target, reset + 30_000L))
        timer.observe(target, previous, resetWall + 30_000L, reset + 30_000L)
        assertFalse(timer.isNear(reset))
        val fresh = previous.copy(last_used_at = "2030-01-01T01:27:55Z")
        assertTrue(timer.beginObservation(target, reset + 150_000L))
        timer.observe(target, fresh, resetWall + 150_000L, reset + 150_000L)
        val later = 86 * minuteMs
        assertEquals(175_000L, timer.confirmedRemainingMs(target, reset + later))
        assertNull(timer.confirmedRemainingMs(target.copy(lifecycleToken = 2L), reset + later))
        assertTrue(timer.confirmsIdleWindow(target, fresh, resetWall + later, reset + later))
        assertFalse(timer.confirmsIdleWindow(target, previous, resetWall + later, reset + later))
    }

    @Test
    fun liveConfirmationCanRecoverAfterBothPostRestartReadsMissed() {
        val timer = timer()
        val old = initialStatus.copy(pending_operation = false)
        val reset = due - minuteMs
        val resetWall = wallMs + 88 * minuteMs
        timer.resetForFreshCycle(target, old, resetWall, reset)
        assertTrue(timer.beginObservation(target, reset + 30_000L))
        timer.observe(target, old, resetWall + 30_000L, reset + 30_000L)
        assertTrue(timer.beginObservation(target, reset + 150_000L))
        val later = 86 * minuteMs
        val now = reset + later
        val fresh = old.copy(last_used_at = "2030-01-01T01:27:55Z")
        fun confirm(status: GitHubCodespaceResponse) =
            timer.confirmsIdleWindow(target, status, resetWall + later, now)
        assertFalse(timer.needsRefresh(now))
        assertNull(timer.confirmedRemainingMs(target, now))
        assertFalse(confirm(old))
        assertFalse(confirm(fresh.copy(pending_operation = null)))
        assertFalse(confirm(fresh.copy(pending_operation = true)))
        assertFalse(confirm(fresh.copy(name = "other")))
        assertFalse(confirm(fresh.copy(state = "Starting")))
        assertFalse(confirm(fresh.copy(idle_timeout_minutes = 88)))
        assertNull(timer.confirmedRemainingMs(target, now))
        assertTrue(confirm(fresh))
        assertEquals(175_000L, timer.confirmedRemainingMs(target, now))
        assertTrue(confirm(fresh))
        assertFalse(confirm(old))
        assertTrue(timer.claimIfNear(target, now))
        assertFalse(confirm(fresh))
    }

    @Test
    fun newerDeveloperActivityRebasesProvisionalWindowWithoutAuthorizingAStop() {
        val timer = timer()
        val reset = due - minuteMs
        val resetWall = wallMs + 88 * minuteMs
        timer.resetForFreshCycle(target, initialStatus, resetWall, reset)
        val later = 86 * minuteMs
        val recent = initialStatus.copy(last_used_at = "2030-01-01T02:53:00Z", pending_operation = false)
        assertFalse(timer.confirmsIdleWindow(target, recent, resetWall + later, reset + later))
        assertFalse(timer.isInStandbyPrewarmWindow(target, reset + later))
        assertEquals(88 * minuteMs, timer.confirmedRemainingMs(target, reset + later))
        assertFalse(timer.needsRefresh(reset + later))
    }

    @Test
    fun staleLocalEstimateCannotAuthorizeAStopAfterActivityOrAnAmbiguousRead() {
        val timer = timer()
        val confirmed = initialStatus.copy(pending_operation = false)
        val now = due - 2 * minuteMs
        fun accepted(status: GitHubCodespaceResponse?) =
            timer.confirmsIdleWindow(target, status, wallMs + now - elapsedMs, now)
        assertTrue(accepted(confirmed))
        assertFalse(accepted(null))
        assertFalse(accepted(initialStatus))
        assertFalse(accepted(confirmed.copy(name = "different")))
        assertFalse(accepted(confirmed.copy(last_used_at = null)))
        assertFalse(accepted(confirmed.copy(pending_operation = true)))
        assertFalse(accepted(confirmed.copy(state = "ShuttingDown")))
        assertFalse(accepted(confirmed.copy(idle_timeout_minutes = 90)))
        assertFalse(accepted(confirmed.copy(last_used_at = "2030-01-01T01:26:55Z")))
        assertTrue(timer.claimIfNear(target, now))
        assertFalse(accepted(confirmed))
    }

    @Test
    fun estimatesTheWindowUsingElapsedTimeAndClaimsItOnlyOnce() {
        val timer = timer()
        assertFalse(timer.claimIfNear(target, due - 5 * minuteMs - 1))
        assertTrue(timer.claimIfNear(target, due - 5 * minuteMs))
        assertFalse(timer.claimIfNear(target, due))
        assertTrue(timer().claimIfNear(target, due + 5 * minuteMs))
        assertFalse(timer().claimIfNear(target, due + 5 * minuteMs + 1))
    }

    @Test
    fun dueRouteProbeAdvancesOneCheckWithoutConsumingWakeOrRearmingOnSameStatus() {
        val timer = timer()
        assertFalse(timer.claimDueRouteProbe(due - 1))
        assertTrue(timer.claimDueRouteProbe(due))
        assertFalse(timer.claimDueRouteProbe(due + 5_000L))
        timer.observe(target, initialStatus, wallMs + 89 * minuteMs, due)
        assertFalse(timer.claimDueRouteProbe(due + 10_000L))
        assertTrue(timer.claimIfNear(target, due + 10_000L))
        timer.observe(target, initialStatus.copy(last_used_at = "2030-01-01T00:10:00Z"), wallMs + 89 * minuteMs, due)
        assertTrue(timer.claimDueRouteProbe(due + 10 * minuteMs))
        assertFalse(timer().claimDueRouteProbe(due + 5 * minuteMs + 1))
        assertFalse(timer().apply { claimIfNear(target, due) }.claimDueRouteProbe(due))
        assertFalse(timer().apply { clear() }.claimDueRouteProbe(due))
    }

    @Test
    fun healthyTunnelCanRefreshOnceAndNewActivityMovesTheWindow() {
        val timer = timer()
        assertFalse(timer.beginObservation(target, due - 1))
        assertTrue(timer.needsRefresh(due))
        assertTrue(timer.beginObservation(target, due))
        timer.observe(target, initialStatus, wallMs + 89 * minuteMs, due)
        assertFalse(timer.needsRefresh(due))
        assertFalse(timer.beginObservation(target, due + 5 * minuteMs))

        val newActivity = initialStatus.copy(last_used_at = "2030-01-01T00:10:00Z")
        timer.observe(target, newActivity, wallMs + 89 * minuteMs, due)
        assertFalse(timer.claimIfNear(target, due))
        assertTrue(timer.claimIfNear(target, due + 10 * minuteMs))
    }

    @Test
    fun sameOrOlderEvidenceDoesNotMoveOrRearmAConsumedWindow() {
        val timer = timer()
        timer.observe(target, initialStatus, wallMs + 60 * minuteMs, elapsedMs)
        assertFalse(timer.isNear(due - 60 * minuteMs))
        assertTrue(timer.claimIfNear(target, due))
        timer.observe(target, initialStatus, wallMs + 89 * minuteMs, due)
        timer.observe(target, initialStatus.copy(last_used_at = "2029-12-31T23:59:00Z"), wallMs + 89 * minuteMs, due)
        assertFalse(timer.claimIfNear(target, due))
    }

    @Test
    fun anotherAccountOrTunnelGenerationCannotUseTheEstimate() {
        val timer = timer()
        assertFalse(timer.claimIfNear(target.copy(codespaceName = "elsewhere"), due))
        assertFalse(timer.claimIfNear(target.copy(accountId = "another-account"), due))
        val nextTunnel = target.copy(lifecycleToken = 2)
        assertFalse(timer.claimIfNear(nextTunnel, due))
        assertTrue(timer.beginObservation(nextTunnel, due))
        assertFalse(timer.claimIfNear(target, due))
    }

    @Test
    fun failedProbeStatusReadsAreThrottledWithinTheUnclaimedWindow() {
        val timer = timer()
        assertFalse(timer.beginFailureStatusCheck(target, due - 5 * minuteMs - 1))
        assertFalse(timer.beginFailureStatusCheck(target.copy(accountId = "other"), due))
        assertTrue(timer.beginFailureStatusCheck(target, due))
        assertFalse(timer.beginFailureStatusCheck(target, due + 14_999L))
        assertTrue(timer.beginFailureStatusCheck(target, due + 15_000L))
        assertTrue(timer.claimIfNear(target, due + 15_000L))
        assertFalse(timer.beginFailureStatusCheck(target, due + 30_000L))
    }

    @Test
    fun onlyMatchingNonPendingStoppedStatusCanAccelerateRecovery() {
        val timer = timer()
        assertTrue(timer.beginFailureStatusCheck(target, due))
        val stopped = initialStatus.copy(state = "Shutdown", pending_operation = false)
        assertTrue(timer.confirmsShutdown(target, stopped, due))
        assertTrue(timer.confirmsShutdown(target, stopped.copy(state = " stopped "), due))
        assertFalse(timer.confirmsShutdown(target, null, due))
        assertFalse(timer.confirmsShutdown(target, stopped.copy(name = "unrelated"), due))
        assertFalse(timer.confirmsShutdown(target, stopped.copy(pending_operation = true), due))
        assertFalse(timer.confirmsShutdown(target, stopped.copy(pending_operation = null), due))
        assertFalse(timer.confirmsShutdown(target, initialStatus, due))
        assertFalse(timer.confirmsShutdown(target, stopped.copy(state = "ShuttingDown"), due))
        assertFalse(timer.confirmsShutdown(target.copy(lifecycleToken = 2), stopped, due))
        assertFalse(timer.confirmsShutdown(target, stopped, due + 5 * minuteMs + 1))
        timer.observe(target, initialStatus.copy(last_used_at = "2030-01-01T00:10:00Z"),
            wallMs + 89 * minuteMs, due)
        assertFalse(timer.confirmsShutdown(target, stopped, due))
        assertTrue(timer.beginFailureStatusCheck(target, due + 10 * minuteMs))
    }

    @Test
    fun missingMismatchedAndInvalidMetadataDoesNotArmWake() {
        for (status in listOf(
            initialStatus.copy(name = null),
            initialStatus.copy(state = "Shutdown"),
            initialStatus.copy(pending_operation = true),
            initialStatus.copy(idle_timeout_minutes = 241),
            initialStatus.copy(idle_timeout_minutes = null),
            initialStatus.copy(last_used_at = "2030-02-30T00:00:00Z"),
            initialStatus.copy(last_used_at = "2030-01-01T00:01:00Z")
        )) {
            val timer = CodespaceIdleWakeTimer()
            assertTrue(timer.beginObservation(target, elapsedMs))
            timer.observe(target, status, wallMs, elapsedMs)
            assertFalse(timer.claimIfNear(target, due))
        }
    }
}
