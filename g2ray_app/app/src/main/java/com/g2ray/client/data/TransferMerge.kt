package com.g2ray.client.data

import com.g2ray.client.model.ActiveSelection
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.G2RayAccount
import com.g2ray.client.model.G2RayApiKey
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.network.SyncBinding
import com.g2ray.client.vpn.VpnSettingsSnapshot
import java.util.UUID

internal data class TransferOutcome(
    val addedAccounts: Int, val changedAccounts: Int, val addedProfiles: Int, val settings: VpnSettingsSnapshot
) {
    val summary: String get() = if (addedAccounts + changedAccounts == 0) "Everything was already here."
        else "Received ${counted(addedAccounts, "new Codespace")} and ${counted(addedProfiles, "new config")}" +
            if (changedAccounts > 0) "; ${counted(changedAccounts, "saved Codespace")} updated." else "."
}

internal fun counted(count: Int, word: String) = if (count == 1) "1 $word" else "$count ${word}s"

/** Adds a received setup to the saved one. Nothing that is already saved gets lost. */
internal class TransferMerge(
    accounts: List<G2RayAccount>, keys: List<G2RayApiKey>, profiles: List<StoredG2RayProfile>,
    bindings: Map<String, SyncBinding>
) {
    val accounts = accounts.toMutableList()
    val keys = keys.toMutableList()
    val profiles = profiles.toMutableList()
    val bindings = bindings.toMutableMap()
    var selection = ActiveSelection(null, null, null)
        private set
    var addedAccounts = 0
        private set
    var changedAccounts = 0
        private set
    var addedProfiles = 0
        private set
    private val usedIds = (accounts.map { it.id } + keys.map { it.id } + profiles.map { it.id }).toMutableSet()

    private fun freeId(wanted: String): String =
        (if (wanted in usedIds) UUID.randomUUID().toString() else wanted).also(usedIds::add)

    private fun G2RayAccount.space() = codespaceName?.trim()?.lowercase().orEmpty()

    fun add(setup: PortableSetup): TransferMerge {
        val accountIds = mutableMapOf<String, String>()
        val profileIds = mutableMapOf<String, String>()
        val keyIds = mutableMapOf<String, String>()
        for (incoming in setup.accounts) {
            // The Codespace says which accounts are the same. The id alone does not, because
            // someone may have entered another Codespace in the copy of an account.
            val local = accounts.firstOrNull { it.space().isNotEmpty() && it.space() == incoming.space() }
                ?: accounts.firstOrNull { it.id == incoming.id && (it.space().isEmpty() || incoming.space().isEmpty()) }
            val id = local?.id ?: freeId(incoming.id)
            accountIds[incoming.id] = id
            var changed = false

            val saved = profiles.filter { it.accountId == id }
            val byUri = saved.associateBy { it.rawUri.trim() }.toMutableMap()
            for (row in setup.profiles.filter { it.accountId == incoming.id }) {
                profileIds[row.id] = byUri[row.rawUri.trim()]?.id ?: row.copy(
                    id = freeId(row.id), accountId = id, isDefault = row.isDefault && saved.isEmpty()
                ).also {
                    byUri[it.rawUri.trim()] = it
                    profiles += it
                    addedProfiles++
                    changed = true
                }.id
            }
            for (key in setup.keys.filter { it.accountId == incoming.id }) {
                val same = keys.firstOrNull { it.accountId == id && it.kind == key.kind && it.encryptedValue == key.encryptedValue }
                val older = keys.firstOrNull { it.accountId == id && it.kind == key.kind && key.kind == ApiKeyKind.GITHUB_TOKEN }
                keyIds[key.id] = when {
                    same != null -> same.id
                    // An account has one GitHub token; the one saved last is the valid one.
                    older != null -> older.id.also {
                        if (key.updatedAt > older.updatedAt) {
                            keys[keys.indexOf(older)] = older.copy(encryptedValue = key.encryptedValue,
                                enabled = key.enabled, updatedAt = key.updatedAt)
                            changed = true
                        }
                    }
                    else -> key.copy(id = freeId(key.id), accountId = id).also { keys += it; changed = true }.id
                }
            }
            if (local == null) {
                accounts += incoming.copy(id = id, isDefault = incoming.isDefault && accounts.none { it.isDefault },
                    lastSelectedProfileId = incoming.lastSelectedProfileId?.let(profileIds::get))
                addedAccounts++
            } else {
                val completed = local.copy(
                    codespaceName = local.codespaceName?.takeIf { it.isNotBlank() } ?: incoming.codespaceName,
                    workerBaseUrl = local.workerBaseUrl.ifBlank { incoming.workerBaseUrl },
                    fallbackWorkerBaseUrl = local.fallbackWorkerBaseUrl ?: incoming.fallbackWorkerBaseUrl,
                    workerCodespaceId = local.workerCodespaceId ?: incoming.workerCodespaceId
                )
                if (completed != local) {
                    accounts[accounts.indexOf(local)] = completed
                    changed = true
                }
                if (changed) changedAccounts++
            }
            // A pairing is only valid for exactly the Codespace name of its account.
            setup.bindings[incoming.id]?.takeIf { pair ->
                pair.space == accounts.first { it.id == id }.codespaceName
            }?.let { pair ->
                val managed = pair.managedIds.mapNotNull(profileIds::get)
                val existing = bindings[id]
                // Without its validator the next sync fetches the full list once and settles any difference.
                bindings[id] = if (existing == null) SyncBinding(pair.space, pair.port, pair.secret, null, managed, pair.automatic)
                    else existing.withoutValidator((existing.managedIds + managed.filter { mine ->
                        saved.none { it.id == mine }
                    }).distinct())
            }
        }
        val from = setup.selection
        selection = ActiveSelection(from.accountId?.let(accountIds::get), from.profileId?.let(profileIds::get),
            from.apiKeyId?.let(keyIds::get))
        return this
    }
}
