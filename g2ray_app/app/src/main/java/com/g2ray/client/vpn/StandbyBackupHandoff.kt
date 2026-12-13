package com.g2ray.client.vpn

import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.G2RayAccount
import com.g2ray.client.model.G2RayApiKey
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.Transport
import com.g2ray.client.network.GitHubCodespaceOutcome
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.confirmsStoppedCodespace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class StandbyBackupPhase {
    IDLE,
    PREWARMING_BACKUP,
    ACTIVE_ON_BACKUP,
    RESETTING_PRIMARY,
    RESTORING_PRIMARY
}

internal enum class BackupOrigin {
    STARTED_BY_HANDOFF,
    PRE_EXISTING
}

internal enum class PrimaryResetFailureStage {
    SHUTDOWN_NOT_CONFIRMED,
    WAKE_FAILED,
    IDENTITY_MISMATCH,
    ENDPOINT_NOT_READY
}

internal data class PrimaryResetDiagnostics(
    val stopAttempts: Int = 0,
    val lastObservedState: String? = null,
    val shutdownConfirmed: Boolean = false,
    val elapsedMs: Long = 0L,
    val httpCode: Int? = null
)

internal sealed class PrimaryResetOutcome {
    data class Ready(
        val response: GitHubCodespaceResponse,
        val diagnostics: PrimaryResetDiagnostics = PrimaryResetDiagnostics(shutdownConfirmed = true)
    ) : PrimaryResetOutcome()

    data class Failed(
        val stage: PrimaryResetFailureStage,
        val detail: String,
        val diagnostics: PrimaryResetDiagnostics = PrimaryResetDiagnostics()
    ) : PrimaryResetOutcome()

    data class Cancelled(
        val diagnostics: PrimaryResetDiagnostics = PrimaryResetDiagnostics()
    ) : PrimaryResetOutcome()
}

internal sealed class BackupPreparationOutcome {
    data class Ready(
        val origin: BackupOrigin
    ) : BackupPreparationOutcome()

    data object NotStarted : BackupPreparationOutcome()

    data class StartedButEndpointUnavailable(
        val detail: String = "",
        val origin: BackupOrigin
    ) : BackupPreparationOutcome()

    /**
     * Start POST had an ambiguous outcome (network error, 5xx, 409, or unconfirmed response).
     * Fail-safe ownership: NEVER stop a backup whose start provenance is ambiguous.
     */
    data class FailedWithUnknownStartOutcome(val detail: String = "") : BackupPreparationOutcome()

    data class Cancelled(val startConfirmedByHandoff: Boolean) : BackupPreparationOutcome()
}

internal data class PrimaryResetCallbacks(
    val stopPrimary: suspend () -> Boolean,
    val readStatus: suspend () -> GitHubCodespaceResponse?,
    val wakePrimary: suspend (maxWaitMs: Long) -> GitHubCodespaceOutcome,
    val waitEndpointReady: suspend (maxWaitMs: Long) -> Boolean,
    val isStillCurrent: () -> Boolean,
    val nowMs: () -> Long,
    val delayMs: suspend (Long) -> Unit
)

internal data class BackupStopCallbacks(
    val stopBackup: suspend () -> Boolean,
    val readStatus: suspend () -> GitHubCodespaceResponse?,
    val nowMs: () -> Long,
    val delayMs: suspend (Long) -> Unit
)

// GitHub can take more than a minute to finish shutting down. Allow for
// that tail without increasing the normal first-check latency or reposting.
private const val SHUTDOWN_CONFIRM_MS = 120_000L
private const val STOP_POST_TIMEOUT_MS = 15_000L

// Keep the rest of the shared deadline for status reads even when a POST
// reaches the provider but its response is lost. Never replay the mutation.
private suspend fun sendStopOnce(remainingMs: Long, stop: suspend () -> Boolean): Boolean =
    try {
        withTimeoutOrNull(minOf(remainingMs, STOP_POST_TIMEOUT_MS)) { stop() } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

private fun nextStopPollMs(nowMs: Long, deadlineMs: Long): Long {
    val remaining = (deadlineMs - nowMs).coerceAtLeast(0L)
    val interval = when {
        remaining > SHUTDOWN_CONFIRM_MS - 15_000L -> 1_500L
        remaining > SHUTDOWN_CONFIRM_MS - 60_000L -> 3_000L
        else -> 5_000L
    }
    return minOf(interval, remaining)
}

/**
 * Pure, deterministic state machine for confirming that a standby backup Codespace
 * reached terminal shutdown (`Shutdown` / `Stopped` with `pending_operation == false`
 * and exact Codespace identity).
 */
internal object StandbyBackupShutdownCoordinator {
    const val STOP_CONFIRM_TIMEOUT_MS = SHUTDOWN_CONFIRM_MS

    suspend fun stopAndConfirm(
        expectedCodespaceName: String,
        callbacks: BackupStopCallbacks
    ): Boolean {
        val expected = expectedCodespaceName.trim()
        if (expected.isEmpty()) return false
        val deadline = callbacks.nowMs() + STOP_CONFIRM_TIMEOUT_MS

        sendStopOnce(deadline - callbacks.nowMs(), callbacks.stopBackup)
        while (callbacks.nowMs() < deadline) {
            val remaining = deadline - callbacks.nowMs()
            val status = try {
                withTimeoutOrNull(remaining) { callbacks.readStatus() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (callbacks.nowMs() >= deadline) break
            if (status.confirmsStoppedCodespace(expected)) return true
            if (status?.name != null && status.name != expected) return false
            callbacks.delayMs(nextStopPollMs(callbacks.nowMs(), deadline))
        }
        return false
    }
}

/**
 * Pure, deterministic state machine for resetting a primary Codespace's 89-minute
 * idle cycle while live VPN traffic runs on the standby backup.
 */
internal object PrimaryCodespaceResetCoordinator {
    const val STOP_CONFIRM_TIMEOUT_MS = SHUTDOWN_CONFIRM_MS
    const val WAKE_BUDGET_MS = 120_000L
    const val ENDPOINT_BUDGET_MS = 35_000L
    const val TOTAL_RESET_BUDGET_MS = STOP_CONFIRM_TIMEOUT_MS + WAKE_BUDGET_MS + ENDPOINT_BUDGET_MS

    suspend fun resetPrimary(
        expectedCodespaceName: String,
        callbacks: PrimaryResetCallbacks
    ): PrimaryResetOutcome {
        val expected = expectedCodespaceName.trim()
        val operationStartedAt = callbacks.nowMs()
        val totalDeadline = operationStartedAt + TOTAL_RESET_BUDGET_MS
        val stopConfirmDeadline = minOf(operationStartedAt + STOP_CONFIRM_TIMEOUT_MS, totalDeadline)

        var stopAttempts = 0
        var lastState: String? = null
        var confirmedShutdown = false

        fun diag(httpCode: Int? = null) = PrimaryResetDiagnostics(
            stopAttempts = stopAttempts,
            lastObservedState = lastState,
            shutdownConfirmed = confirmedShutdown,
            elapsedMs = (callbacks.nowMs() - operationStartedAt).coerceAtLeast(0L),
            httpCode = httpCode
        )

        if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())

        if (expected.isBlank()) {
            return PrimaryResetOutcome.Failed(PrimaryResetFailureStage.IDENTITY_MISMATCH, "Missing primary identity", diag())
        }
        stopAttempts++
        val stopSent = sendStopOnce(stopConfirmDeadline - callbacks.nowMs(), callbacks.stopPrimary)
        while (callbacks.nowMs() < stopConfirmDeadline) {
            if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
            val resp = withTimeoutOrNull(stopConfirmDeadline - callbacks.nowMs()) { callbacks.readStatus() }
            if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
            if (callbacks.nowMs() >= stopConfirmDeadline) break
            if (resp?.name != null && resp.name != expected) {
                return PrimaryResetOutcome.Failed(PrimaryResetFailureStage.IDENTITY_MISMATCH, "Unexpected primary identity", diag())
            }
            if (resp?.state != null) lastState = resp.state.trim().lowercase()
            if (resp.confirmsStoppedCodespace(expected)) {
                confirmedShutdown = true
                break
            }
            callbacks.delayMs(nextStopPollMs(callbacks.nowMs(), stopConfirmDeadline))
        }

        if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
        if (!confirmedShutdown) {
            val detail = if (stopSent) {
                "Primary Codespace did not confirm shutdown within ${STOP_CONFIRM_TIMEOUT_MS / 1000}s"
            } else {
                "Primary stop request failed and shutdown was not confirmed"
            }
            return PrimaryResetOutcome.Failed(PrimaryResetFailureStage.SHUTDOWN_NOT_CONFIRMED, detail, diag())
        }

        val wakeBudget = minOf(WAKE_BUDGET_MS, totalDeadline - callbacks.nowMs())
        if (wakeBudget <= 0L) {
            return PrimaryResetOutcome.Failed(
                PrimaryResetFailureStage.WAKE_FAILED,
                "Total reset budget exhausted before primary wake",
                diag()
            )
        }

        val outcome = callbacks.wakePrimary(wakeBudget)
        if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
        if (outcome !is GitHubCodespaceOutcome.Ready) {
            val (msg, httpCode) = when (outcome) {
                is GitHubCodespaceOutcome.Failed -> outcome.message to outcome.httpCode
                is GitHubCodespaceOutcome.TimedOut -> outcome.message to null
                is GitHubCodespaceOutcome.Ready -> "" to null
            }
            return PrimaryResetOutcome.Failed(
                PrimaryResetFailureStage.WAKE_FAILED,
                msg.ifBlank { "Primary Codespace did not return to Available after shutdown" },
                diag(httpCode = httpCode)
            )
        }
        if (outcome.response.name != expected) {
            return PrimaryResetOutcome.Failed(
                PrimaryResetFailureStage.IDENTITY_MISMATCH,
                "Primary wake returned unexpected Codespace identity (${outcome.response.name ?: "unknown"})",
                diag()
            )
        }

        val endpointBudget = minOf(ENDPOINT_BUDGET_MS, totalDeadline - callbacks.nowMs())
        if (endpointBudget <= 0L) {
            return PrimaryResetOutcome.Failed(
                PrimaryResetFailureStage.ENDPOINT_NOT_READY,
                "Total reset budget exhausted before Xray endpoint became ready",
                diag()
            )
        }

        val endpointReady = callbacks.waitEndpointReady(endpointBudget)
        if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
        if (callbacks.nowMs() > totalDeadline) {
            return PrimaryResetOutcome.Failed(
                PrimaryResetFailureStage.ENDPOINT_NOT_READY,
                "Total reset budget exceeded while waiting for Xray listener readiness",
                diag()
            )
        }
        if (!endpointReady) {
            return PrimaryResetOutcome.Failed(
                PrimaryResetFailureStage.ENDPOINT_NOT_READY,
                "Primary Codespace woke, but its Xray listener did not become ready",
                diag()
            )
        }

        return PrimaryResetOutcome.Ready(outcome.response, diag())
    }
}

internal data class StandbyBackupCandidate(
    val accountId: String,
    val codespaceName: String,
    val displayName: String,
    val profile: G2RayProfile,
    val githubToken: String
)

internal data class StandbyHandoffCallbacks(
    val onStatus: (StandbyBackupPhase, String) -> Unit,
    val prepareBackup: suspend (StandbyBackupCandidate) -> BackupPreparationOutcome,
    val hotSwapToBackup: suspend (StandbyBackupCandidate, String) -> Boolean,
    val hotSwapToPrimary: suspend (G2RayProfile, String) -> Boolean,
    val resetPrimary: suspend () -> PrimaryResetOutcome,
    val onPrimaryResetConfirmed: (GitHubCodespaceResponse) -> Unit = {},
    val stopBackupCodespace: suspend (StandbyBackupCandidate) -> Boolean,
    val isStillDesired: () -> Boolean,
    val wasBackupStartConfirmed: () -> Boolean = { false }
)

internal data class StandbyReturnToPrimaryCallbacks(
    val onStatus: (StandbyBackupPhase, String) -> Unit,
    val preparePrimary: suspend (StandbyBackupCandidate) -> BackupPreparationOutcome,
    val hotSwapToPrimary: suspend (StandbyBackupCandidate, String) -> Boolean,
    val stopPrimaryCodespace: suspend (StandbyBackupCandidate) -> Boolean,
    val isStillDesired: () -> Boolean,
    val wasPrimaryStartConfirmed: () -> Boolean = { false }
)

/**
 * Coordinates proactive low-downtime failover to a designated Backup/Standby Codespace
 * right before the primary Codespace hits its ~89-minute idle shutdown window.
 *
 * Strict ownership safety invariant:
 * - Automatic backup shutdown is permitted ONLY when [BackupOrigin.STARTED_BY_HANDOFF]
 *   (or [StandbyHandoffCallbacks.wasBackupStartConfirmed] on cancellation) proves that
 *   GitHub positively acknowledged this handoff's start POST for the exact backup.
 * - Pre-existing backups and ambiguous start outcomes are NEVER stopped automatically.
 */
internal object StandbyBackupHandoff {
    // New connections already use the verified destination. Let short transfers on the
    // retiring outbound finish, without waiting forever on pooled or streaming sockets.
    suspend fun drainRetiringRoute(
        bytes: () -> Long?, current: () -> Boolean, now: () -> Long, pause: suspend (Long) -> Unit
    ): Long {
        if (!current()) return 0L
        val started = now()
        var previous = bytes() ?: return 0L
        var lastProgress = started
        while (current()) {
            val remaining = minOf(started + 8_000L, lastProgress + 1_500L) - now()
            if (remaining <= 0) break
            pause(minOf(500L, remaining))
            if (!current()) break
            val observed = bytes() ?: break
            if (observed < previous) break
            if (observed > previous) lastProgress = now()
            previous = observed
        }
        return now() - started
    }

    // A successful probe does not mean the peer will stay up through a reset.
    // This check is only for deliberate handoffs, never emergency fallback.
    fun canCoverReset(
        peer: StandbyBackupCandidate,
        status: GitHubCodespaceResponse,
        wallMs: Long,
        origin: BackupOrigin = BackupOrigin.PRE_EXISTING,
        preparationMs: Long? = null
    ): Boolean {
        if (status.pending_operation != false || status.name != peer.codespaceName ||
            status.state?.trim()?.lowercase() !in setOf("available", "running")
        ) return false
        val required = PrimaryCodespaceResetCoordinator.TOTAL_RESET_BUDGET_MS + 30_000L
        if (origin == BackupOrigin.STARTED_BY_HANDOFF) {
            // Only a confirmed Shutdown -> Starting -> Available sequence gives
            // a monotonic lower bound independent of stale or skewed last_used_at.
            val minutes = status.idle_timeout_minutes?.takeIf { it in 5..240 } ?: return false
            return preparationMs != null && preparationMs >= 0L && minutes * 60_000L - preparationMs > required
        }
        val timer = CodespaceIdleWakeTimer()
        val target = IdleWakeTarget(0L, peer.accountId, peer.codespaceName)
        timer.observe(target, status, wallMs, 0L)
        val remaining = timer.confirmedRemainingMs(target, 0L) ?: return false
        return remaining > required
    }

    private val READY_WS_HTTP_STATUSES = setOf(200, 400, 405, 426)
    private val statusLine = Regex("""HTTP/1\.[01] ([0-9]{3})(?: .*)?""")

    fun acceptsStatusLine(transport: Transport, line: String): Boolean {
        val code = statusLine.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return isEndpointHttpStatusReady(transport, code)
    }

    fun buildEndpointReadinessRequest(profile: G2RayProfile): String {
        val rawPath = profile.path.trim().ifEmpty { "/" }
        val normalizedPath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        val hostHeader = profile.hostHeader?.takeIf { it.isNotBlank() }
            ?: profile.sni?.takeIf { it.isNotBlank() }
            ?: profile.address
        require(normalizedPath.none { it.isWhitespace() || it.isISOControl() } &&
            hostHeader.none { it.isWhitespace() || it.isISOControl() }) { "Invalid readiness request" }
        return when (profile.transport) {
            Transport.XHTTP ->
                "OPTIONS $normalizedPath HTTP/1.1\r\nHost: $hostHeader\r\nAccess-Control-Request-Method: POST\r\nConnection: close\r\n\r\n"
            Transport.WS ->
                "HEAD $normalizedPath HTTP/1.1\r\nHost: $hostHeader\r\nConnection: close\r\n\r\n"
        }
    }

    fun isEndpointHttpStatusReady(transport: Transport, httpStatusCode: Int): Boolean = when (transport) {
        Transport.XHTTP -> httpStatusCode == 200
        Transport.WS -> httpStatusCode in READY_WS_HTTP_STATUSES
    }

    /**
     * Resolves the bidirectional peer account for proactive 89-minute cycling.
     * - When running on primary (`activeStandbyName == null`), returns `configuredStandbyAccountId`.
     * - When running on standby (`activeStandbyName != null`), returns `savedPrimaryAccountId`
     *   ONLY while standby opt-in (`configuredStandbyAccountId`) remains enabled.
     */
    fun resolvePeerAccountId(
        currentAccountId: String?,
        activeStandbyName: String?,
        configuredStandbyAccountId: String?,
        savedPrimaryAccountId: String?
    ): String? {
        val current = currentAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val configuredStandby = configuredStandbyAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val saved = savedPrimaryAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val peer = if (activeStandbyName == null) {
            if (saved != current) return null
            configuredStandby
        } else {
            if (configuredStandby != current) return null
            saved
        }
        return peer.takeIf { it != current }
    }

    fun selectCandidate(
        primaryAccountId: String?,
        primaryCodespaceName: String?,
        primaryProfile: G2RayProfile,
        standbyAccountId: String?,
        accounts: List<G2RayAccount>,
        profiles: List<StoredG2RayProfile>,
        apiKeys: List<G2RayApiKey>,
        isQuotaBlocked: (String) -> Boolean
    ): StandbyBackupCandidate? {
        val pAccId = primaryAccountId?.takeIf { it.isNotBlank() } ?: return null
        val pCsName = primaryCodespaceName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val standby = selectCodespaceStandby(
            primaryAccountId = pAccId,
            primaryCodespaceName = pCsName,
            primaryProfile = primaryProfile,
            standbyAccountId = standbyAccountId,
            accounts = accounts,
            profiles = profiles
        ) ?: return null
        if (isQuotaBlocked(standby.accountId)) return null
        val githubToken = apiKeys.firstOrNull {
            it.accountId == standby.accountId &&
                it.kind == ApiKeyKind.GITHUB_TOKEN &&
                it.enabled &&
                it.encryptedValue.isNotBlank()
        }?.encryptedValue ?: return null
        return StandbyBackupCandidate(
            accountId = standby.accountId,
            codespaceName = standby.codespaceName,
            displayName = standby.displayName,
            profile = standby.profile,
            githubToken = githubToken
        )
    }

    internal fun failureStatusMessage(stage: PrimaryResetFailureStage, backupName: String): String = when (stage) {
        PrimaryResetFailureStage.SHUTDOWN_NOT_CONFIRMED ->
            "Primary shutdown was not confirmed; staying connected on Standby Backup ($backupName)"
        PrimaryResetFailureStage.WAKE_FAILED ->
            "Primary wake after shutdown failed; staying connected on Standby Backup ($backupName)"
        PrimaryResetFailureStage.IDENTITY_MISMATCH ->
            "Primary wake returned an unexpected Codespace identity; staying connected on Standby Backup ($backupName)"
        PrimaryResetFailureStage.ENDPOINT_NOT_READY ->
            "Primary woke, but its Xray endpoint was not ready; staying connected on Standby Backup ($backupName)"
    }

    suspend fun execute(
        primaryProfile: G2RayProfile,
        backup: StandbyBackupCandidate,
        callbacks: StandbyHandoffCallbacks
    ): Boolean {
        val backupName = backup.displayName
        var backupCleaned = false
        // Fail-safe default: unknown or ambiguous ownership NEVER stops a backup.
        var backupOwnedByHandoff = false

        suspend fun cleanupBackupOnce(contextMessage: String): Boolean {
            if (backupCleaned || !backupOwnedByHandoff) return true
            return withContext(NonCancellable) {
                val stopped = try {
                    callbacks.stopBackupCodespace(backup)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (stopped) {
                    backupCleaned = true
                    return@withContext true
                }
                callbacks.onStatus(
                    StandbyBackupPhase.IDLE,
                    "$contextMessage; stopping standby backup ($backupName) could not be confirmed"
                )
                false
            }
        }

        if (!callbacks.isStillDesired()) return false
        callbacks.onStatus(
            StandbyBackupPhase.PREWARMING_BACKUP,
            "Primary near 89m reset: waking standby backup $backupName..."
        )

        val prep = try {
            callbacks.prepareBackup(backup)
        } catch (e: CancellationException) {
            if (callbacks.wasBackupStartConfirmed()) {
                backupOwnedByHandoff = true
                cleanupBackupOnce("Standby handoff cancelled during prewarm")
            }
            throw e
        }

        when (prep) {
            is BackupPreparationOutcome.Ready -> {
                backupOwnedByHandoff = (prep.origin == BackupOrigin.STARTED_BY_HANDOFF)
            }
            BackupPreparationOutcome.NotStarted -> {
                backupOwnedByHandoff = false
                callbacks.onStatus(StandbyBackupPhase.IDLE, "Standby backup unavailable; staying on primary.")
                return false
            }
            is BackupPreparationOutcome.StartedButEndpointUnavailable -> {
                backupOwnedByHandoff = (prep.origin == BackupOrigin.STARTED_BY_HANDOFF)
                if (backupOwnedByHandoff) {
                    val stopped = cleanupBackupOnce("Standby not ready for handoff")
                    if (stopped) {
                        callbacks.onStatus(StandbyBackupPhase.IDLE, "Standby not ready for handoff; backup stopped, staying on primary.")
                    }
                } else {
                    callbacks.onStatus(StandbyBackupPhase.IDLE, "Existing standby not ready for handoff; staying on primary.")
                }
                return false
            }
            is BackupPreparationOutcome.FailedWithUnknownStartOutcome -> {
                backupOwnedByHandoff = false
                callbacks.onStatus(
                    StandbyBackupPhase.IDLE,
                    "Standby backup wake state was uncertain; leaving backup untouched and staying on primary."
                )
                return false
            }
            is BackupPreparationOutcome.Cancelled -> {
                backupOwnedByHandoff = prep.startConfirmedByHandoff
                if (prep.startConfirmedByHandoff) {
                    cleanupBackupOnce("Standby handoff cancelled during prewarm")
                }
                return false
            }
        }

        if (!callbacks.isStillDesired()) {
            cleanupBackupOnce("Standby handoff cancelled before swap")
            return false
        }

        callbacks.onStatus(
            StandbyBackupPhase.ACTIVE_ON_BACKUP,
            "Switching smoothly to standby backup $backupName..."
        )
        val swappedToBackup = try {
            callbacks.hotSwapToBackup(
                backup,
                "Connected via standby backup ($backupName) while resetting primary"
            )
        } catch (e: CancellationException) {
            cleanupBackupOnce("Standby handoff cancelled during swap")
            throw e
        }
        if (!swappedToBackup) {
            if (backupOwnedByHandoff) {
                val stopped = cleanupBackupOnce("Switch to standby backup failed")
                if (stopped && callbacks.isStillDesired()) {
                    callbacks.onStatus(StandbyBackupPhase.IDLE, "Switch to standby backup failed; backup stopped, staying on primary.")
                }
            } else if (callbacks.isStillDesired()) {
                callbacks.onStatus(StandbyBackupPhase.IDLE, "Switch to pre-existing standby backup failed; staying on primary.")
            }
            return false
        }

        // Once the backup is carrying traffic only verified handback authorizes cleanup.
        if (!callbacks.isStillDesired()) return false
        callbacks.onStatus(
            StandbyBackupPhase.RESETTING_PRIMARY,
            "Resetting primary Codespace 89m cycle while traffic runs on $backupName..."
        )
        when (val resetOutcome = callbacks.resetPrimary()) {
            is PrimaryResetOutcome.Ready -> {
                if (!callbacks.isStillDesired()) return false
                callbacks.onPrimaryResetConfirmed(resetOutcome.response)
            }
            is PrimaryResetOutcome.Failed -> {
                if (callbacks.isStillDesired()) {
                    callbacks.onStatus(
                        StandbyBackupPhase.IDLE,
                        failureStatusMessage(resetOutcome.stage, backupName)
                    )
                }
                return false
            }
            is PrimaryResetOutcome.Cancelled -> return false
        }
        if (!callbacks.isStillDesired()) return false

        callbacks.onStatus(
            StandbyBackupPhase.RESTORING_PRIMARY,
            "Primary reset complete; switching back to primary..."
        )
        val restored = callbacks.hotSwapToPrimary(primaryProfile, "Connected (primary route verified)")
        if (restored) {
            if (cleanupBackupOnce("Primary restored")) callbacks.onStatus(StandbyBackupPhase.IDLE, "")
        } else if (callbacks.isStillDesired()) {
            callbacks.onStatus(
                StandbyBackupPhase.IDLE,
                "Primary route verification failed on handback; staying connected on Standby Backup ($backupName)"
            )
        }
        return restored
    }

    /**
     * Proactive return path when the tunnel is currently running on a standby account
     * (after a reactive shutdown failover or a prior primary reset failure) and that
     * standby account approaches its own ~89-minute idle cutoff.
     *
     * Wakes and verifies the saved primary Codespace, hot-swaps back to it while keeping
     * the Android TUN open, and never stops the already-running standby account.
     * If the saved primary was positively started by this handoff and swap fails or is
     * cancelled, only the newly started primary is stopped.
     */
    suspend fun executeReturnToPrimary(
        targetPrimary: StandbyBackupCandidate,
        callbacks: StandbyReturnToPrimaryCallbacks
    ): Boolean {
        val primaryName = targetPrimary.displayName
        var primaryCleaned = false
        var primaryOwnedByHandoff = false

        suspend fun cleanupPrimaryOnce(contextMessage: String): Boolean {
            if (primaryCleaned || !primaryOwnedByHandoff) return true
            return withContext(NonCancellable) {
                val stopped = try {
                    callbacks.stopPrimaryCodespace(targetPrimary)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (stopped) {
                    primaryCleaned = true
                    return@withContext true
                }
                callbacks.onStatus(
                    StandbyBackupPhase.IDLE,
                    "$contextMessage; stopping primary ($primaryName) could not be confirmed"
                )
                false
            }
        }

        if (!callbacks.isStillDesired()) return false
        callbacks.onStatus(
            StandbyBackupPhase.PREWARMING_BACKUP,
            "Standby near 89m reset: waking primary $primaryName..."
        )

        val prep = try {
            callbacks.preparePrimary(targetPrimary)
        } catch (e: CancellationException) {
            if (callbacks.wasPrimaryStartConfirmed()) {
                primaryOwnedByHandoff = true
                cleanupPrimaryOnce("Return to primary cancelled during prewarm")
            }
            throw e
        }

        when (prep) {
            is BackupPreparationOutcome.Ready -> {
                primaryOwnedByHandoff = (prep.origin == BackupOrigin.STARTED_BY_HANDOFF)
            }
            BackupPreparationOutcome.NotStarted -> {
                primaryOwnedByHandoff = false
                callbacks.onStatus(StandbyBackupPhase.IDLE, "Primary unavailable; staying on standby.")
                return false
            }
            is BackupPreparationOutcome.StartedButEndpointUnavailable -> {
                primaryOwnedByHandoff = (prep.origin == BackupOrigin.STARTED_BY_HANDOFF)
                if (primaryOwnedByHandoff) {
                    val stopped = cleanupPrimaryOnce("Primary Xray endpoint was not ready")
                    if (stopped) {
                        callbacks.onStatus(StandbyBackupPhase.IDLE, "Primary endpoint unavailable; primary stopped, staying on standby.")
                    }
                } else {
                    callbacks.onStatus(StandbyBackupPhase.IDLE, "Pre-existing primary endpoint unavailable; staying on standby.")
                }
                return false
            }
            is BackupPreparationOutcome.FailedWithUnknownStartOutcome -> {
                primaryOwnedByHandoff = false
                callbacks.onStatus(
                    StandbyBackupPhase.IDLE,
                    "Primary wake state was uncertain; leaving primary untouched and staying on standby."
                )
                return false
            }
            is BackupPreparationOutcome.Cancelled -> {
                primaryOwnedByHandoff = prep.startConfirmedByHandoff
                if (prep.startConfirmedByHandoff) {
                    cleanupPrimaryOnce("Return to primary cancelled during prewarm")
                }
                return false
            }
        }

        if (!callbacks.isStillDesired()) {
            cleanupPrimaryOnce("Return to primary cancelled before swap")
            return false
        }

        callbacks.onStatus(
            StandbyBackupPhase.RESTORING_PRIMARY,
            "Switching smoothly back to primary $primaryName..."
        )
        val swapped = try {
            callbacks.hotSwapToPrimary(
                targetPrimary,
                "Connected (returned to primary $primaryName before standby 89m reset)"
            )
        } catch (e: CancellationException) {
            cleanupPrimaryOnce("Return to primary cancelled during swap")
            throw e
        }
        if (!swapped) {
            if (primaryOwnedByHandoff) {
                val stopped = cleanupPrimaryOnce("Switch back to primary failed")
                if (stopped && callbacks.isStillDesired()) {
                    callbacks.onStatus(StandbyBackupPhase.IDLE, "Switch back to primary failed; primary stopped, staying on standby.")
                }
            } else if (callbacks.isStillDesired()) {
                callbacks.onStatus(StandbyBackupPhase.IDLE, "Switch back to pre-existing primary failed; staying on standby.")
            }
            return false
        }

        callbacks.onStatus(StandbyBackupPhase.IDLE, "")
        return true
    }
}
