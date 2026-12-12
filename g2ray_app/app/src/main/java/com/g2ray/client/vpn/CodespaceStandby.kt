package com.g2ray.client.vpn

import com.g2ray.client.model.G2RayAccount
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.confirmsStoppedCodespace
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.parser.VlessUriParser

internal data class CodespaceStandby(
    val accountId: String,
    val codespaceName: String,
    val displayName: String,
    val profile: G2RayProfile
)

// Bound to a single loaded core, never persisted. Either profile may have
// changed since startup, even if the two account IDs are unchanged.
internal class LoadedStandbyPair(
    private val primaryId: String,
    private val primary: G2RayProfile,
    private val backup: CodespaceStandby,
    private val alternatives: List<G2RayProfile> = emptyList()
) {
    // Accessed only inside the lifecycle mutex. Remember the actual edge so a
    // failed handback can restore the exact path that carried traffic.
    var standbyEdge: Int = 0
        private set

    val hasAlternatives: Boolean get() = alternatives.isNotEmpty()

    fun selectEdge(index: Int?, saved: List<StoredG2RayProfile>): Boolean {
        standbyEdge = 0
        if (index == null || index !in 0..alternatives.size) return false
        if (index > 0 && saved.none {
                it.accountId == backup.accountId && it.rawUri == alternatives[index - 1].rawUri
            }) return false
        standbyEdge = index
        return true
    }

    fun direction(fromId: String, from: G2RayProfile, toId: String, to: G2RayProfile): Boolean? = when {
        fromId == primaryId && from == primary && toId == backup.accountId && to == backup.profile -> true
        fromId == backup.accountId && from == backup.profile && toId == primaryId && to == primary -> false
        else -> null
    }
}

// A failing tunnel can lose its listener long before GitHub finishes shutting down.
// This authorizes trying an existing route only, never sending a start or stop.
internal fun GitHubCodespaceResponse?.allowsRunningStandby(expectedName: String): Boolean =
    confirmsStoppedCodespace(expectedName) || (this != null && name == expectedName &&
        pending_operation == false && state?.trim().equals("ShuttingDown", ignoreCase = true))

internal fun selectCodespaceStandby(
    primaryAccountId: String,
    primaryCodespaceName: String,
    primaryProfile: G2RayProfile,
    standbyAccountId: String?,
    accounts: List<G2RayAccount>,
    profiles: List<StoredG2RayProfile>
): CodespaceStandby? {
    if (standbyAccountId == null || standbyAccountId == primaryAccountId ||
        !primaryProfile.matchesStandbyOrigin(primaryCodespaceName)
    ) return null
    val account = accounts.firstOrNull { it.id == standbyAccountId && it.enabled } ?: return null
    val codespace = account.codespaceName?.trim()?.takeIf {
        it.isNotEmpty() && !it.equals(primaryCodespaceName.trim(), ignoreCase = true)
    } ?: return null
    val profile = standbyProfileFor(account, profiles) ?: return null
    return CodespaceStandby(account.id, codespace, account.displayName, profile)
}

internal fun standbyProfileFor(account: G2RayAccount, profiles: List<StoredG2RayProfile>): G2RayProfile? {
    val codespace = account.codespaceName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (!account.enabled) return null
    return profiles.asSequence()
        .filter { it.accountId == account.id }
        .sortedWith(compareByDescending<StoredG2RayProfile> { it.id == account.lastSelectedProfileId }
            .thenByDescending { it.isDefault })
        .mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
        .firstOrNull { it.matchesStandbyOrigin(codespace) }
}

private fun G2RayProfile.matchesStandbyOrigin(name: String): Boolean {
    if (security != "tls" || allowInsecure || sni.isNullOrBlank() || hostHeader.isNullOrBlank()) return false
    // A matching SNI alone does not prove which workspace the HTTP request reaches.
    if (!CodespaceProfileIdentity.matches(copy(hostHeader = null), name) ||
        !CodespaceProfileIdentity.matches(copy(sni = null), name)
    ) return false
    return !address.removeSuffix(".").endsWith(".app.github.dev", ignoreCase = true) ||
        CodespaceProfileIdentity.matches(copy(sni = address, hostHeader = null), name)
}
