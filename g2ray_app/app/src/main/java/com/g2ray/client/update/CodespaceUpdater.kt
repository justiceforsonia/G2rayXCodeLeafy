package com.g2ray.client.update

import com.g2ray.client.data.SecureKeyValueStore
import com.g2ray.client.model.TunnelState
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceOutcome
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One saved Codespace to update. */
internal data class UpdateTarget(val accountId: String, val title: String, val codespace: String, val token: String)

internal enum class UpdateStep { Waiting, Working, Done, Failed }

internal data class UpdateStatus(val title: String, val step: UpdateStep, val message: String)

internal data class UpdateRun(
    val running: Boolean = false,
    val version: ProjectVersion? = null,
    val error: String? = null,
    /** By account, in the order in which they are handled. */
    val accounts: Map<String, UpdateStatus> = emptyMap()
) {
    val finished: Int get() = accounts.values.count { it.step == UpdateStep.Done || it.step == UpdateStep.Failed }
}

/**
 * Brings saved Codespaces, and the GitHub repositories they were made from, to the newest version:
 * start it, replace the project's files, rebuild the container if the server program changed,
 * check that everything really runs, and stop it again if it was stopped before.
 */
internal class CodespaceUpdater(
    private val api: ProjectVersionsApi,
    private val newestVersion: NewestVersion,
    private val coordinator: GitHubCodespaceCoordinator,
    private val remote: CodespaceRemote,
    /** Tells whether GitHub accepted it. */
    private val stop: suspend (codespace: String, token: String) -> Boolean,
    private val script: () -> String,
    /** Codespaces that carry the VPN right now. A rebuild would cut it off. */
    private val inUse: () -> Set<String>,
    private val tunnel: Flow<TunnelState>,
    private val store: SecureKeyValueStore,
    private val scope: CoroutineScope,
    private val sleep: suspend (Long) -> Unit = { delay(it) }
) {
    private val _state = MutableStateFlow(UpdateRun())
    val state = _state.asStateFlow()
    private var job: Job? = null
    /** The running update began inside the VPN, which then ended. Nothing may leave the phone for it any more. */
    @Volatile private var vpnEnded = false

    /** The version that this Codespace was last seen running, if any. */
    fun verifiedVersion(codespace: String): String? = saved().optString(codespace).takeIf { it.isNotEmpty() }

    /** @param recheck also look at Codespaces that were already found to run the newest version */
    @Synchronized
    fun start(targets: List<UpdateTarget>, recheck: Boolean): Boolean {
        // A cancelled run may still be stopping the Codespaces that it started.
        if (job?.isCompleted == false || targets.isEmpty()) return false
        val accounts = targets.distinctBy { it.codespace.lowercase() }
        _state.value = UpdateRun(running = true, accounts = accounts.associate {
            it.accountId to UpdateStatus(it.title, UpdateStep.Waiting, "Waiting")
        })
        vpnEnded = false
        job = scope.launch {
            val guard = launch { cancelWhenTheVpnEnds() }
            try {
                run(accounts, recheck)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message ?: "The update could not start.", accounts = emptyMap()) }
            } finally {
                guard.cancel()
            }
        }.apply {
            // Also if it was cancelled before its first step.
            invokeOnCompletion { _state.update { state -> state.copy(running = false, accounts = state.accounts.mapValues { (_, item) ->
                if (item.step == UpdateStep.Done || item.step == UpdateStep.Failed) item
                else item.copy(step = UpdateStep.Failed, message = cancelledMessage())
            }) } }
        }
        return true
    }

    /**
     * The requests are about every account, and GitHub must not see all of them together at the phone's own address.
     * Who starts an update without the VPN was warned and wants it so.
     */
    private suspend fun cancelWhenTheVpnEnds() {
        if (tunnel.first() != TunnelState.Connected) return
        tunnel.first { !it.holdsTraffic }
        vpnEnded = true
        cancel()
    }

    private fun cancelledMessage() = if (vpnEnded) "Stopped, because the VPN ended. Connect it and update again."
        else "Cancelled. Update it again to finish."

    @Synchronized
    fun cancel() {
        job?.cancel()
    }

    private suspend fun run(targets: List<UpdateTarget>, recheck: Boolean) = coroutineScope {
        val repositories = ConcurrentHashMap<String, String>()
        targets.map { target ->
            async {
                val answer = try { api.codespace(target.codespace, NewestVersion.bearer(target.token)) }
                    catch (_: IOException) { null } catch (_: com.squareup.moshi.JsonDataException) { null }
                answer?.takeIf { it.isSuccessful }?.body()?.repository?.full_name?.let { repositories[it] = target.token }
            }
        }.awaitAll()
        val version = newestVersion.find(targets.map { it.token }.distinct(), repositories.toSortedMap())
        _state.update { it.copy(version = version) }
        val slots = Semaphore(PARALLEL)
        targets.forEach { target -> launch { slots.withPermit { updateOne(target, version, recheck) } } }
    }

    private fun report(target: UpdateTarget, step: UpdateStep, message: String) = _state.update { state ->
        state.copy(accounts = state.accounts + (target.accountId to UpdateStatus(target.title, step, message)))
    }

    private class Refused(message: String) : Exception(message)

    private suspend fun updateOne(target: UpdateTarget, version: ProjectVersion, recheck: Boolean) {
        fun working(message: String) = report(target, UpdateStep.Working, message)
        if (!recheck && verifiedVersion(target.codespace) == version.commit) {
            return report(target, UpdateStep.Done, "Already on the newest version (${version.short}).")
        }
        var wasStopped = false
        var startedHere = false
        var usedByOthers = false
        try {
            if (busy(target)) return checkInUse(target, version)
            working("Checking")
            bringUp(target, { wasStopped = true; working("Starting the Codespace") }) { startedHere = true }
            // The start can take minutes, in which the user may have connected through it.
            requireFree(target)
            // From here on only the check at the end tells what it runs.
            remember(target.codespace, null)
            val outcome = replaceFiles(target, version) { working(it) }
            when (outcome.exitCode) {
                SCRIPT_IN_USE -> {
                    // Another person or another profile of this phone. They must not lose the connection.
                    usedByOthers = true
                    startedHere = false
                    val restart = outcome.values["pending"] == "restart"
                    return report(target, if (restart) UpdateStep.Done else UpdateStep.Failed,
                        "Version ${version.short} is installed, but somebody is using this server right now. " +
                            if (restart) "It runs the new version after its next start." else "It must be rebuilt. Update it again later.")
                }
                SCRIPT_REBUILD -> {
                    working("Rebuilding the server. This takes about 5 minutes")
                    waitForRebuild(target)
                }
                SCRIPT_RESTART -> {
                    requireFree(target)
                    working("Restarting the Codespace")
                    if (!stopReliably(target)) throw Refused(NOT_RESTARTED)
                    // It stops now. Whoever starts it before we do needs it, so only our own start counts again.
                    val restoreStopped = startedHere
                    startedHere = false
                    waitUntilStopping(target)
                    bringUp(target) { startedHere = restoreStopped }
                }
            }
            working("Checking that the new server runs")
            usedByOthers = verify(target, version).values["connected"] == "yes"
            // A repository that could not be changed gets another try with the next update.
            val complete = !outcome.values["repository"].orEmpty().startsWith("failed")
            if (complete) remember(target.codespace, version.commit)
            report(target, if (complete) UpdateStep.Done else UpdateStep.Failed, summary(outcome, version))
        } catch (cancelled: CancellationException) {
            report(target, UpdateStep.Failed, cancelledMessage())
            throw cancelled
        } catch (refused: Refused) {
            report(target, UpdateStep.Failed, refused.message.orEmpty())
        } catch (error: Exception) {
            report(target, UpdateStep.Failed, "Failed: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            // It would use up the account's free hours for nothing.
            val leftOn = if (busy(target)) null else withContext(NonCancellable) {
                when {
                    vpnEnded -> "It may still be running until its idle limit.".takeIf { startedHere }
                    usedByOthers -> "It was left running, because somebody is using it.".takeIf { startedHere }
                    startedHere -> if (stopReliably(target)) null
                        else "It may still be running, because GitHub did not confirm the stop."
                    wasStopped && readState(target)?.let { it !in DOWN } == true ->
                        "It was left running, because something else seems to have started it."
                    else -> null
                }
            }
            if (leftOn != null) _state.value.accounts[target.accountId]?.let {
                report(target, it.step, "${it.message} $leftOn")
            }
        }
    }

    /** Nothing is changed under a running VPN, but the Codespace may have been updated from elsewhere. */
    private suspend fun checkInUse(target: UpdateTarget, version: ProjectVersion) {
        report(target, UpdateStep.Working, "In use by the VPN. Only checking it")
        // The helper never starts a Codespace, so a stopped standby stays as it is.
        val seen = askRepeatedly(target, header(version, "verify") + script(), attempts = 2, timeoutSeconds = 120) { }
        if (!isRunning(seen)) {
            // An answer that says otherwise counts more than an earlier one.
            if (seen.exitCode != null) remember(target.codespace, null)
            throw Refused(IN_USE)
        }
        remember(target.codespace, version.commit)
        report(target, UpdateStep.Done, "Runs the newest version (${version.short}). In use by the VPN, so it was only checked.")
    }

    private fun isRunning(seen: RemoteResult) =
        seen.exitCode == 0 && seen.values["image"] == "matches" && seen.values["engine"] == "running"

    private fun busy(target: UpdateTarget) = inUse().any { it.equals(target.codespace, ignoreCase = true) }

    private fun requireFree(target: UpdateTarget) {
        if (busy(target)) throw Refused(IN_USE)
    }

    private suspend fun stopReliably(target: UpdateTarget): Boolean = withTimeoutOrNull(45_000L) {
        repeat(STOP_ATTEMPTS) { attempt ->
            if (attempt > 0) sleep(3_000L)
            if (busy(target)) return@withTimeoutOrNull false
            val accepted = try { stop(target.codespace, target.token) }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
            if (accepted) return@withTimeoutOrNull true
        }
        false
    } == true

    private suspend fun bringUp(target: UpdateTarget, onRequest: () -> Unit = {}, onOurs: () -> Unit) {
        var attempt = 0
        var stopping = 0
        while (true) {
            attempt++
            val outcome = coordinator.ensureAvailable(
                target.codespace, target.token, maxWaitMs = START_LIMIT_MS, maxAttempts = 400, requireExactIdentity = true,
                mayStart = { requireFree(target); onRequest(); true },
                onStartLikelyOurs = onOurs
            )
            when (outcome) {
                is GitHubCodespaceOutcome.Ready -> return
                is GitHubCodespaceOutcome.Failed -> {
                    val wait = outcome.retryAfterMs?.coerceAtLeast(3_000L) ?: 10_000L
                    if (!outcome.retryAllowed || attempt >= 4 || wait > 60_000L) throw Refused(
                        if (outcome.httpCode == 402) "GitHub does not start it: this account's free hours are used up. Try again after they reset."
                        else outcome.message
                    )
                    sleep(wait)
                }
                is GitHubCodespaceOutcome.TimedOut -> {
                    // GitHub refuses a start until a stop is really finished, which can take a minute.
                    if (outcome.idlePreflightOnly) { attempt--; stopping++ }
                    if (attempt >= 4 || stopping >= 24) throw Refused(outcome.message)
                    sleep(5_000L)
                }
            }
        }
    }

    private suspend fun readState(target: UpdateTarget): String? = try {
        api.codespace(target.codespace, NewestVersion.bearer(target.token)).body()?.state?.lowercase()
    } catch (_: IOException) {
        null
    } catch (_: com.squareup.moshi.JsonDataException) {
        null
    }

    /** GitHub can still show the old state for a moment, which would look like a finished restart. */
    private suspend fun waitUntilStopping(target: UpdateTarget) {
        repeat(20) {
            if (readState(target)?.let { it != "available" } == true) return
            sleep(3_000L)
        }
        throw Refused(NOT_RESTARTED)
    }

    private suspend fun replaceFiles(
        target: UpdateTarget, version: ProjectVersion, progress: (String) -> Unit
    ): RemoteResult {
        val text = header(version, "update") + script()
        val result = askRepeatedly(target, text, attempts = 4, timeoutSeconds = 600) { phase ->
            progress(when (phase) {
                "run" -> "Installing version ${version.short}"
                "rebuild" -> "Asking GitHub to rebuild the server"
                else -> "Connecting to the Codespace"
            })
        }
        result.values["error"]?.let { throw Refused(it) }
        if (result.exitCode !in setOf(0, SCRIPT_RESTART, SCRIPT_IN_USE, SCRIPT_REBUILD) ||
            (result.exitCode == SCRIPT_REBUILD && !result.rebuilding)
        ) throw Refused(explain(result))
        return result
    }

    /** The script can be repeated at any point, so a lost connection only costs time. */
    private suspend fun askRepeatedly(
        target: UpdateTarget, script: String, attempts: Int, timeoutSeconds: Int, onPhase: (String) -> Unit
    ): RemoteResult {
        var result = RemoteResult(null)
        for (attempt in 1..attempts) {
            result = remote.run(target.token, target.codespace, script, timeoutSeconds, onPhase)
            if (result.exitCode != null || result.httpCode in 400..499) return result
            // Once can be a server that is still starting.
            if (attempt >= 2 && hasNoRemoteAccess(result)) return result
            if (attempt < attempts) sleep(attempt * 5_000L)
        }
        return result
    }

    private suspend fun waitForRebuild(target: UpdateTarget) {
        var waited = 0L
        var began = false
        while (waited < REBUILD_LIMIT_MS) {
            sleep(POLL_MS)
            waited += POLL_MS
            val state = readState(target) ?: continue
            if (state in setOf("failed", "deleted", "shutdown")) throw Refused("The rebuild ended with the state \"$state\".")
            if (state != "available") began = true
            // GitHub needs a moment before it shows that the rebuild began.
            else if (began || waited >= 90_000L) return
        }
        throw Refused("The rebuild did not finish within ${REBUILD_LIMIT_MS / 60_000L} minutes.")
    }

    private suspend fun verify(target: UpdateTarget, version: ProjectVersion): RemoteResult {
        val text = header(version, "verify") + script()
        var last = RemoteResult(null)
        for (attempt in 1..VERIFY_ATTEMPTS) {
            last = askRepeatedly(target, text, attempts = 2, timeoutSeconds = 120) { }
            if (isRunning(last)) return last
            // A wrong version or a refused token does not become right by waiting.
            if (last.values["error"] != null || last.httpCode in 400..499) break
            if (attempt < VERIFY_ATTEMPTS) sleep(15_000L)
        }
        throw Refused(when {
            last.exitCode == null || last.values["error"] != null -> explain(last)
            last.values["pending"] != null -> "The files are new, but the server still has to be restarted. Update it again."
            last.values["image"] != "matches" -> "The files are new, but the server program is not (${last.values["image"]})."
            else -> "The files are new, but the VPN server does not run."
        })
    }

    private fun hasNoRemoteAccess(result: RemoteResult) = result.error?.contains("failed to start SSH server") == true

    private fun explain(result: RemoteResult): String = when {
        result.values["error"] != null -> result.values.getValue("error")
        hasNoRemoteAccess(result) -> "This Codespace cannot be updated from outside. It was probably made before June 2026, " +
            "without remote access. Delete it on github.com/codespaces and create a new one in a US region."
        result.httpCode == 401 -> "GitHub does not accept this account's saved token any more."
        result.httpCode == 403 -> "GitHub does not let this token open the Codespace. It needs a classic token with " +
            "the \"codespace\" permission. (${result.error})"
        result.error != null -> "Could not work inside the Codespace: ${result.error}"
        else -> "The update script ended with code ${result.exitCode}."
    }

    private fun summary(result: RemoteResult, version: ProjectVersion): String {
        val before = result.values["before"].orEmpty()
        val repository = result.values["repository"].orEmpty()
        return buildString {
            append(if (before == version.commit) "Runs the newest version (${version.short})."
                else "Updated from ${before.take(7)} to ${version.short}, server checked.")
            if (repository.startsWith("failed")) append(" Its GitHub repository was not changed (${repository.removePrefix("failed: ")}).")
            if (repository.startsWith("foreign")) append(" Its GitHub repository belongs to ${repository.removePrefix("foreign: ")} and was left alone.")
            result.values["backup"]?.let { append(" Its own commits are kept in the branch $it.") }
            result.values["stash"]?.let { append(" Its changed files are kept in the Git stash $it.") }
        }
    }

    private fun header(version: ProjectVersion, mode: String) =
        "SOURCE=${version.repository} TARGET=${version.commit} MODE=$mode\n"

    private fun saved(): JSONObject =
        runCatching { JSONObject(store.getString(PREF_VERIFIED, null).orEmpty()) }.getOrDefault(JSONObject())

    @Synchronized
    private fun remember(codespace: String, commit: String?) {
        // A null value removes the name.
        runCatching { store.putString(PREF_VERIFIED, saved().put(codespace, commit).toString()) }
    }

    private companion object {
        const val PREF_VERIFIED = "codespace_versions_json"
        const val IN_USE = "In use by the VPN. Connect through another Codespace, then update this one."
        const val NOT_RESTARTED = "The new files are installed, but GitHub did not restart the Codespace."
        val DOWN = setOf("shutdown", "shuttingdown", "stopped", "failed", "deleted", "archived")
        const val STOP_ATTEMPTS = 3
        const val SCRIPT_RESTART = 10
        const val SCRIPT_IN_USE = 12
        const val SCRIPT_REBUILD = 42
        const val PARALLEL = 3
        const val POLL_MS = 10_000L
        const val START_LIMIT_MS = 6 * 60_000L
        const val REBUILD_LIMIT_MS = 25 * 60_000L
        const val VERIFY_ATTEMPTS = 12
    }
}
