package com.g2ray.client.network

import com.g2ray.client.data.AccountRepository
import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.ui.ConfigSyncController
import com.g2ray.client.ui.ConfigSyncController.OwnerToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/** "Codespace name and token, or one link" has to be everything the user enters. */
@RunWith(RobolectricTestRunner::class)
class AutomaticPairingTest {
    private val store = InMemorySecureStore()
    private val repo = AccountRepository(store)
    private val space = "demo-space"
    private val current = "0a1b2c3d-0000-4000-8000-00000000abcd"
    private val old = "99999999-0000-4000-8000-00000000abcd"
    private val githubToken = "github_pat_" + "x".repeat(40)
    private val id = repo.saveAccountWithGitHubToken(null, "Demo", "", space, githubToken = githubToken).id
    private val requests = CopyOnWriteArrayList<Request>()
    private val changed = CopyOnWriteArrayList<String>()
    private var served = listOf("/a", "/b")
    private var serverUuid = current
    private var acceptsToken = true
    private var overrideCode: Int? = null

    private val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
        val request = chain.request().also { requests += it }
        val byLink = request.header("Authorization") == "Bearer " + SyncPair.fromLink(space, serverUuid).secret
        val byToken = acceptsToken && request.header("X-Github-Token") == githubToken
        val code = overrideCode ?: if (byLink || byToken) 200 else 401
        val links = served.joinToString(",") { "\"${link(it, serverUuid)}\"" }
        Response.Builder().request(request).code(code).message("fixture").protocol(Protocol.HTTP_1_1)
            .body((if (code == 200) """{"schema_version":2,"codespace_name":"$space","configs":[$links]}""" else "")
                .toResponseBody()).build()
    }.build()

    @After fun close() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun link(path: String, uuid: String = current, address: String = "$space-443.app.github.dev") =
        "vless://$uuid@$address:443?encryption=none&security=tls&sni=$space-443.app.github.dev" +
            "&host=$space-443.app.github.dev&type=xhttp&path=$path&mode=packet-up&alpn=h2#demo"

    private fun import(vararg links: String) =
        repo.importProfiles(id, links.map { VlessUriParser.parse(it).getOrThrow() })

    private fun paths() = repo.profiles.value.map { it.path }

    private fun sync(
        token: OwnerToken = OwnerToken.Confirmed(space, githubToken), writable: Boolean = true, connected: Boolean = false,
        now: () -> Long = { 0L }, action: suspend ConfigSyncController.(CoroutineScope) -> Unit
    ): ConfigSyncController {
        lateinit var controller: ConfigSyncController
        runBlocking {
            controller = ConfigSyncController(repo, this, ConfigSync(client), now, connectedAppendAllowed = { connected },
                hasOwnerToken = { token != OwnerToken.None }, ownerToken = { token },
                onRoutesChanged = { changed += it }) { writable }
            controller.action(this)
        }
        return controller
    }

    @Test fun theKeyOfALinkMatchesTheOneOfTheCodespace() {
        // The same value is pinned in tests/g2ray_sync_server_test.py.
        assertEquals("d267a76d977a00439354752d156feabf76d85de9a8fde98d2a0318300c356af3",
            SyncPair.fromLink("demo-space", "0A1B2C3D-0000-4000-8000-00000000abcd").secret)
    }

    @Test fun nameAndTokenAreEnoughForAllConfigsAndASelectedRoute() {
        sync { refreshActiveIfDue() }
        assertEquals(listOf("/a", "/b"), paths())
        assertEquals(repo.profiles.value.first().id, repo.activeSelection.value.profileId)
        assertTrue(repo.pairing(id)!!.automatic)
        assertEquals(listOf(id), changed)
        assertNull("The token is only the first proof", requests.single().header("Authorization"))
        served = listOf("/a", "/b", "/c")
        sync { refreshActiveIfDue() }
        assertEquals(listOf("/a", "/b", "/c"), paths())
        assertNull("Later checks use the key of the links", requests.last().header("X-Github-Token"))
        assertTrue(repo.reloadSavedData())
        assertEquals(3, repo.pairing(id)!!.managedIds.size)
    }

    @Test fun oneManualLinkBringsTheOthersWithoutAnyToken() {
        val manual = import(link("/a")).single()
        sync(OwnerToken.None) { fetch(id, automatic = true) }
        assertEquals(listOf("/a", "/b"), paths())
        assertEquals(manual.id, repo.activeSelection.value.profileId)
        assertFalse("The user's own link stays the user's", manual.id in repo.pairing(id)!!.managedIds)
        assertTrue(requests.none { it.header("X-Github-Token") != null })
    }

    @Test fun theTokenIsNeverSentBeforeGitHubConfirmedTheOwner() {
        // The last one: the user corrected the Codespace name while GitHub answered for another.
        for (state in listOf(OwnerToken.None, OwnerToken.Asleep, OwnerToken.Confirmed("other-space", githubToken)))
            sync(state) { fetch(id, automatic = true) }
        assertTrue(requests.isEmpty())
        assertNull(repo.pairing(id))
    }

    @Test fun aRegeneratedConfigReplacesDeadLinksButNoOthers() {
        sync { refreshActiveIfDue() }
        val scanned = VlessUriParser.withEndpointAddress(VlessUriParser.parse(link("/a")).getOrThrow(), "20.85.77.48").getOrThrow()
        repo.importProfiles(id, listOf(scanned))
        val front = import(link("/a", old, "front.example").replace("$space-443.app.github.dev", "front.example")).single()
        serverUuid = "11111111-0000-4000-8000-000000000000"
        served = listOf("/n")
        sync { refreshActiveIfDue() }
        assertEquals(setOf(front.rawUri, link("/n", serverUuid)), repo.profiles.value.map { it.rawUri }.toSet())
        assertEquals(SyncPair.fromLink(space, serverUuid).secret, repo.pairing(id)!!.secret)
        assertTrue(repo.profiles.value.any { it.id == repo.activeSelection.value.profileId })
    }

    @Test fun aRouteThatOnlyLeftTheExportIsKept() {
        sync { refreshActiveIfDue() }
        val far = VlessUriParser.withEndpointAddress(VlessUriParser.parse(link("/a")).getOrThrow(), "20.85.77.48").getOrThrow()
        repo.importProfiles(id, listOf(far))
        val handmade = import(link("/handmade")).single()
        sync { refreshActiveIfDue() }
        assertEquals(4, repo.profiles.value.size)
        served = listOf("/a")
        sync { refreshActiveIfDue() }
        assertEquals("Only the synced path the Codespace no longer serves goes",
            listOf("/a", "/a", "/handmade"), paths())
        assertTrue(repo.profiles.value.any { it.id == handmade.id })
    }

    @Test fun unpairIsFinalUntilTheUserAsksAgain() {
        sync { refreshActiveIfDue() }
        sync { unpair(id) }
        val before = requests.size
        sync { refreshActiveIfDue(); fetch(id, automatic = true); assertFalse(pairWhenReady(id)) }
        assertEquals(before, requests.size)
        assertNull(AccountRepository(store).pairing(id))
        assertFalse(AccountRepository(store).accounts.value.single().automaticPairing)
        sync { pairNow(id) }
        assertNotNull(repo.pairing(id))
        assertTrue(repo.accounts.value.single().automaticPairing)
    }

    @Test fun aRunningVpnOnlyGetsAdditionalRoutes() {
        import(link("/a"))
        val before = repo.profiles.value
        val selection = repo.activeSelection.value
        sync(writable = false, connected = true) { refreshActiveIfDue() }
        assertEquals(before, repo.profiles.value.take(1))
        assertEquals(listOf("/a", "/b"), paths())
        assertEquals(selection, repo.activeSelection.value)
        assertNotNull(repo.pairing(id))
        // A changed credential has to wait until the VPN is off, and then needs no further pause.
        serverUuid = "11111111-0000-4000-8000-000000000000"
        var free = false
        runBlocking {
            val controller = ConfigSyncController(repo, this, ConfigSync(client), { 0L }, connectedAppendAllowed = { !free },
                hasOwnerToken = { true }, ownerToken = { OwnerToken.Confirmed(space, githubToken) }) { free }
            controller.fetch(id, automatic = true)
            coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            assertEquals(2, repo.profiles.value.count { it.rawUri.contains(current) })
            free = true
            controller.refreshActiveIfDue()
        }
        assertEquals(0, repo.profiles.value.count { it.rawUri.contains(current) })
        assertEquals(listOf("/a", "/b"), paths())
    }

    @Test fun aNewCodespaceIsAskedAgainUntilItsConfigsExist() {
        var now = 0L
        overrideCode = 404
        val controller = sync(now = { now }) {
            assertFalse(pairWhenReady(id, patienceMs = 0L))
        }
        assertTrue(controller.results.value.getValue(id).notReadyYet)
        overrideCode = 302
        sync(now = { now }) { assertFalse(pairWhenReady(id, patienceMs = 0L)) }
        overrideCode = null
        sync(now = { now }) { assertTrue(pairWhenReady(id, patienceMs = 0L)) }
        assertEquals(listOf("/a", "/b"), paths())
        now += 1
        overrideCode = 401
        acceptsToken = false
        sync(now = { now }) { assertFalse("A refusal is final", pairWhenReady(id, patienceMs = 60_000L)) }
    }

    @Test fun theNewestCodespaceIsSelectedAndItsNameMayBePastedAsAnAddress() {
        val second = repo.saveAccountWithGitHubToken(null, "Second", "", "second-space")
        assertEquals(second.id, repo.activeSelection.value.accountId)
        repo.saveAccountWithGitHubToken(id, "Demo", "", space)
        assertEquals("Editing does not switch", second.id, repo.activeSelection.value.accountId)
        for (input in listOf("fluffy-robot-abc123", " Fluffy-Robot-abc123 ", "https://fluffy-robot-abc123.github.dev/",
            "https://fluffy-robot-abc123-443.app.github.dev/x?y=1", "fluffy-robot-abc123-8443.app.github.dev")) {
            assertEquals(input, "fluffy-robot-abc123", CodespaceProfileIdentity.nameFromInput(input))
        }
        assertEquals("Fluffy robot", CodespaceProfileIdentity.displayName("fluffy-robot-abc123"))
        assertEquals("Codespace", CodespaceProfileIdentity.displayName(""))
    }
}
