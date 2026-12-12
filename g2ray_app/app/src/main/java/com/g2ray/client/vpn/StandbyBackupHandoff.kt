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
        val origin: BackupOrigin = BackupOrigin.STARTED_BY_HANDOFF
    ) : BackupPreparationOutcome()

    data object NotStarted : BackupPreparationOutcome()

    data class StartedButEndpointUnavailable(
        val detail: String = "",
        val origin: BackupOrigin = BackupOrigin.STARTED_BY_HANDOFF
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

/**
 * Pure, deterministic state machine for confirming that a standby backup Codespace
 * reached terminal shutdown (`Shutdown` / `Stopped` with `pending_operation == false`
 * and exact Codespace identity).
 */
internal object StandbyBackupShutdownCoordinator {
    const val STOP_CONFIRM_TIMEOUT_MS = 30_000L
    const val STOP_POLL_INTERVAL_MS = 1_500L
    const val INITIAL_STOP_RETRY_DELAY_MS = 1_500L
    const val STOP_RETRY_IF_STILL_AVAILABLE_MS = 10_000L

    suspend fun stopAndConfirm(
        expectedCodespaceName: String,
        callbacks: BackupStopCallbacks
    ): Boolean {
        val expected = expectedCodespaceName.trim()
        if (expected.isEmpty()) return true
        val startedAt = callbacks.nowMs()
        val deadline = startedAt + STOP_CONFIRM_TIMEOUT_MS

        suspend fun boundedStop(): Boolean {
            val rem = deadline - callbacks.nowMs()
            if (rem <= 0L) return false
            return try {
                withTimeoutOrNull(rem) { callbacks.stopBackup() } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
        }

        suspend fun boundedReadStatus(): GitHubCodespaceResponse? {
            val rem = deadline - callbacks.nowMs()
            if (rem <= 0L) return null
            return try {
                withTimeoutOrNull(rem) { callbacks.readStatus() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }

        var stopSent = boundedStop()

        if (!stopSent && callbacks.nowMs() < deadline) {
            val waitMs = minOf(INITIAL_STOP_RETRY_DELAY_MS, (deadline - callbacks.nowMs()).coerceAtLeast(0L))
            if (waitMs > 0L) callbacks.delayMs(waitMs)
            if (callbacks.nowMs() < deadline) {
                stopSent = boundedStop()
            }
        }

        var retriedAvailableStop = false
        while (callbacks.nowMs() < deadline) {
            val resp = boundedReadStatus()
            if (callbacks.nowMs() > deadline) break
            if (resp.confirmsStoppedCodespace(expected)) {
                return true
            }

            val nowAfterRead = callbacks.nowMs()
            if (nowAfterRead >= deadline) break

            val state = resp?.state?.trim()?.lowercase()
            if (!retriedAvailableStop &&
                resp != null &&
                resp.name == expected &&
                state == "available" &&
                resp.pending_operation == false &&
                nowAfterRead - startedAt >= STOP_RETRY_IF_STILL_AVAILABLE_MS
            ) {
                retriedAvailableStop = true
                stopSent = boundedStop() || stopSent
                if (callbacks.nowMs() >= deadline) break
            }

            val sleepMs = minOf(STOP_POLL_INTERVAL_MS, (deadline - callbacks.nowMs()).coerceAtLeast(0L))
            if (sleepMs <= 0L) break
            callbacks.delayMs(sleepMs)
        }

        return false
    }
}

/**
 * Pure, deterministic state machine for resetting a primary Codespace's 89-minute
 * idle cycle while live VPN traffic runs on the standby backup.
 */
internal object PrimaryCodespaceResetCoordinator {
    const val STOP_CONFIRM_TIMEOUT_MS = 60_000L
    const val WAKE_BUDGET_MS = 120_000L
    const val ENDPOINT_BUDGET_MS = 35_000L
    const val TOTAL_RESET_BUDGET_MS = STOP_CONFIRM_TIMEOUT_MS + WAKE_BUDGET_MS + ENDPOINT_BUDGET_MS
    const val STOP_POLL_INTERVAL_MS = 1_500L
    const val STOP_RETRY_IF_STILL_AVAILABLE_MS = 10_000L
    const val INITIAL_STOP_RETRY_DELAY_MS = 1_500L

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

        stopAttempts++
        var stopSent = callbacks.stopPrimary()
        if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())

        if (!stopSent && callbacks.nowMs() < stopConfirmDeadline) {
            val waitMs = minOf(INITIAL_STOP_RETRY_DELAY_MS, (stopConfirmDeadline - callbacks.nowMs()).coerceAtLeast(0L))
            if (waitMs > 0L) callbacks.delayMs(waitMs)
            if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
            if (callbacks.nowMs() < stopConfirmDeadline) {
                stopAttempts++
                stopSent = callbacks.stopPrimary()
                if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
            }
        }

        var retriedAvailableStop = false
        while (callbacks.nowMs() < stopConfirmDeadline) {
            if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
            val resp = callbacks.readStatus()
            if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
            val state = resp?.state?.trim()?.lowercase()
            if (state != null) lastState = state

            if (resp.confirmsStoppedCodespace(expected)) {
                confirmedShutdown = true
                break
            }

            val nowAfterRead = callbacks.nowMs()
            if (nowAfterRead >= stopConfirmDeadline) break

            if (!retriedAvailableStop &&
                resp != null &&
                resp.name == expected &&
                state == "available" &&
                resp.pending_operation == false &&
                nowAfterRead - operationStartedAt >= STOP_RETRY_IF_STILL_AVAILABLE_MS
            ) {
                retriedAvailableStop = true
                stopAttempts++
                stopSent = callbacks.stopPrimary() || stopSent
                if (!callbacks.isStillCurrent()) return PrimaryResetOutcome.Cancelled(diag())
                if (callbacks.nowMs() >= stopConfirmDeadline) break
            }

            val sleepMs = minOf(STOP_POLL_INTERVAL_MS, (stopConfirmDeadline - callbacks.nowMs()).coerceAtLeast(0L))
            if (sleepMs <= 0L) break
            callbacks.delayMs(sleepMs)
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
    private val READY_WS_HTTP_STATUSES = setOf(200, 400, 404, 405, 426)

    fun buildEndpointReadinessRequest(profile: G2RayProfile): String {
        val rawPath = profile.path.trim().ifEmpty { "/" }
        val normalizedPath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        val hostHeader = profile.hostHeader?.takeIf { it.isNotBlank() }
            ?: profile.sni?.takeIf { it.isNotBlank() }
            ?: profile.address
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
        val peer = if (activeStandbyName == null) {
            configuredStandby
        } else {
            savedPrimaryAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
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
                val retryStopped = try {
                    callbacks.stopBackupCodespace(backup)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (retryStopped) {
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
                    val stopped = cleanupBackupOnce("Standby backup Xray endpoint was not ready")
                    if (stopped) {
                        callbacks.onStatus(StandbyBackupPhase.IDLE, "Standby backup endpoint unavailable; backup stopped, staying on primary.")
                    }
                } else {
                    callbacks.onStatus(StandbyBackupPhase.IDLE, "Pre-existing standby backup endpoint unavailable; staying on primary.")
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

        var restored = false
        var preserveFinalMessage = false
        var cancelledByException = false
        try {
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
            restored = callbacks.hotSwapToPrimary(primaryProfile, "Connected (primary 89m cycle refreshed via standby handoff)")
            if (restored) {
                val stopped = cleanupBackupOnce("Primary restored")
                if (!stopped) preserveFinalMessage = true
            } else if (callbacks.isStillDesired()) {
                callbacks.onStatus(
                    StandbyBackupPhase.IDLE,
                    "Primary route verification failed on handback; staying connected on Standby Backup ($backupName)"
                )
            }
            return restored
        } catch (e: CancellationException) {
            cancelledByException = true
            throw e
        } finally {
            if (!restored && backupOwnedByHandoff && (!callbacks.isStillDesired() || cancelledByException)) {
                cleanupBackupOnce("Standby handoff cancelled")
            }
            if (restored && !preserveFinalMessage) {
                callbacks.onStatus(StandbyBackupPhase.IDLE, "")
            }
        }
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
                val retryStopped = try {
                    callbacks.stopPrimaryCodespace(targetPrimary)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (retryStopped) {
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
