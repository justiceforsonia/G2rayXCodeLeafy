package com.g2ray.client.ui

import android.os.SystemClock
import com.g2ray.client.data.AccountRepository
import com.g2ray.client.model.AppConnectionState
import com.g2ray.client.model.G2RayAccount
import com.g2ray.client.model.TunnelState
import com.g2ray.client.network.ConfigSync
import kotlinx.coroutines.sync.withPermit
import com.g2ray.client.network.SyncBinding
import com.g2ray.client.network.SyncPair
import com.g2ray.client.network.SyncPlan
import com.g2ray.client.network.SyncResult
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.parser.VlessUriParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class SyncView(
    val message: String,
    val plan: SyncPlan? = null,
    val busy: Boolean = false,
    val error: Boolean = false,
    val retryAfterWake: Boolean = false,
    val notReadyYet: Boolean = false,
    val deferredAddition: Boolean = false
)

internal class ConfigSyncController(
    private val repository: AccountRepository,
    private val scope: CoroutineScope,
    private val client: ConfigSync = ConfigSync(),
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val waitForForwarding: suspend () -> Unit = { delay(15_000L) },
    private val connectedAppendAllowed: (String) -> Boolean = { false },
    private val hasOwnerToken: (String) -> Boolean = { false },
    private val ownerToken: suspend (String) -> OwnerToken = { OwnerToken.None },
    private val onRoutesChanged: (String) -> Unit = {},
    private val writable: () -> Boolean
) {
    /** The GitHub token of an account, released only after GitHub confirmed the Codespace is this user's. */
    sealed interface OwnerToken {
        data object None : OwnerToken
        data object Asleep : OwnerToken
        class Confirmed(val space: String, val value: String) : OwnerToken { override fun toString() = "Confirmed" }
    }


    private val _results = MutableStateFlow<Map<String, SyncView>>(emptyMap())
    val results = _results.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()
    private val nextCheck = mutableMapOf<String, Long>()
    private val permits = kotlinx.coroutines.sync.Semaphore(2)

    private fun show(id: String, result: SyncView) {
        _results.update { it + (id to result) }
    }

    fun clear(id: String) {
        jobs.remove(id)?.cancel()
        _results.update { it - id }
    }

    suspend fun refreshOnForeground(connectRequested: Boolean, state: StateFlow<AppConnectionState>) {
        val id = repository.activeSelection.value.accountId ?: return
        if (!automaticAllowed(id)) return
        val binding = repository.pairing(id)
        fun stillSelected() = repository.activeSelection.value.accountId == id && repository.pairing(id) === binding
        fun verifiedPrimary(s: AppConnectionState) =
            s.tunnelState == TunnelState.Connected && s.tunnelVerified && !s.usingStandby &&
                s.activeAccountId == id
        suspend fun awaitPrimary() = withTimeoutOrNull(120_000L) {
            state.first { !stillSelected() || verifiedPrimary(it) }
            stillSelected() && verifiedPrimary(state.value)
        } == true
        // A tile launch can arrive while the old physical network is still the default.
        // Wait only for this foreground visit, without delaying startup or polling.
        if (connectRequested || state.value.tunnelState !in setOf(
                TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error
            )
        ) {
            if (!awaitPrimary()) return
        }
        if (!stillSelected()) return
        val before = results.value[id]
        refreshActiveIfDue()
        jobs[id]?.join()

        // The VPN port can be ready before the private sync service is forwarded.
        // Retry only this automatic failure, once, while the same visit is active.
        val failed = results.value[id]?.takeIf { it !== before && it.retryAfterWake } ?: return
        if (!awaitPrimary()) return
        waitForForwarding()
        if (stillSelected() && verifiedPrimary(state.value) && results.value[id] === failed) {
            fetch(id, automatic = true, afterWake = true)
        }
    }

    fun refreshActiveIfDue() {
        val id = repository.activeSelection.value.accountId ?: return
        if (!automaticAllowed(id)) return
        // A change that only waited for the VPN to stop needs no further pause.
        val postponed = results.value[id]?.deferredAddition == true && writable()
        if (!postponed && elapsedMs() < (nextCheck[id] ?: 0L)) return
        fetch(id, automatic = true)
    }

    /** A pairing follows its own switch. Without one the app pairs by itself, unless the user removed it. */
    private fun automaticAllowed(id: String): Boolean {
        repository.pairing(id)?.let { return it.automatic }
        val account = repository.accounts.value.firstOrNull { it.id == id } ?: return false
        return account.enabled && account.automaticPairing && (hasOwnerToken(id) || linkPairs(account).isNotEmpty())
    }

    private fun linkPairs(account: G2RayAccount): List<SyncPair> {
        val space = account.codespaceName?.takeIf(ConfigSync::isSpace) ?: return emptyList()
        return repository.profiles.value.filter { it.accountId == account.id }
            .mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
            .filter { CodespaceProfileIdentity.matches(it, space) }
            .map { it.uuid.lowercase() }.distinct().takeLast(MAX_LINK_KEYS)
            .map { SyncPair.fromLink(space, it) }
    }

    /**
     * Pairs a Codespace that was just added or woken. Its config service answers a little later
     * than GitHub reports it running, and a new one first creates its config, so this keeps asking.
     */
    suspend fun pairWhenReady(id: String, patienceMs: Long = 180_000L): Boolean {
        val deadline = elapsedMs() + patienceMs
        while (automaticAllowed(id)) {
            fetch(id, automatic = true)
            jobs[id]?.join()
            val result = results.value[id]
            if (repository.pairing(id) != null && result?.error != true) return true
            if (result?.notReadyYet != true || elapsedMs() >= deadline) return false
            show(id, SyncView("Waiting for the Codespace to prepare its configs...", busy = true, notReadyYet = true))
            delay(RETRY_MS)
        }
        return false
    }

    private class Answer(val pair: SyncPair, val result: SyncResult)

    // Only accompanies answers without configs, which never save a pairing.
    private fun noPair(space: String) = SyncPair(space, SyncPair.DEFAULT_PORT, "0".repeat(64))

    /** Tries every proof the account has. A regenerated config changes the key, never the owner. */
    private suspend fun askAutomatically(account: G2RayAccount, previous: SyncBinding?, etag: String?): Answer {
        val space = requireNotNull(account.codespaceName)
        val pairs = (listOfNotNull(previous?.pair()) + linkPairs(account)).distinctBy { it.secret }
        var last: Answer? = null
        for (pair in pairs) {
            val result = client.fetch(pair, etag.takeIf { pair.secret == previous?.secret })
            last = Answer(pair, result)
            // GitHub's edge refuses every key on a private port, only the owner's token passes there.
            if (result == SyncResult.Status.PrivatePort) break
            if (result != SyncResult.Status.Unauthorized) return last
        }
        when (val token = ownerToken(account.id)) {
            OwnerToken.None -> Unit
            OwnerToken.Asleep -> return Answer(pairs.firstOrNull() ?: noPair(space), SyncResult.Status.Asleep)
            // The account can be edited while GitHub answers. The token goes only where GitHub confirmed the owner.
            is OwnerToken.Confirmed -> if (token.space == space) {
                val result = client.fetchAsOwner(space, token.value)
                val pair = (result as? SyncResult.Bundle)?.let { SyncPair.fromLink(space, it.profiles.first().uuid) }
                return Answer(pair ?: pairs.firstOrNull() ?: noPair(space), result)
            }
        }
        return last ?: Answer(noPair(space), SyncResult.Status.Unavailable)
    }

    fun fetch(id: String, code: String? = null, automatic: Boolean = false, afterWake: Boolean = false) {
        if (jobs[id]?.isActive == true) return
        val pending = results.value[id]
        if (pending?.plan != null && !(automatic && pending.deferredAddition)) {
            if (!automatic) show(id, SyncView("${pending.plan.summary}\nApply sync or Cancel before checking again.", pending.plan))
            return
        }
        val previous = repository.pairing(id)
        // A scanned QR is a preview, never permission to write.
        if (automatic && (code != null || !automaticAllowed(id))) return
        val scanned = try {
            code?.let(SyncPair::parse)
        } catch (_: Exception) {
            show(id, SyncView("Invalid pairing code.", error = true))
            return
        }
        val account = repository.accounts.value.firstOrNull { it.id == id }
        val space = account?.codespaceName?.takeIf(ConfigSync::isSpace)
        if (account == null || space == null || !account.enabled || (scanned?.space ?: previous?.space ?: space) != space) {
            if (!automatic) show(id, SyncView("Choose the matching enabled Codespace.", error = true))
            return
        }
        if (scanned == null && previous == null && !hasOwnerToken(id) && linkPairs(account).isEmpty()) {
            if (!automatic) show(id, SyncView("Add a GitHub token or one config link of this Codespace first.", error = true))
            return
        }
        val before = repository.profiles.value.filter { it.accountId == id }
        val selection = repository.activeSelection.value
        val etag = if (code == null && before.isNotEmpty()) previous?.etag else null
        show(id, SyncView("Checking configs...", busy = true))

        jobs[id] = scope.launch {
            try {
                val answer = permits.withPermit {
                    scanned?.let { Answer(it, client.fetch(it, null)) } ?: askAutomatically(account, previous, etag)
                }
                val pair = answer.pair
                val result = answer.result
                currentCoroutineContext().ensureActive()
                if (repository.pairing(id) !== previous ||
                    repository.accounts.value.none { it.id == id && it.enabled && it.codespaceName == pair.space }) {
                    show(id, SyncView("Account changed. Check again.", error = true))
                    return@launch
                }
                when (result) {
                    is SyncResult.RetryLater -> show(id, SyncView(
                        "Server requested a delay. Check again in ${(result.delayMs + 999) / 1000}s.", error = true
                    ))
                    is SyncResult.Status -> show(id, SyncView(
                        // Working configs do not depend on this check, so a sleeping host is no error for them.
                        result.text, error = result != SyncResult.Status.Current &&
                            !(automatic && previous == null && before.isNotEmpty()),
                        retryAfterWake = automatic && !afterWake && result.notReadyYet,
                        notReadyYet = result.notReadyYet
                    ))
                    is SyncResult.Bundle -> {
                        // Without a scanned QR the Codespace itself vouched for these configs.
                        val trusted = scanned == null
                        val plan = withContext(Dispatchers.Default) {
                            if (trusted) SyncPlan.stageAutomatically(id, previous, pair, before, result)
                            else SyncPlan.stage(id, previous, pair, before, result)
                        }
                        if (trusted && writable()) {
                            withContext(Dispatchers.IO) { repository.applySync(plan, previous?.automatic ?: true) }
                            show(id, SyncView(if (previous == null) "Paired automatically: ${plan.summary}"
                                else "Auto-sync: ${plan.summary}"))
                            if (plan.changesRoutes) onRoutesChanged(id)
                        } else if (automatic && previous == null && plan.additive && connectedAppendAllowed(id) &&
                            withContext(Dispatchers.IO) { repository.pairConnected(plan, selection) }
                        ) {
                            show(id, SyncView("Paired automatically: ${plan.summary}"))
                        } else if (automatic && plan.additive && plan.added.isEmpty()) {
                            if (plan.etag != null && plan.etag != previous?.etag && connectedAppendAllowed(id)) {
                                withContext(Dispatchers.IO) { repository.rememberUnchangedExport(plan, selection) }
                            }
                            show(id, SyncView(SyncResult.Status.Current.text))
                        } else if (automatic && plan.additive && connectedAppendAllowed(id) &&
                            withContext(Dispatchers.IO) { repository.appendConnectedRoutes(plan, selection) }
                        ) {
                            show(id, SyncView("Auto-sync: ${plan.summary}"))
                        } else {
                            // A running VPN only postpones an automatic change; a scanned QR waits for the user.
                            show(id, SyncView(plan.summary, plan, deferredAddition = trusted))
                        }
                    }
                }
                // Slow or sleeping hosts get a short retry window, never a busy retry loop.
                nextCheck[id] = elapsedMs() + when {
                    result is SyncResult.RetryLater -> result.delayMs.coerceAtLeast(1_000L)
                    (result as? SyncResult.Status)?.notReadyYet == true ||
                        results.value[id]?.deferredAddition == true -> 60_000L
                    else -> 15 * 60_000L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                nextCheck[id] = elapsedMs() + 60_000L
                show(id, SyncView("Could not complete sync. Check account and storage.", error = true))
            }
        }
    }

    fun apply(id: String, plan: SyncPlan, automatic: Boolean, keepRetired: Boolean = false) {
        if (results.value[id]?.plan !== plan || jobs[id]?.isActive == true) return
        if (!writable()) {
            show(id, SyncView("Stop VPN and finish other operations before applying.", plan, error = true))
            return
        }
        val keep = keepRetired && plan.retire.isNotEmpty()
        val accepted = if (keep) plan.keepingRetiredAsManual() else plan
        val note = if (keep) " / Kept as manual ${plan.retire.size}" else ""
        save(id, "Saved: ${accepted.summary}$note") { repository.applySync(accepted, automatic) }
    }

    fun unpair(id: String) {
        clear(id)
        save(id, "Pairing removed. Saved configs kept.") { repository.unpair(id) }
    }

    /** The user asks for what the app otherwise does by itself, also after an earlier Unpair. */
    fun pairNow(id: String) {
        if (jobs[id]?.isActive == true) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { repository.allowAutomaticPairing(id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                show(id, SyncView("Could not save. Refresh and check storage.", error = true))
                return@launch
            }
            fetch(id)
        }
    }

    fun setAutomatic(id: String, enabled: Boolean) {
        save(id, if (enabled) "Automatic refresh on." else "Automatic refresh off.") {
            repository.setAutomaticSync(id, enabled)
        }
    }

    private fun save(id: String, message: String, action: () -> Unit) {
        if (jobs[id]?.isActive == true) return
        show(id, SyncView("Saving...", busy = true))
        jobs[id] = scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                show(id, SyncView(message))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                show(id, SyncView("Could not save. Refresh and check storage.", error = true))
            }
        }
    }
}

private const val MAX_LINK_KEYS = 3
private const val RETRY_MS = 4_000L
