package com.g2ray.client.data

import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.VpnEngineMode
import com.g2ray.client.network.SyncPair
import com.g2ray.client.network.SyncPlan
import com.g2ray.client.network.SyncResult
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.vpn.RoutingAction
import com.g2ray.client.vpn.RoutingPolicy
import com.g2ray.client.vpn.RoutingRule
import com.g2ray.client.vpn.VpnEnginePreferences
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhoneTransferTest {
    private val store = InMemorySecureStore()
    private val repo = AccountRepository(store)
    private val owner = repo.addAccount("Home", "", "demo-space").id
    private val other = repo.addAccount("Backup", "", "other-space").id
    private val prefs = VpnEnginePreferences(store)
    private val token = "synthetic-test-value"
    private val etag = "\"" + "b".repeat(64) + "\""

    private fun populated(): PortableSetup {
        repo.addApiKey(owner, "API", token, kind = ApiKeyKind.GITHUB_TOKEN)
        repo.setWorkerControlPlane("https://worker.example", null, "synthetic-worker-secret")
        val host = "demo-space-443.app.github.dev"
        fun parsed(path: String) = VlessUriParser.parse(
            "vless://11111111-1111-4111-8111-111111111111@$host:443?encryption=none&security=tls" +
                "&sni=$host&host=$host&type=xhttp&path=/$path&mode=packet-up&alpn=h2#$path"
        ).getOrThrow()
        repo.importProfiles(owner, listOf(parsed("manual")))
        repo.applySync(SyncPlan.stage(owner, null, SyncPair("demo-space", 8088, "a".repeat(64)),
            repo.profiles.value, SyncResult.Bundle(listOf(parsed("paired")), etag)), true)
        prefs.setMode(VpnEngineMode.XrayNative)
        prefs.setFastDnsEnabled(true)
        prefs.setIpv4OnlyEnabled(true)
        prefs.setAutoRouteOptimizationEnabled(false)
        prefs.setStandbyAccountId(other)
        prefs.setRoutingPolicy(RoutingPolicy(true, listOf("example.net"), setOf("test.app"),
            true, listOf(RoutingRule(RoutingAction.Block, domains = listOf("domain:example.org")))))
        prefs.setDiagnosticsEnabled(true)
        return repo.transferSnapshot()
    }

    private fun encrypted(setup: PortableSetup): Pair<String, ByteArray> {
        val output = ByteArrayOutputStream()
        val code = PhoneTransfer.write(setup, output)
        return code to output.toByteArray()
    }

    @Test fun restoresCredentialsManualAndSyncedRoutesAndSettingsInOneWrite() {
        val setup = populated()
        val (code, bytes) = encrypted(setup)
        assertFalse(bytes.decodeToString().contains(token))
        val dest = InMemorySecureStore()
        val to = AccountRepository(dest)
        val restored = PhoneTransfer.read(bytes.inputStream(), code.lowercase().replace("-", " "))
        to.restoreTransfer(restored)
        assertEquals(1, dest.atomicWriteCount)
        val loaded = AccountRepository(dest).transferSnapshot()
        assertEquals(setup.accounts, loaded.accounts)
        assertEquals(setup.keys, loaded.keys)
        assertEquals(setup.profiles, loaded.profiles)
        assertEquals(setup.worker, loaded.worker)
        assertEquals(setup.selection, loaded.selection)
        assertEquals(prefs.readSettings().copy(diagnosticsEnabled = false), loaded.settings)
        assertTrue(loaded.bindings.getValue(owner).automatic)
        assertEquals(setup.bindings.getValue(owner).managedIds, loaded.bindings.getValue(owner).managedIds)
        assertEquals(1, loaded.bindings.getValue(owner).managedIds.size)
        assertEquals("a".repeat(64), loaded.bindings.getValue(owner).secret)
        assertEquals(etag, loaded.bindings.getValue(owner).etag)
    }

    @Test fun freshKeysWrongCodesAndTampering() {
        val snapshot = repo.transferSnapshot()
        val (code, bytes) = encrypted(snapshot)
        val (otherCode, second) = encrypted(snapshot)
        assertNotEquals(code, otherCode)
        assertFalse(bytes.contentEquals(second))
        for (invalid in listOf("", "0000", otherCode)) {
            assertThrows(Exception::class.java) { PhoneTransfer.read(bytes.inputStream(), invalid) }
        }
        for (offset in listOf(0, 16, 32, bytes.lastIndex)) {
            val modified = bytes.clone()
            modified[offset] = (modified[offset].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { PhoneTransfer.read(modified.inputStream(), code) }
        }
        for (bad in listOf(bytes.copyOf(bytes.size - 1), bytes + 0, ByteArray(4_200_000))) {
            assertThrows(Exception::class.java) { PhoneTransfer.read(bad.inputStream(), code) }
        }
    }

    @Test fun rejectsNonEmptyDestinationEvenAfterPreview() {
        val snapshot = populated()
        val dest = InMemorySecureStore()
        val to = AccountRepository(dest)
        val prefs = VpnEnginePreferences(dest)
        prefs.setIpv4OnlyEnabled(true)
        assertThrows(IllegalStateException::class.java) { to.restoreTransfer(snapshot) }
        assertTrue(prefs.isIpv4OnlyEnabled())
        prefs.setIpv4OnlyEnabled(false)
        to.addAccount("Existing", "", "old-space")
        assertThrows(IllegalStateException::class.java) { to.restoreTransfer(snapshot) }
        assertEquals("old-space", AccountRepository(dest).accounts.value.single().codespaceName)
    }

    @Test fun rejectsMismatchedOwnershipAndMetadata() {
        val setup = populated()
        val row = setup.profiles.first()
        fun validate(profiles: List<com.g2ray.client.model.StoredG2RayProfile> = setup.profiles,
                     id: String = owner) =
            PortableSetup(setup.accounts, setup.keys, profiles, setup.selection, setup.worker,
                mapOf(id to setup.bindings.getValue(owner)), setup.settings).validate()
        assertThrows(Exception::class.java) { validate(id = other) }
        val legacy = row.copy(rawUri = row.rawUri.replace("path=${row.path}", "path=/a+b%2Bc"), path = "/a b+c")
        validate(listOf(legacy) + setup.profiles.drop(1))
        assertThrows(Exception::class.java) { validate(listOf(legacy.copy(path = "/a b c")) + setup.profiles.drop(1)) }
        assertThrows(Exception::class.java) { validate(setup.profiles + row) }
        assertThrows(Exception::class.java) { validate(listOf(row.copy(address = "bad.test")) + setup.profiles.drop(1)) }
        assertThrows(Exception::class.java) { validate(setup.profiles.map { it.copy(accountId = other) }) }
    }

    @Test fun failedWriteDoesNotPublishPartialState() {
        val snapshot = populated()
        val dest = InMemorySecureStore()
        val to = AccountRepository(dest)
        dest.shouldFail = true
        assertThrows(IllegalStateException::class.java) { to.restoreTransfer(snapshot) }
        assertEquals(0, dest.atomicWriteCount)
        assertTrue(to.accounts.value.isEmpty() && to.profiles.value.isEmpty() && to.pairedIds.value.isEmpty())
        assertFalse(VpnEnginePreferences(dest).isIpv4OnlyEnabled())
    }
}
