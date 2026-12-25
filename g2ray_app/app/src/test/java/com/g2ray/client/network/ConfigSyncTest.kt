package com.g2ray.client.network

import android.util.Base64
import com.g2ray.client.data.AccountRepository
import com.g2ray.client.data.AccountRepositoryTest.InMemorySecureStore
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.ui.ConfigSyncController
import com.g2ray.client.model.AppConnectionState
import com.g2ray.client.model.RouteState
import com.g2ray.client.model.TunnelState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ConfigSyncTest {
    private val store = InMemorySecureStore()
    private val repo = AccountRepository(store)
    private val space = "demo-space"
    private val host = "$space-443.app.github.dev"
    private val id = repo.addAccount("Demo", "", space).id
    private val token = "a".repeat(64)
    private val pair = SyncPair(space, 8088, token)
    private val etag = "\"" + "b".repeat(64) + "\""
    private fun uri(path: String = "/test", sni: String = host, header: String = host, address: String = host) =
        "vless://11111111-1111-4111-8111-111111111111@$address:443?encryption=none&security=tls" +
            "&sni=$sni&host=$header&type=xhttp&path=$path&mode=packet-up&alpn=h2#test"

    private fun json(link: String = uri(), name: String = space, schema: Int = 2) =
        """{"schema_version":$schema,"codespace_name":"$name","configs":["$link"]}"""

    private fun plan(vararg paths: String): SyncPlan {
        val profiles = paths.map { VlessUriParser.parse(uri(it)).getOrThrow() }
        return SyncPlan.stage(id, repo.pairing(id), pair, repo.profiles.value, SyncResult.Bundle(profiles, etag))
    }

    private fun pairingCode(secret: String) = SyncPair.PREFIX + Base64.encodeToString(
        """{"v":1,"codespace":"demo-space","port":8088,"token":"$secret"}""".toByteArray(),
        Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
    )

    @Test fun pairingNeverUsesAccountKeyAndRejectsOtherCredentialFormats() {
        repo.setGitHubToken(id, "ghp_" + "x".repeat(36))
        assertNull(repo.pairing(id))
        assertTrue(runCatching { SyncPair.parse(pairingCode("ghp_" + "x".repeat(36))) }.isFailure)
        assertTrue(runCatching { SyncPair("../demo-space", 8088, token) }.isFailure)
        assertEquals(token, SyncPair.parse(pairingCode(token)).secret)
        assertFalse(pair.toString().contains(token))
    }

    @Test fun firstPairRequiresPreviewThenImportsIntoEmptyInactiveAccountWithoutChangingSelection() {
        val other = repo.addAccount("Another", "", "other-space")
        repo.selectAccount(other.id)
        val selected = repo.activeSelection.value
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).header("ETag", etag).body(json().toResponseBody()).build()
        }.build()
        try {
            runBlocking {
                val controller = ConfigSyncController(repo, this, ConfigSync(client)) { true }
                controller.fetch(id, pairingCode(token), automatic = true)
                controller.fetch(other.id, pairingCode(token))
            }
            assertEquals(0, requests)
            val preview = runBlocking {
                ConfigSyncController(repo, this, ConfigSync(client)) { true }.also { it.fetch(id, pairingCode(token)) }
            }
            val plan = requireNotNull(preview.results.value[id]?.plan)
            assertTrue(plan.additive && plan.previous == null)
            assertNull(repo.pairing(id))
            assertTrue(repo.profiles.value.isEmpty())
            repo.applySync(plan, true)
            assertEquals(selected, repo.activeSelection.value)
            assertTrue(repo.reloadSavedData())
            assertEquals(listOf(repo.profiles.value.single().id), repo.pairing(id)?.managedIds)
            repo.selectAccount(id)
            assertEquals(repo.profiles.value.single().id, repo.activeSelection.value.profileId)
            runBlocking { ConfigSyncController(repo, this, ConfigSync(client)) { true }.refreshActiveIfDue() }
            assertEquals(2, requests)
            assertEquals(1, repo.profiles.value.size)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun validatesBothAuthoritiesSchemaDestinationAndWholeDocument() {
        val bad = listOf(json(schema = 3), json(name = "other"), json(uri(sni = "wrong.example")),
            json(uri(header = "other-443.app.github.dev")), json(uri(address = "127.0.0.1")),
            json(uri(address = "wrong.example")), json() + "{}", json().replace("configs", "profiles"),
            json().replace("]}", ",\"bogus\"]}"), json().replace("443.app", "8443.app"))
        bad.forEach { assertTrue(runCatching { ConfigSync.parseBundle(it.toByteArray(), space) }.isFailure) }
        assertEquals(1, ConfigSync.parseBundle(json(uri(address = "20.88.1.1")).toByteArray(), space).size)
        val ws = uri().replace("443.app", "8443.app").replace("type=xhttp", "type=ws")
        assertEquals(1, ConfigSync.parseBundle(json(ws).toByteArray(), space).size)
    }

    @Test fun customWsPortsRequireExplicitMatchingMetadataAndCannotTargetSync() {
        val ws = uri().replace("443.app", "9443.app").replace("type=xhttp", "type=ws")
        fun bundle(port: String) = json(ws).replaceFirst("{", "{\"ws_port\":$port,").toByteArray()
        assertTrue(runCatching { ConfigSync.parseBundle(json(ws).toByteArray(), space) }.isFailure)
        assertEquals(1, ConfigSync.parseBundle(bundle("9443"), space).size)
        assertTrue(runCatching { ConfigSync.parseBundle(bundle("9443"), space, 9443) }.isFailure)
        for (port in listOf("8443", "9443.1", "65536", "443", "null", "\"9443\"")) {
            assertTrue(runCatching { ConfigSync.parseBundle(bundle(port), space) }.isFailure)
        }
    }

    @Test fun equivalentWhitespaceDoesNotDuplicateOrRetireManagedRoutes() {
        repo.applySync(plan("/test"), true)
        val current = repo.profiles.value
        val original = VlessUriParser.parse(uri()).getOrThrow()
        val next = SyncPlan.stage(id, repo.pairing(id), pair, current, SyncResult.Bundle(
            listOf(original.copy(rawUri = " " + original.rawUri + " ")), etag))
        assertTrue(next.additive)
        assertTrue(next.added.isEmpty())
        assertEquals(1, next.unchanged)
        assertEquals(current.single().id, next.managed.single())
    }

    @Test fun renumberedEdgesKeepSelectionMeasurementsAndManualOwnership() {
        val manual = repo.importProfiles(id, listOf(VlessUriParser.parse(uri("/manual")).getOrThrow())).single()
        repo.applySync(plan("/one", "/two"), true)
        val before = repo.profiles.value
        val owned = repo.pairing(id)!!.managedIds
        repo.selectProfile(before.last().id)
        val selection = repo.activeSelection.value
        fun edge(path: String, rank: Int) =
            VlessUriParser.parse(uri(path).substringBefore('#') + "#new-ip$rank").getOrThrow()
        val profiles = listOf(edge("/two", 1), edge("/one", 2), edge("/manual", 3), edge("/one", 4))
        val next = SyncPlan.stage(id, repo.pairing(id), pair, before, SyncResult.Bundle(profiles, etag))
        assertTrue(next.additive)
        assertEquals(3, next.unchanged)
        assertTrue(next.added.isEmpty())
        assertFalse(manual.id in next.managed)
        repo.applySync(next, true)
        assertEquals(before, repo.profiles.value)
        assertEquals(selection, repo.activeSelection.value)
        assertEquals(owned, repo.pairing(id)!!.managedIds)
    }

    @Test fun ignoringLabelsNeverHidesChangedCredentialsPathsOrTransportOptions() {
        repo.applySync(plan("/old"), true)
        for (changed in listOf(
            uri("/old").replace("11111111-", "22222222-"),
            uri("/old%23other"),
            uri("/old").replace("mode=packet-up", "mode=auto")
        )) {
            val profile = VlessUriParser.parse(changed).getOrThrow()
            val staged = SyncPlan.stage(id, repo.pairing(id), pair, repo.profiles.value,
                SyncResult.Bundle(listOf(profile), etag))
            assertFalse(staged.additive)
            assertEquals(0, staged.unchanged)
            assertEquals(1, staged.replacements.size)
        }
    }

    @Test fun labelOnlyChangesDoNotBlockFutureForegroundChecksWhileConnected() = runBlocking {
        repo.applySync(plan("/first"), true)
        val binding = repo.pairing(id)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = json(uri("/first").replace("#test", "#new-ip7"))
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
        }.build()
        try {
            val state = MutableStateFlow(AppConnectionState(RouteState.Unknown, TunnelState.Connected, "",
                activeAccountId = id, tunnelVerified = true))
            val controller = ConfigSyncController(repo, this, ConfigSync(client)) { false }
            controller.refreshOnForeground(true, state)
            val result = controller.results.value.getValue(id)
            assertEquals(SyncResult.Status.Current.text, result.message)
            assertNull(result.plan)
            assertSame(binding, repo.pairing(id))
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun verifiedLabelOnlyRefreshPersistsValidatorWithoutRewritingProfiles() = runBlocking {
        repo.applySync(plan("/first"), true)
        val before = repo.transferSnapshot()
        val fresh = "\"" + "c".repeat(64) + "\""
        val sent = mutableListOf<String?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            sent += request.header("If-None-Match")
            val cached = request.header("If-None-Match") == fresh
            val body = if (cached) "" else json(uri("/first").replace("#test", "#new-ip7"))
            Response.Builder().request(request).code(if (cached) 304 else 200).message("OK")
                .header("ETag", fresh).protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
        }.build()
        try {
            val state = MutableStateFlow(AppConnectionState(RouteState.Ready, TunnelState.Connected, "",
                activeAccountId = id, tunnelVerified = true))
            repeat(2) { visit ->
                val current = if (visit == 0) repo else AccountRepository(store)
                val controller = ConfigSyncController(current, this, ConfigSync(client),
                    connectedAppendAllowed = { it == id }) { false }
                controller.refreshOnForeground(true, state)
                assertEquals(SyncResult.Status.Current.text, controller.results.value.getValue(id).message)
                assertEquals(before.profiles, current.transferSnapshot().profiles)
                assertEquals(before.selection, current.activeSelection.value)
                assertEquals(before.bindings.getValue(id).managedIds, current.pairing(id)!!.managedIds)
            }
            assertEquals(listOf(etag, fresh), sent)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun unchangedValidatorNeverHidesAnAdditionOrSurvivesRejectedWriteOrStaleSnapshot() {
        repo.applySync(plan("/first"), true)
        val before = repo.pairing(id)!!
        val selection = repo.activeSelection.value
        val next = "\"" + "c".repeat(64) + "\""
        fun stage(vararg paths: String) = SyncPlan.stage(id, before, pair, repo.profiles.value,
            SyncResult.Bundle(paths.map { VlessUriParser.parse(uri(it)).getOrThrow() }, next))
        val same = stage("/first")
        repo.rememberUnchangedExport(stage("/first", "/added"), selection)
        repo.rememberUnchangedExport(stage("/other"), selection)
        assertSame(before, repo.pairing(id))
        store.shouldFail = true
        assertTrue(runCatching { repo.rememberUnchangedExport(same, selection) }.isFailure)
        store.shouldFail = false
        assertSame(before, repo.pairing(id))
        assertEquals(etag, AccountRepository(store).pairing(id)!!.etag)
        repo.importProfiles(id, listOf(VlessUriParser.parse(uri("/manual")).getOrThrow()))
        repo.rememberUnchangedExport(same, selection)
        assertSame(before, repo.pairing(id))
        val current = stage("/first")
        repo.setAutomaticSync(id, false)
        repo.rememberUnchangedExport(current, selection)
        assertFalse(repo.pairing(id)!!.automatic)
        assertEquals(etag, repo.pairing(id)!!.etag)
    }

    @Test fun tileSyncWaitsForVerifiedPrimaryAndDoesNotOutliveTheVisit() = runBlocking {
        repo.applySync(plan("/old"), true)
        val state = MutableStateFlow(AppConnectionState(RouteState.Unknown, TunnelState.Disabled, ""))
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).code(304).message("Not modified")
                .protocol(Protocol.HTTP_1_1).body("".toResponseBody()).build()
        }.build()
        try {
            val controller = ConfigSyncController(repo, this, ConfigSync(client)) { false }
            fun foreground(tile: Boolean) = launch(start = CoroutineStart.UNDISPATCHED) {
                controller.refreshOnForeground(tile, state)
            }
            val visit = foreground(true)
            assertTrue(visit.isActive)
            state.value = state.value.copy(tunnelState = TunnelState.Starting)
            yield()
            assertTrue(visit.isActive)
            visit.cancelAndJoin()
            val stale = foreground(false)
            val other = repo.addAccount("Other", "", "other-space")
            repo.selectAccount(other.id)
            state.value = state.value.copy(tunnelState = TunnelState.Connected, tunnelVerified = true)
            withTimeout(5_000L) { stale.join() }
            assertTrue(controller.results.value.isEmpty())
            repo.selectAccount(id)
            state.value = state.value.copy(tunnelState = TunnelState.Starting, tunnelVerified = false)
            val resumed = foreground(false)
            state.value = state.value.copy(tunnelState = TunnelState.Connected)
            yield()
            assertTrue(resumed.isActive)
            state.value = state.value.copy(tunnelVerified = true, usingStandby = true)
            yield()
            assertTrue(resumed.isActive)
            assertNull(controller.results.value[id])
            state.value = state.value.copy(usingStandby = false)
            yield()
            assertTrue(resumed.isActive)
            assertEquals(0, calls)
            state.value = state.value.copy(activeAccountId = id)
            withTimeout(5_000L) { resumed.join() }
            coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            assertEquals(1, calls)
            assertEquals(SyncResult.Status.Current.text, controller.results.value.getValue(id).message)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun coldSyncRetriesOnceAfterVerifiedPrimaryWithoutReopeningOrChangingProfiles() = runBlocking {
        repo.applySync(plan("/old"), true)
        val profiles = repo.profiles.value
        val selection = repo.activeSelection.value
        for (firstCode in listOf(404, 302, 503)) {
            val state = MutableStateFlow(AppConnectionState(RouteState.Unknown, TunnelState.Disabled, ""))
            var calls = 0
            val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                val code = if (++calls == 1 || firstCode == 503) firstCode else 304
                Response.Builder().request(chain.request()).code(code).message("fixture")
                    .protocol(Protocol.HTTP_1_1).body("".toResponseBody()).build()
            }.build()
            try {
                var waits = 0
                val controller = ConfigSyncController(repo, this, ConfigSync(client),
                    waitForForwarding = { waits++ }) { false }
                val visit = launch { controller.refreshOnForeground(false, state) }
                withTimeout(5_000L) { controller.results.first { it[id]?.error == true } }
                assertEquals(1, calls)
                assertEquals(0, waits)
                state.value = state.value.copy(tunnelState = TunnelState.Connected, tunnelVerified = true,
                    activeAccountId = id, usingStandby = true)
                yield()
                assertEquals(0, waits)
                state.value = state.value.copy(usingStandby = false)
                withTimeout(5_000L) {
                    visit.join()
                    controller.results.first { it[id]?.busy == false }
                    controller.refreshOnForeground(false, state)
                }
                assertEquals(1, waits)
                assertEquals(2, calls)
                assertEquals(firstCode == 503, controller.results.value.getValue(id).error)
                assertEquals(profiles, repo.profiles.value)
                assertEquals(selection, repo.activeSelection.value)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun delayedSyncDoesNotCrossCancellationStandbyOrPairingChanges() = runBlocking {
        repo.applySync(plan("/old"), true)
        val state = MutableStateFlow(AppConnectionState(RouteState.Unknown, TunnelState.Connected, "",
            activeAccountId = id, tunnelVerified = true))
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).code(404).message("fixture")
                .protocol(Protocol.HTTP_1_1).body("".toResponseBody()).build()
        }.build()
        try {
            for (event in listOf("cancel", "other", "standby", "unpair")) {
                val waiting = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val controller = ConfigSyncController(repo, this, ConfigSync(client),
                    waitForForwarding = { waiting.complete(Unit); resume.await() }) { false }
                val before = calls
                val visit = launch { controller.refreshOnForeground(true, state) }
                withTimeout(5_000L) { waiting.await() }
                when (event) {
                    "cancel" -> visit.cancelAndJoin()
                    "other" -> state.value = state.value.copy(activeAccountId = "other")
                    "standby" -> state.value = state.value.copy(usingStandby = true)
                    "unpair" -> repo.unpair(id)
                }
                resume.complete(Unit)
                withTimeout(5_000L) { visit.join() }
                state.value = state.value.copy(activeAccountId = id, usingStandby = false)
                assertEquals(before + 1, calls)
                assertFalse(controller.results.value.getValue(id).busy)
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun coldSyncDoesNotRetryRejectedLimitedOrInvalidResponses() = runBlocking {
        repo.applySync(plan("/old"), true)
        val state = MutableStateFlow(AppConnectionState(RouteState.Unknown, TunnelState.Connected, "",
            activeAccountId = id, tunnelVerified = true))
        for (code in listOf(401, 403, 429, 503, 200)) {
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls++
                Response.Builder().request(chain.request()).code(code).message("fixture")
                    .apply { if (code == 503) header("Retry-After", "120") }
                    .protocol(Protocol.HTTP_1_1).body("invalid".toResponseBody()).build()
            }.build()
            try {
                val controller = ConfigSyncController(repo, this, ConfigSync(client),
                    waitForForwarding = { fail("Unexpected retry for $code") }) { false }
                controller.refreshOnForeground(true, state)
                // A rejected pairing key is followed by the key of the links, and nothing else.
                assertEquals(if (code == 401 || code == 403) 2 else 1, calls)
                assertTrue(controller.results.value.getValue(id).error)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun syncHonorsShortAndLongServerRetryHintsWithoutPolling() = runBlocking {
        repo.applySync(plan("/old"), true)
        for ((code, seconds) in listOf(429 to 60, 503 to 120, 429 to 1800, 502 to 90, 504 to 1800)) {
            var now = 10L
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).code(if (++calls == 1) code else 304)
                    .message("fixture").header("Retry-After", seconds.toString())
                    .protocol(Protocol.HTTP_1_1).body("".toResponseBody()).build()
            }.build()
            try {
                val controller = ConfigSyncController(repo, this, ConfigSync(client), { now },
                    waitForForwarding = { fail("No automatic retry during Retry-After") }) { false }
                val state = MutableStateFlow(AppConnectionState(RouteState.Ready, TunnelState.Connected, "",
                    activeAccountId = id, tunnelVerified = true))
                controller.refreshOnForeground(true, state)
                now += seconds * 1000L - 1
                controller.refreshOnForeground(true, state)
                assertEquals(1, calls)
                now++
                controller.refreshOnForeground(true, state)
                assertEquals(2, calls)
                assertFalse(controller.results.value.getValue(id).error)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun deferredAutomaticAdditionIsRevalidatedOnNextEligibleVisit() = runBlocking {
        repo.applySync(plan("/old"), true)
        var now = 0L
        var ready = false
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = if (++calls == 1) "/stale" else "/fresh"
            val body = json(uri("/old")).replace("]}", ",\"${uri(path)}\"]}")
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
        }.build()
        try {
            val controller = ConfigSyncController(repo, this, ConfigSync(client), { now },
                connectedAppendAllowed = { ready }) { false }
            val state = MutableStateFlow(AppConnectionState(RouteState.Ready, TunnelState.Connected, "",
                activeAccountId = id, tunnelVerified = true))
            controller.refreshOnForeground(true, state)
            assertNotNull(controller.results.value.getValue(id).plan)
            ready = true
            now += 60_000L
            controller.refreshOnForeground(true, state)
            assertEquals(2, calls)
            assertEquals(listOf("/old", "/fresh"), repo.profiles.value.map { it.path })
            assertNull(controller.results.value.getValue(id).plan)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun transientFailureRetriesSoonerAndPendingPreviewSurvivesManualChecks() = runBlocking {
        repo.applySync(plan("/old"), true)
        var now = 100L
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).code(if (calls == 1) 503 else 200)
                .message("fixture").protocol(Protocol.HTTP_1_1).body(json(uri("/new")).toResponseBody()).build()
        }.build()
        try {
            val controller = ConfigSyncController(repo, this, ConfigSync(client), { now }) { false }
            suspend fun refresh() {
                controller.refreshActiveIfDue()
                coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            }
            refresh()
            assertEquals(1, calls)
            now += 59_999
            refresh()
            assertEquals(1, calls)
            now++
            refresh()
            val pending = controller.results.value.getValue(id).plan!!
            controller.fetch(id)
            assertSame(pending, controller.results.value.getValue(id).plan)
            assertTrue(controller.results.value.getValue(id).message.contains("Apply sync or Cancel"))
            controller.clear(id)
            now += 59_999
            refresh()
            assertEquals(2, calls)
            now++
            refresh()
            assertEquals(3, calls)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun preservesManualProfilesOnRotationAndAfterUnpair() {
        val manual = repo.importProfiles(id, listOf(VlessUriParser.parse(uri("/manual")).getOrThrow())).single()
        val before = repo.activeSelection.value
        repo.applySync(plan("/manual", "/old"), true)
        val owned = repo.profiles.value.last().id
        assertEquals(listOf(owned), repo.pairing(id)!!.managedIds)
        val change = plan("/new")
        assertEquals(1, change.replacements.size)
        assertFalse(change.additive)
        repo.applySync(change, true)
        assertEquals(manual, repo.profiles.value.first())
        assertEquals(before, repo.activeSelection.value)
        assertEquals(owned, repo.profiles.value.last().id)
        val reloaded = AccountRepository(store)
        assertEquals(owned, reloaded.pairing(id)!!.managedIds.single())
        reloaded.unpair(id)
        assertNull(reloaded.pairing(id))
        assertEquals(2, reloaded.profiles.value.size)
        assertNull(store.getString("config_sync_json"))
    }

    @Test fun keepingRetiredConfigsPreservesSelectionAndDoesNotRestageRetirements() {
        repo.applySync(plan("/a", "/b"), true)
        val before = repo.profiles.value
        repo.selectProfile(before.first().id)
        val selection = repo.activeSelection.value
        val pending = plan("/b")
        val keep = pending.keepingRetiredAsManual()
        assertEquals(setOf(before.first().id), pending.retire)
        assertTrue(keep.retire.isEmpty())
        repo.applySync(keep, true)

        val reloaded = AccountRepository(store)
        assertEquals(before, reloaded.profiles.value)
        assertEquals(selection, reloaded.activeSelection.value)
        val pairing = reloaded.pairing(id)!!
        assertTrue(pairing.automatic)
        assertEquals(etag, pairing.etag)
        assertEquals(listOf(before.last().id), pairing.managedIds)
        assertTrue(plan("/b").additive)
        repo.applySync(plan("/b", "/a"), true)
        assertEquals(listOf(before.last().id), repo.pairing(id)!!.managedIds)
        assertEquals(before, repo.profiles.value)
    }

    @Test fun keepingRetiredDoesNotSuppressUpdatesOrBypassStalePreviewGuard() {
        repo.applySync(plan("/a", "/b"), false)
        val before = repo.profiles.value
        val keep = plan("/new").keepingRetiredAsManual()
        assertEquals(1, keep.replacements.size)
        assertFalse(keep.additive)
        repo.applySync(keep, false)
        assertEquals("/new", repo.profiles.value.first().path)
        assertEquals(before.last(), repo.profiles.value.last())
        assertEquals(listOf(before.first().id), repo.pairing(id)!!.managedIds)
        assertTrue(runCatching { repo.applySync(keep, true) }.isFailure)
        assertFalse(repo.pairing(id)!!.automatic)
    }

    @Test fun retiringSelectedManagedProfileOnlyChoosesAnExistingReplacement() {
        repo.applySync(plan("/a", "/b"), false)
        val first = repo.profiles.value.first()
        repo.selectProfile(first.id)
        val next = plan("/b")
        assertEquals(setOf(first.id), next.retire)
        repo.applySync(next, false)
        assertEquals(repo.profiles.value.single().id, repo.activeSelection.value.profileId)
        assertEquals(repo.profiles.value.single().id, repo.accounts.value.single().lastSelectedProfileId)
    }

    @Test fun accountChangeRevokesPairingAndDeletionClearsValidator() {
        repo.applySync(plan("/a"), true)
        val old = plan("/b")
        repo.deleteProfile(repo.profiles.value.single().id)
        assertNull(repo.pairing(id)?.etag)
        assertTrue(runCatching { repo.applySync(old, true) }.isFailure)
        repo.updateAccount(id, "Changed", "", "other-space")
        assertNull(repo.pairing(id))
        assertNull(AccountRepository(store).pairing(id))
        assertTrue(runCatching { repo.applySync(plan("/b"), true) }.isFailure)
    }

    @Test fun stalePreviewCannotOverwriteConcurrentManualImport() {
        val pending = plan("/a")
        repo.importProfiles(id, listOf(VlessUriParser.parse(uri("/local")).getOrThrow()))
        assertTrue(runCatching { repo.applySync(pending, false) }.isFailure)
        assertNull(repo.pairing(id))
        assertEquals("/local", repo.profiles.value.single().path)
    }

    @Test fun verifiedConnectedRefreshOnlyAppendsToSamePairingAndDoesNotTouchManualRows() = runBlocking {
        val manual = repo.importProfiles(id, listOf(VlessUriParser.parse(uri("/local")).getOrThrow())).single()
        repo.applySync(plan("/first"), true)
        val before = repo.profiles.value
        val selection = repo.activeSelection.value
        val paired = repo.pairing(id)!!
        val state = MutableStateFlow(AppConnectionState(RouteState.Ready, TunnelState.Connected, "",
            activeAccountId = id, tunnelVerified = true))
        var body = json(uri("/first")).replace("]}", ",\"${uri("/next")}\"]}")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
        }.build()
        try {
            suspend fun refresh(allowed: Boolean) = ConfigSyncController(repo, this, ConfigSync(client),
                connectedAppendAllowed = { allowed && it == id }) { false }.also {
                it.refreshOnForeground(false, state)
            }.results.value.getValue(id)
            assertNotNull(refresh(false).plan)
            assertEquals(before, repo.profiles.value)
            assertNull(refresh(true).plan)
            val after = repo.profiles.value
            assertEquals(before, after.dropLast(1))
            assertEquals("/next", after.last().path)
            assertFalse(after.last().isDefault)
            assertEquals(paired.managedIds + after.last().id, repo.pairing(id)!!.managedIds)
            assertFalse(manual.id in repo.pairing(id)!!.managedIds)
            assertEquals(selection, repo.activeSelection.value)
            body = json(uri("/replacement"))
            assertNotNull(refresh(true).plan)
            assertEquals(after, repo.profiles.value)
            assertEquals(selection, repo.activeSelection.value)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun connectedRefreshRejectsChangedSelectionPairingAndStaleRows() {
        repo.applySync(plan("/a", "/b"), true)
        val selection = repo.activeSelection.value
        val pending = plan("/a", "/b", "/c")
        val before = repo.profiles.value
        repo.selectProfile(before.last().id)
        assertFalse(repo.appendConnectedRoutes(pending, selection))
        val selected = repo.activeSelection.value
        assertFalse(repo.appendConnectedRoutes(plan("/c"), selected))
        repo.importProfiles(id, listOf(VlessUriParser.parse(uri("/manual")).getOrThrow()))
        assertFalse(repo.appendConnectedRoutes(pending, selected))
        val newer = plan("/a", "/b", "/c")
        repo.setAutomaticSync(id, false)
        assertFalse(repo.appendConnectedRoutes(newer, selected))
        assertFalse(repo.appendConnectedRoutes(plan("/a", "/b", "/c"), selected))
        assertEquals(3, repo.profiles.value.size)
        assertEquals(selected, repo.activeSelection.value)
    }

    @Test fun connectedRefreshNeverAddsDifferentCredentialOrPublishesPartialWrite() {
        repo.applySync(plan("/a"), true)
        val before = repo.profiles.value
        val selection = repo.activeSelection.value
        val pairing = repo.pairing(id)
        val changed = VlessUriParser.parse(uri("/b").replace("11111111-", "22222222-")).getOrThrow()
        val bundle = SyncResult.Bundle(listOf(VlessUriParser.parse(uri("/a")).getOrThrow(), changed), etag)
        val staged = SyncPlan.stage(id, pairing, pair, before, bundle)
        assertTrue(staged.additive)
        assertFalse(repo.appendConnectedRoutes(staged, selection))
        val valid = plan("/a", "/b")
        store.shouldFail = true
        assertTrue(runCatching { repo.appendConnectedRoutes(valid, selection) }.isFailure)
        store.shouldFail = false
        assertEquals(before, repo.profiles.value)
        assertSame(pairing, repo.pairing(id))
        assertEquals(before, AccountRepository(store).profiles.value)
        assertEquals(selection, repo.activeSelection.value)
    }

    @Test fun atomicWriteFailureLeavesNoPartialPairOrOrphanedKey() {
        store.shouldFail = true
        assertTrue(runCatching { repo.applySync(plan("/a"), true) }.isFailure)
        assertNull(repo.pairing(id))
        assertTrue(repo.profiles.value.isEmpty())
        store.shouldFail = false
        repo.applySync(plan("/a"), false)
        store.shouldFail = true
        assertTrue(runCatching { repo.deleteAccount(id) }.isFailure)
        assertTrue(runCatching { repo.unpair(id) }.isFailure)
        assertEquals(token, repo.pairing(id)?.secret)
        assertEquals(1, repo.accounts.value.size)
        store.shouldFail = false
        repo.deleteAccount(id)
        assertNull(store.getString("config_sync_json"))
        assertNull(repo.pairing(id))
    }

    @Test fun httpAndValidationOutcomesAreDistinct() = runBlocking {
        var code = 200
        var body = json()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://demo-space-8088.app.github.dev/v1/sync", request.url.toString())
            assertEquals("Bearer $token", request.header("Authorization"))
            Response.Builder().request(request).code(code).message("fixture").protocol(Protocol.HTTP_1_1)
                .header("ETag", etag).body(body.toResponseBody()).build()
        }.build()
        val sync = ConfigSync(client)
        try {
            val updated = sync.fetch(pair, null) as SyncResult.Bundle
            assertEquals(etag, updated.etag)
            code = 304
            assertEquals(SyncResult.Status.Current, sync.fetch(pair, updated.etag))
            assertEquals(SyncResult.Status.Invalid, sync.fetch(pair, null))
            code = 200
            for (invalid in listOf("not-json", "a".repeat(262145), json(name = "other"))) {
                body = invalid
                assertEquals(SyncResult.Status.Invalid, sync.fetch(pair, null))
            }
            for ((status, expected) in listOf(401 to SyncResult.Status.Unauthorized,
                403 to SyncResult.Status.Unauthorized, 429 to SyncResult.Status.Limited,
                503 to SyncResult.Status.Unavailable)) {
                code = status
                assertEquals(expected, sync.fetch(pair, null))
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun automaticRefreshAddsRoutesAndFollowsARotation() {
        var requests = 0
        var body = json(uri("/first"))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
        }.build()
        fun refresh() = runBlocking {
            ConfigSyncController(repo, this, ConfigSync(client)) { true }.refreshActiveIfDue()
        }
        refresh()
        assertEquals(0, requests)
        val ui = runBlocking {
            ConfigSyncController(repo, this, ConfigSync(client)) { true }.also { it.fetch(id, pairingCode(token)) }
        }
        assertNull(repo.pairing(id))
        repo.applySync(ui.results.value.getValue(id).plan!!, true)
        body = json(uri("/first")).replace("]}", ",\"${uri("/second")}\"]}")
        refresh()
        assertEquals(2, repo.profiles.value.size)
        body = json(uri("/third"))
        refresh()
        // The Codespace accepts only its current path, so both older links are dead.
        assertEquals(listOf("/third"), repo.profiles.value.map { it.path })
        assertEquals(repo.profiles.value.single().id, repo.activeSelection.value.profileId)
        repo.setAutomaticSync(id, false)
        refresh()
        assertEquals(3, requests)
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
