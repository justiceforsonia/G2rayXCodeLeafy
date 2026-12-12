package com.g2ray.client.vpn

import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.confirmsStoppedCodespace
import java.text.SimpleDateFormat
import java.util.Locale

internal data class IdleWakeTarget(val lifecycleToken: Long, val accountId: String, val codespaceName: String)

/** A monotonic estimate from GitHub metadata, not a scheduled alarm or a start deadline. */
internal class CodespaceIdleWakeTimer {
    private data class Estimate(
        val lastUsedMs: Long,
        val minutes: Int,
        val dueMs: Long,
        val provisional: Boolean = false,
        var claimed: Boolean = false,
        var dueProbeClaimed: Boolean = false,
        var refreshRequested: Boolean = false,
        var lastFailureStatusCheckMs: Long? = null
    )

    private var target: IdleWakeTarget? = null
    private var estimate: Estimate? = null
    private var readAttempts = 0
    private var retryAtMs: Long? = null

    @Synchronized
    fun clear() {
        target = null
        estimate = null
        readAttempts = 0
        retryAtMs = null
    }

    @Synchronized
    fun canObserve(requested: IdleWakeTarget, elapsedMs: Long): Boolean =
        target != requested || needsRefresh(elapsedMs)

    @Synchronized
    fun beginObservation(requested: IdleWakeTarget, elapsedMs: Long): Boolean {
        if (!canObserve(requested, elapsedMs)) return false
        if (target == requested) {
            estimate?.refreshRequested = true
        } else {
            clear()
            target = requested
        }
        // A null, malformed or stale response never reaches the success path.
        // Retry only on existing healthy route ticks, not via alarms or new jobs.
        retryAtMs = when (++readAttempts) {
            1 -> elapsedMs + 30_000L
            2 -> elapsedMs + 120_000L
            else -> null
        }
        return true
    }

    @Synchronized
    fun needsRefresh(elapsedMs: Long): Boolean =
        retryAtMs?.let { elapsedMs >= it } == true ||
            estimate?.let { elapsedMs >= it.dueMs && !it.refreshRequested } == true

    @Synchronized
    fun isNear(elapsedMs: Long): Boolean =
        estimate?.let { !it.claimed && elapsedMs - it.dueMs in -WINDOW_MS..WINDOW_MS } == true

    @Synchronized
    fun confirmedRemainingMs(requested: IdleWakeTarget, elapsedMs: Long): Long? =
        estimate?.takeIf { target == requested && !it.provisional }?.let { it.dueMs - elapsedMs }

    /** Advance one ordinary health check to the first monitor tick at the estimate. No wake is claimed. */
    @Synchronized
    fun claimDueRouteProbe(elapsedMs: Long): Boolean {
        val current = estimate ?: return false
        if (current.dueProbeClaimed || elapsedMs < current.dueMs || !isNear(elapsedMs)) return false
        current.dueProbeClaimed = true
        return true
    }

    @Synchronized
    fun beginFailureStatusCheck(requested: IdleWakeTarget, elapsedMs: Long): Boolean {
        val current = estimate ?: return false
        if (target != requested || !isNear(elapsedMs) ||
            current.lastFailureStatusCheckMs?.let { elapsedMs - it < FAILURE_STATUS_CHECK_INTERVAL_MS } == true
        ) return false
        current.lastFailureStatusCheckMs = elapsedMs
        return true
    }

    @Synchronized
    fun confirmsShutdown(requested: IdleWakeTarget, status: GitHubCodespaceResponse?, elapsedMs: Long): Boolean =
        target == requested && isNear(elapsedMs) && status.confirmsStoppedCodespace(requested.codespaceName)

    @Synchronized
    fun observe(requested: IdleWakeTarget, status: GitHubCodespaceResponse, wallMs: Long, elapsedMs: Long) {
        if (status.name != requested.codespaceName || status.pending_operation == true ||
            status.state?.trim()?.lowercase() !in setOf("available", "running")
        ) return
        val minutes = status.idle_timeout_minutes?.takeIf { it in 5..240 } ?: return
        val timestamp = status.last_used_at?.let(TIMESTAMP::matchEntire) ?: return
        val lastUsed = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply {
            isLenient = false
        }.let { format ->
            // Fractions are immaterial to the minute-scale window. Accept both UTC and signed offsets.
            runCatching { format.parse(timestamp.groupValues[1] + timestamp.groupValues[2])?.time }.getOrNull()
        } ?: return
        if (lastUsed !in 1..wallMs) return
        if (target != requested) beginObservation(requested, elapsedMs)
        val previous = estimate
        if (previous != null && lastUsed < previous.lastUsedMs) return
        if (previous?.provisional == true && lastUsed == previous.lastUsedMs) return
        retryAtMs = null
        readAttempts = 0
        if (previous != null && lastUsed == previous.lastUsedMs) {
            // Do not re-arm this window or move it on a wall-clock correction.
            estimate = previous.copy(minutes = minutes, dueMs = previous.dueMs + (minutes - previous.minutes) * 60_000L)
            return
        }
        val dueMs = elapsedMs + (minutes * 60_000L - (wallMs - lastUsed))
        estimate = Estimate(lastUsed, minutes, dueMs)
    }

    @Synchronized
    fun isInStandbyPrewarmWindow(requested: IdleWakeTarget, elapsedMs: Long): Boolean {
        val current = estimate ?: return false
        if (target != requested || current.claimed) return false
        val remainingMs = current.dueMs - elapsedMs
        return remainingMs in -STANDBY_PREWARM_GRACE_MS..STANDBY_PREWARM_LEAD_MS
    }

    /** An estimate alone must never authorize stopping an active developer session. */
    @Synchronized
    fun confirmsIdleWindow(
        requested: IdleWakeTarget,
        status: GitHubCodespaceResponse?,
        wallMs: Long,
        elapsedMs: Long
    ): Boolean {
        if (status?.pending_operation != false || !isInStandbyPrewarmWindow(requested, elapsedMs)) return false
        val fresh = CodespaceIdleWakeTimer()
        fresh.observe(requested, status, wallMs, elapsedMs)
        val observed = fresh.estimate ?: return false
        val current = estimate ?: return false
        if (current.provisional && observed.lastUsedMs > current.lastUsedMs && observed.minutes == current.minutes) {
            // Both early post-restart reads can miss. Reuse this already-required
            // live read; newer activity outside the window only moves the timer.
            estimate = observed
            retryAtMs = null
            readAttempts = 0
            return fresh.isInStandbyPrewarmWindow(requested, elapsedMs)
        }
        return !current.provisional && observed.lastUsedMs == current.lastUsedMs && observed.minutes == current.minutes &&
            fresh.isInStandbyPrewarmWindow(requested, elapsedMs)
    }

    @Synchronized
    fun resetForFreshCycle(
        requested: IdleWakeTarget,
        status: GitHubCodespaceResponse,
        wallMs: Long,
        elapsedMs: Long
    ) {
        val previous = estimate?.takeIf { target == requested }
        val minutes = status.idle_timeout_minutes?.takeIf { it in 5..240 } ?: previous?.minutes ?: DEFAULT_IDLE_MINUTES
        clear()
        beginObservation(requested, elapsedMs)
        // An Available response may still describe the pre-restart session.
        // Preserve its timestamp as a floor, never as permission to stop again.
        estimate = Estimate(
            lastUsedMs = previous?.lastUsedMs ?: 0L,
            minutes = minutes,
            dueMs = elapsedMs + minutes * 60_000L,
            provisional = true
        )
        observe(requested, status, wallMs, elapsedMs)
    }

    @Synchronized
    fun claimIfNear(requested: IdleWakeTarget, elapsedMs: Long): Boolean {
        val current = estimate ?: return false
        if (target != requested || !isNear(elapsedMs)) return false
        current.claimed = true
        return true
    }

    private companion object {
        val TIMESTAMP = Regex("""(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.\d{1,9})?(Z|[+-]\d\d:\d\d)""")
        const val WINDOW_MS = 5 * 60_000L
        const val FAILURE_STATUS_CHECK_INTERVAL_MS = 15_000L
        const val STANDBY_PREWARM_LEAD_MS = 3 * 60_000L
        const val STANDBY_PREWARM_GRACE_MS = 60_000L
        const val DEFAULT_IDLE_MINUTES = 89
    }
}
