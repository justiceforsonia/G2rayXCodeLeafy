package com.g2ray.client.parser

import com.g2ray.client.model.G2RayProfile
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object CodespaceProfileIdentity {
    private val originHost = Regex("^([a-z0-9][a-z0-9-]*)-([0-9]{1,5})\\.app\\.github\\.dev$")

    /** Accepts what people copy: the plain name, the editor address or any forwarded address. */
    fun nameFromInput(value: String): String {
        val host = value.trim().substringAfter("://").substringBefore('/').substringBefore('?').lowercase()
        nameFromAuthority(host)?.let { return it }
        return host.removeSuffix(".github.dev").trim()
    }

    /** "fluffy-space-robot-abc123" is shown as "Fluffy space robot". */
    fun displayName(codespaceName: String): String {
        val words = codespaceName.split('-').filter { it.isNotEmpty() }
        val readable = if (words.size > 1 && words.last().any(Char::isDigit)) words.dropLast(1) else words
        return readable.joinToString(" ").replaceFirstChar(Char::uppercaseChar).ifBlank { "Codespace" }
    }

    fun matches(profile: G2RayProfile, codespaceName: String): Boolean {
        val names = knownNames(profile)
        return names.isNotEmpty() && names.all { it.equals(codespaceName.trim(), ignoreCase = true) }
    }

    fun conflictsWith(profile: G2RayProfile, codespaceName: String): Boolean =
        knownNames(profile).any { !it.equals(codespaceName.trim(), ignoreCase = true) }

    fun hasKnownOrigin(profile: G2RayProfile): Boolean = knownNames(profile).isNotEmpty()

    private fun knownNames(profile: G2RayProfile): Set<String> =
        listOfNotNull(profile.sni, profile.hostHeader).mapNotNull(::nameFromAuthority).toSet()

    private fun nameFromAuthority(value: String): String? {
        val authority = value.trim()
        if (authority.isEmpty() || authority.any { it.isWhitespace() || it in "/\\?#@" }) return null
        val url = "https://$authority".toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.encodedPath != "/" || url.query != null || url.fragment != null) return null
        val match = originHost.matchEntire(url.host.removeSuffix(".")) ?: return null
        val forwardedPort = match.groupValues[2].toIntOrNull() ?: return null
        return match.groupValues[1].takeIf { forwardedPort in 1..65535 }
    }
}
