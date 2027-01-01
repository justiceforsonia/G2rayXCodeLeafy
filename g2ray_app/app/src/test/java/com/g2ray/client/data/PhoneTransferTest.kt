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

    @Test fun somebodyElseGetsOnlyTheChosenCodespaces() {
        populated()
        val third = repo.addAccount("Third", "", "third-space").id
        repo.addApiKey(other, "API", "token-of-the-other", kind = ApiKeyKind.GITHUB_TOKEN)
        repo.addApiKey(third, "API", "token-of-the-third", kind = ApiKeyKind.GITHUB_TOKEN)
        repo.addApiKey(owner, "Wake", "wake-key", kind = ApiKeyKind.WORKER_WAKE_SECRET)
        val shared = repo.transferSnapshot().only(listOf(owner, third))
        val (code, bytes) = encrypted(shared)
        val dest = InMemorySecureStore()
        AccountRepository(dest).restoreTransfer(PhoneTransfer.read(bytes.inputStream(), code))
        val got = AccountRepository(dest).transferSnapshot()
        assertEquals(listOf("Home", "Third"), got.accounts.map { it.displayName })
        assertEquals(listOf(true, false), got.accounts.map { it.isDefault })
        assertEquals(setOf(token, "token-of-the-third"), got.keys.map { it.encryptedValue }.toSet())
        assertEquals(repo.profiles.value.filter { it.accountId == owner }.map { it.rawUri }, got.profiles.map { it.rawUri })
        assertEquals(setOf(owner), got.bindings.keys)
        assertNull(got.worker)
        // It can be started at once, and neither the apps nor the websites of this phone are in it.
        assertEquals(owner, got.selection.accountId)
        assertNotNull(got.selection.profileId)
        assertEquals(com.g2ray.client.vpn.VpnSettingsSnapshot(standbyAccountId = third), got.settings)
        for (bad in listOf(emptyList(), listOf(owner, owner), listOf("unknown"))) {
            assertTrue(runCatching { repo.transferSnapshot().only(bad) }.isFailure)
        }
    }

    @Test fun aSharedCodespaceDoesNotChangeTheSettingsOfAnAppInUse() {
        populated()
        val dest = InMemorySecureStore()
        val to = AccountRepository(dest)
        val own = to.addAccount("Own", "", "own-space").id
        VpnEnginePreferences(dest).setIpv4OnlyEnabled(true)
        to.restoreTransfer(repo.transferSnapshot().only(listOf(owner)))
        val got = to.transferSnapshot()
        assertEquals(setOf("Own", "Home"), got.accounts.map { it.displayName }.toSet())
        assertEquals(own, got.selection.accountId)
        assertTrue(got.settings.ipv4OnlyEnabled)
        assertNull(got.settings.standbyAccountId)
    }

    @Test fun aSetupInUseIsCompletedAndKeepsItsOwnChoices() {
        val saved = populated()
        // The token that was saved last is the valid one.
        val snapshot = PortableSetup(saved.accounts, saved.keys.map { it.copy(updatedAt = it.updatedAt + 60_000) },
            saved.profiles, saved.selection, saved.worker, saved.bindings, saved.settings)
        val dest = InMemorySecureStore()
        val to = AccountRepository(dest)
        val prefs = VpnEnginePreferences(dest)
        prefs.setIpv4OnlyEnabled(false)
        val mine = to.addAccount("Existing", "", "old-space").id
        val twin = to.addAccount("Same Codespace", "", "demo-space").id
        to.setGitHubToken(twin, "older-token")
        val manual = snapshot.profiles.first { it.rawUri.contains("manual") }
        to.importProfiles(twin, listOf(VlessUriParser.parse(manual.rawUri).getOrThrow()))
        to.selectAccount(mine)
        val keptProfile = to.profiles.value.single()

        val outcome = to.restoreTransfer(snapshot)

        assertEquals(Triple(1, 1, 1), Triple(outcome.addedAccounts, outcome.changedAccounts, outcome.addedProfiles))
        assertEquals("Received 1 new Codespace and 1 new config; 1 saved Codespace updated.", outcome.summary)
        val loaded = AccountRepository(dest)
        assertEquals(listOf("old-space", "demo-space", "other-space"), loaded.accounts.value.map { it.codespaceName })
        assertEquals("Same Codespace", loaded.accounts.value[1].displayName)
        assertEquals(1, loaded.accounts.value.count { it.isDefault })
        assertEquals(mine, loaded.activeSelection.value.accountId)
        assertFalse(VpnEnginePreferences(dest).isIpv4OnlyEnabled())
        val rows = loaded.profiles.value.filter { it.accountId == twin }
        assertEquals(keptProfile, rows.first())
        assertEquals(2, rows.size)
        assertEquals(1, rows.count { it.isDefault })
        val keys = loaded.apiKeys.value.filter { it.accountId == twin && it.kind == ApiKeyKind.GITHUB_TOKEN }
        assertEquals(token, keys.single().encryptedValue)
        val pair = loaded.transferSnapshot().bindings.getValue(twin)
        assertEquals(listOf(rows.last().id), pair.managedIds)
        assertNull("the next sync has to look at the full list", pair.etag)

        val again = to.restoreTransfer(snapshot)
        assertEquals(Triple(0, 0, 0), Triple(again.addedAccounts, again.changedAccounts, again.addedProfiles))
        assertEquals("Everything was already here.", again.summary)
    }

    @Test fun anAccountCopyThatNowBelongsToAnotherCodespaceStaysSeparate() {
        val snapshot = populated()
        val dest = InMemorySecureStore()
        val to = AccountRepository(dest)
        to.restoreTransfer(snapshot)
        val renamed = PortableSetup(
            snapshot.accounts.map { if (it.id == other) it.copy(codespaceName = "third-space") else it },
            snapshot.keys, snapshot.profiles, snapshot.selection, snapshot.worker, snapshot.bindings, snapshot.settings)

        assertEquals(1, to.restoreTransfer(renamed).addedAccounts)

        assertEquals(setOf("demo-space", "other-space", "third-space"), to.accounts.value.map { it.codespaceName }.toSet())
        assertEquals(3, to.accounts.value.map { it.id }.toSet().size)
        AccountRepository(dest).transferSnapshot().validate()
    }

    @Test fun anotherG2RayOnThisPhoneGetsEverythingWithTheShortCode() = withSender { sender, _ ->
        val setup = populated()
        val offer = sender.open(setup)
        assertTrue(offer.code.matches(Regex("[0-9]{6}")))
        val wrong = if (offer.code == "000000") "000001" else "000000"
        assertThrows(DirectTransfer.WrongCode::class.java) { DirectTransfer.receiveOnThisPhone(wrong) }

        val received = DirectTransfer.receiveOnThisPhone(offer.code.take(3) + " " + offer.code.drop(3))

        assertEquals(setup.accounts, received.accounts)
        assertEquals(setup.keys, received.keys)
        assertEquals(setup.profiles, received.profiles)
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) { while (sender.offer.value?.sent != 1) kotlinx.coroutines.delay(10) }
        }
        sender.close()
        assertNull(sender.offer.value)
        assertThrows(DirectTransfer.NothingFound::class.java) { DirectTransfer.receiveOnThisPhone(offer.code) }
    }

    @Test fun guessingTheShortCodeClosesTheOffer() = withSender { sender, _ ->
        val offer = sender.open(repo.transferSnapshot())
        val wrong = if (offer.code == "000000") "000001" else "000000"
        repeat(5) { assertThrows(DirectTransfer.WrongCode::class.java) { DirectTransfer.receiveOnThisPhone(wrong) } }
        assertThrows(DirectTransfer.NothingFound::class.java) { DirectTransfer.receiveOnThisPhone(offer.code) }
    }

    @Test fun othersInTheNetworkCannotUseUpTheTriesForTheShortCode() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val here = java.util.concurrent.atomic.AtomicBoolean(false)
        val sender = DirectSender(scope, { here.get() }) { listOf("192.168.43.1") }
        try {
            val offer = sender.open(populated())
            repeat(6) { assertThrows(DirectTransfer.WrongCode::class.java) { DirectTransfer.receiveOnThisPhone(offer.code) } }
            here.set(true)
            assertEquals(2, DirectTransfer.receiveOnThisPhone(offer.code).accounts.size)
        } finally { sender.close() }
    }

    @Test fun aStandbyWhoseAccountIsGoneDoesNotPreventACopy() {
        populated()
        com.g2ray.client.vpn.VpnEnginePreferences(store).setStandbyAccountId("gone")
        val copy = repo.transferSnapshot()
        copy.validate()
        assertNull(copy.settings.standbyAccountId)
    }

    @Test fun anotherPhoneUsesTheScannedLinkAndNeverPublicAddresses() = withSender { sender, _ ->
        val setup = populated()
        val link = requireNotNull(sender.open(setup).link)
        val (hosts, port, key) = requireNotNull(DirectTransfer.parseLink(link))
        assertEquals(listOf("192.168.43.1"), hosts)
        // The test has no second phone, so its sockets lead back to this computer.
        val received = DirectTransfer.receiveFromLink(link, listOf {
            object : java.net.Socket() {
                override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) =
                    super.connect(java.net.InetSocketAddress("127.0.0.1", port), timeout)
            }
        })
        assertEquals(setup.profiles, received.profiles)
        for (bad in listOf("", "https://example.com", "G2RAY-SEND-1 8.8.8.8 $port $key",
            "G2RAY-SEND-1 192.168.1.2,example.com $port $key", "G2RAY-SEND-1 192.168.1.2 99999 $key")) {
            assertNull(bad, DirectTransfer.parseLink(bad))
        }
    }

    private fun withSender(test: (DirectSender, kotlinx.coroutines.CoroutineScope) -> Unit) {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val sender = DirectSender(scope) { listOf("192.168.43.1") }
        try { test(sender, scope) } finally { sender.close() }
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
