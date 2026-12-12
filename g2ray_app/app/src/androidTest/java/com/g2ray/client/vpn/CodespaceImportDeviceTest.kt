package com.g2ray.client.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.g2ray.client.G2RayApplication
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.parser.VlessUriParser
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Operator-only additive sync. A raw export never belongs in arguments, logs or shared storage. */
@RunWith(AndroidJUnit4::class)
class CodespaceImportDeviceTest {
    @Test fun importMissingRoutesFromPrivateBundle() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit liveImport opt-in required", args.getString("liveImport") == "true")
        val expected = requireNotNull(args.getString("expectedCodespace"))
        val digest = requireNotNull(args.getString("bundleSha256"))
        require(digest.matches(Regex("[0-9a-f]{64}")))
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val input = File(context.cacheDir, "g2ray-import-$digest.json")
        val bytes = try {
            require(input.isFile && input.length() in 1L..1_048_576L)
            input.readBytes()
        } finally {
            check(!input.exists() || input.delete()) { "Could not discard temporary private import" }
        }
        check(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == digest)
        val bundle = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            ?: error("Invalid export")
        require(bundle.optInt("schema_version") == 2 && bundle.optString("codespace_name") == expected)
        val configs = requireNotNull(bundle.optJSONArray("configs"))
        require(configs.length() in 1..256)
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.getNetworkCapabilities(network.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
        // The test process starts with Disabled; an explicitly stopped service publishes Disconnected.
        check(SocketProtector.vpnService == null)
        check(VpnStateRepository.state.value.tunnelState in setOf(TunnelState.Disabled, TunnelState.Disconnected))
        val repo = context.accountRepository
        check(repo.loadError.value == null)
        val prefs = VpnEnginePreferences(context.secureStore)
        val before = prefs.readSettings()
        val selection = repo.activeSelection.value
        val account = repo.accounts.value.single { it.enabled && it.codespaceName == expected }
        require(account.id == selection.accountId || account.id == before.standbyAccountId)
        val old = repo.profiles.value
        val saved = old.filter { it.accountId == account.id }.mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
        val known = saved.mapTo(mutableSetOf(), VlessUriParser::semanticRouteKey)
        val parsed = (0 until configs.length()).map { index ->
            val profile = VlessUriParser.parse(configs.optString(index)).getOrNull()
                ?: error("Invalid profile at index $index")
            require(profile.security == "tls" && !profile.allowInsecure &&
                CodespaceProfileIdentity.matches(profile.copy(hostHeader = null), expected) &&
                CodespaceProfileIdentity.matches(profile.copy(sni = null), expected) &&
                saved.any { it.uuid == profile.uuid && CodespaceProfileIdentity.matches(it, expected) }) {
                "Unexpected workspace or changed credential at index $index"
            }
            profile
        }
        val missing = parsed.filter { known.add(VlessUriParser.semanticRouteKey(it)) }
        repo.importProfiles(account.id, missing)
        val current = repo.profiles.value
        check(current.size == old.size + missing.size && current.containsAll(old))
        check(repo.activeSelection.value == selection && prefs.readSettings() == before)
        val routes = current.filter { it.accountId == account.id }
        val keys = routes.mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
            .mapTo(mutableSetOf(), VlessUriParser::semanticRouteKey)
        check(parsed.all { VlessUriParser.semanticRouteKey(it) in keys })
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "\nLIVE_IMPORT exported=${parsed.size} added=${missing.size} saved=${routes.size} " +
                "all_present=true selection_unchanged=true settings_unchanged=true\n")
        })
    }
}
