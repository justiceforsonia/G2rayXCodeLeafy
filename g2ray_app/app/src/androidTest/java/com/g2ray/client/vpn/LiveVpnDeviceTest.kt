package com.g2ray.client.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.net.VpnService
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.ui.G2RayViewModel
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.CodespaceWakeMode
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.TunnelTrafficSource
import com.g2ray.client.model.Transport
import com.g2ray.client.model.VpnEngineMode
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.network.CodespaceWakeCoordinator
import com.g2ray.client.network.CodespaceWakeOutcome
import com.g2ray.client.network.CodespaceWakeRequest
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceOutcome
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.GitHubCodespacesApiService
import com.g2ray.client.network.RouteCandidateDiscovery
import com.g2ray.client.network.GitHubNetwork
import com.g2ray.client.network.WakeBackendSelector
import com.g2ray.client.network.WakeControlBackend
import com.g2ray.client.network.WorkerNetwork
import com.g2ray.client.network.WorkerRouteCoordinator
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.parser.VlessUriParser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Proxy
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.Socket
import java.net.SocketTimeoutException
import org.minidns.dnsmessage.DnsMessage
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Response

@RunWith(AndroidJUnit4::class)
class LiveVpnDeviceTest {
    private val traceIdentity = VpnProbeTraceIdentity()

    @Test
    fun savedWebSocketEarlyDataUsageIsReportedWithoutSecrets() {
        assumeTrue("Saved-profile inspection requires liveVpn=true",
            InstrumentationRegistry.getArguments().getString("liveVpn") == "true")
        val repository = ApplicationProvider.getApplicationContext<G2RayApplication>().accountRepository
        assertTrue("Saved data failed to load", repository.loadError.value == null)
        val selection = repository.activeSelection.value
        val profiles = repository.profiles.value.mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
        val ws = profiles.filter { it.transport == Transport.WS }
        val earlyDataCount = ws.count {
            (Uri.parse("https://config.invalid${it.path}").getQueryParameter("ed")?.toIntOrNull() ?: 0) > 0
        }
        report("event=saved_transport_summary ws_profiles=${ws.size} ws_early_data_profiles=$earlyDataCount " +
            "configuration_unchanged=true")
        assertEquals(selection, repository.activeSelection.value)
    }

    @Test
    fun debugDataPathClientAttachesPerRequestTimingWithoutNetworkAccess() = runBlocking {
        assertTrue("This regression requires the actual debug client", com.g2ray.client.BuildConfig.DEBUG)
        val probe = OkHttpVpnDataPathProbe()
        try {
            val method = OkHttpVpnDataPathProbe::class.java.getDeclaredMethod("client").apply { isAccessible = true }
            val client = method.invoke(probe) as OkHttpClient
            val trace = VpnProbeTimingTrace(SystemClock::elapsedRealtime)
            client.newCall(Request.Builder().url("https://www.gstatic.com/generate_204")
                .tag(VpnProbeTimingTrace::class.java, trace).build())
            val records = trace.summaries()
            assertEquals("Actual packaged client did not attach the timing listener", 1, records.size)
            assertTrue(records.single().contains("endpoint=www.gstatic.com outcome=pending"))
            report("event=probe_timing_factory attached=true network_access=false")
        } finally {
            probe.reset()
        }
    }

    @Test
    fun explicitEngineArgumentsCannotSilentlyExerciseAnotherEngine() {
        assertEquals(VpnEngineMode.Hev, engineFromTestArgument(null))
        VpnEngineMode.entries.forEach { mode ->
            assertEquals(mode, engineFromTestArgument(mode.storageValue))
        }
        listOf("native", "", "unknown", "HEV").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { engineFromTestArgument(value) }
        }
    }

    @Test
    fun selectedCodespacePingAllCompletesWithVisibleResults() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Real delay scans require -e livePing true", args.getString("livePing") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        assertTrue("Stop VPN before refreshing real delays",
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
        assertTrue("Saved data failed to load", context.accountRepository.loadError.value == null)
        val selection = context.accountRepository.activeSelection.value
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var viewModel: G2RayViewModel
        instrumentation.runOnMainSync {
            viewModel = ViewModelProvider(
                owner, ViewModelProvider.AndroidViewModelFactory(context)
            )[G2RayViewModel::class.java]
        }
        try {
            val candidates = withTimeout(15_000L) {
                viewModel.activeCodespaceProfiles.first { it.isNotEmpty() }
            }
            val ids = candidates.map { it.id }
            val startedAt = SystemClock.elapsedRealtime()
            // Exercise the Home action without an activity's automatic optimizer
            // starting a second scan and changing selection during this check.
            instrumentation.runOnMainSync {
                viewModel.refreshActiveCodespaceDelays()
                assertTrue("Ping all did not enter testing state for every config",
                    ids.all { viewModel.profileDelayStates.value[it]?.testing == true })
            }
            val budgetMs = (ids.size * 12_000L + 15_000L).coerceIn(60_000L, 300_000L)
            val results = withTimeout(budgetMs) {
                viewModel.profileDelayStates.first { states ->
                    ids.all { id ->
                        val state = states[id]
                        state != null && !state.testing && state.testedAt != null &&
                            (state.delayMs != null || !state.error.isNullOrBlank())
                    }
                }
            }
            val storedById = context.accountRepository.profiles.value.associateBy { it.id }
            ids.forEach { id ->
                val state = results.getValue(id)
                if (state.delayMs != null) {
                    assertTrue("A successful ping has no real sample",
                        state.delayMs in 1L..9_999L && state.successfulSamples > 0 && state.sampleCount > 0)
                }
                assertEquals("Visible ping result was not persisted", state.delayMs, storedById[id]?.lastDelayMs)
            }
            val successful = ids.count { results.getValue(it).delayMs != null }
            assertTrue("No saved config passed a real delay check", successful > 0)
            assertEquals("Ping all changed the selected account/profile/key", selection,
                context.accountRepository.activeSelection.value)
            assertTrue("The delay scan left the native core running", !ReflectionXrayBridge().getState())
            report("event=ping_all_finished total=${ids.size} successful=$successful " +
                "failed=${ids.size - successful} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        } finally {
            instrumentation.runOnMainSync { owner.viewModelStore.clear() }
        }
    }

    @Test
    fun experimentalRouteComparedWithoutChangingSavedConfiguration() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Experimental routes require -e liveExperimentalRoute true",
            args.getString("liveExperimentalRoute") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repository = context.accountRepository
        assertTrue("Saved data failed to load", repository.loadError.value == null)
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun requirePhysicalNetwork() {
            val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            assertTrue("A working physical network is required",
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            assertFalse("Stop VPN before comparing physical routes",
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
        }
        requirePhysicalNetwork()
        val selection = repository.activeSelection.value
        val settings = VpnEnginePreferences(context.secureStore).readSettings()
        // A shell-readable test file avoids placing the VLESS credential in
        // instrumentation arguments, logcat, or the saved profile repository.
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "cat /data/local/tmp/g2ray-experimental-route.vless"
            )
        ).use { input ->
            val buffer = ByteArray(16_385)
            var length = 0
            while (length < buffer.size) {
                val count = input.read(buffer, length, buffer.size - length)
                if (count < 0) break
                length += count
            }
            buffer.copyOf(length)
        }
        require(bytes.size <= 16_384) { "Experimental route file is too large" }
        val experimentalText = bytes.toString(Charsets.UTF_8).trim()
        require(experimentalText.isNotEmpty()) {
            "Push an owned VLESS link to /data/local/tmp/g2ray-experimental-route.vless before running"
        }
        val experimental = VlessUriParser.parse(experimentalText).getOrThrow()
        val candidates = repository.profiles.value.mapNotNull { stored ->
            VlessUriParser.parse(stored.rawUri).getOrNull()?.takeIf { it.uuid == experimental.uuid }
        }
        val direct = candidates.firstOrNull {
            it.transport == experimental.transport && it.alpn == experimental.alpn &&
                it.address != experimental.address
        } ?: error("Import a matching direct profile before comparing an experimental route")
        val manager = XrayCoreManager()
        val results = mutableListOf<Pair<String, XrayDelaySummary>>()
        withTimeout(180_000L) {
            withContext(Dispatchers.IO) {
                listOf("direct" to direct, "experimental" to experimental,
                    "experimental" to experimental, "direct" to direct).forEach { (label, profile) ->
                    requirePhysicalNetwork()
                    val result = manager.measureDelaySummary(
                        profile, context.filesDir.absolutePath, timeoutSeconds = 4,
                        testUrls = SocksRunningRouteProbe.HEALTH_URLS, sampleCount = 3,
                        dpiCompatibilityEnabled = settings.dpiCompatibilityEnabled,
                        checkActive = { coroutineContext.ensureActive() }
                    )
                    results += label to result
                    report("event=experimental_route_comparison route=$label " +
                        "successful=${result.successfulSamples} total=${result.totalSamples} " +
                        "median_ms=${result.medianMs} p95_ms=${result.p95Ms}")
                }
            }
        }
        assertEquals("Route comparison changed the active selection", selection,
            repository.activeSelection.value)
        assertEquals("Route comparison changed settings", settings,
            VpnEnginePreferences(context.secureStore).readSettings())
        assertFalse("Route comparison left a core running", ReflectionXrayBridge().getState())
        assertTrue("A direct comparison round failed its health quorum",
            results.filter { it.first == "direct" }.all { it.second.successfulSamples >= 2 })
        assertTrue("The experimental route failed its health quorum on the phone",
            results.filter { it.first == "experimental" }.all { it.second.successfulSamples >= 2 })
    }

    @Test
    fun selectedProfileMatchesExpectedWakeOrigin() {
        val args = InstrumentationRegistry.getArguments()
        val expectedCodespace = args.getString("expectedCodespace")
        assumeTrue("Supply an expectedCodespace for read-only profile inspection", !expectedCodespace.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repository = context.accountRepository
        assertTrue("Saved data failed to load", repository.loadError.value == null)
        val selection = repository.activeSelection.value
        val selected = repository.profiles.value.firstOrNull { it.id == selection.profileId }
            ?: error("Select a profile for the expected Codespace before this test")
        assertExpectedDirectWake(
            context, requireNotNull(expectedCodespace), selected.accountId,
            VlessUriParser.parse(selected.rawUri).getOrThrow()
        )
    }

    @Test
    fun selectedProfileResolvesIpv4ForSameEdgeComparison() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Same-edge comparison requires explicit consent", args.getString("sameEdgeComparison") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repository = context.accountRepository
        val selection = repository.activeSelection.value
        val saved = repository.profiles.value.first { it.id == selection.profileId }
        val source = VlessUriParser.parse(saved.rawUri).getOrThrow()
        val expected = requireNotNull(args.getString("expectedCodespace"))
        assertExpectedDirectWake(context, expected, saved.accountId, source)
        require(source.transport == Transport.XHTTP && source.security == "tls" && !source.allowInsecure)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = requireNotNull(connectivity.activeNetwork)
        check(connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false) {
            "Stop the current VPN before resolving the comparison edge"
        }
        val edge = withContext(Dispatchers.IO) {
            network.getAllByName(source.address).filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
        } ?: error("The selected endpoint has no IPv4 address to compare")
        report("event=same_edge_resolved address=$edge port=${source.port}")
    }

    @Test
    fun selectedXhttpProfileRetainsSavedSameEdgeWebSocket() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use an explicitly selected same-edge comparison", args.getString("sameEdgeComparison") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repository = context.accountRepository
        assertNull("Saved data failed to load", repository.loadError.value)
        val selection = repository.activeSelection.value
        val source = repository.profiles.value.first { it.id == selection.profileId && it.accountId == selection.accountId }
        savedSameEdgeProfileUris(context, source, args)
        assertEquals(selection, repository.activeSelection.value)
        report("event=same_edge_backup_preserved selected_transport=XHTTP saved_backup=WS")
    }

    internal fun savedSameEdgeProfileUris(
        context: G2RayApplication, source: StoredG2RayProfile, args: Bundle
    ): Map<Transport, String> {
        val repository = context.accountRepository
        assertNull("Saved data failed to load", repository.loadError.value)
        val parsed = VlessUriParser.parse(source.rawUri).getOrThrow()
        assertExpectedDirectWake(context, requireNotNull(args.getString("expectedCodespace")), source.accountId, parsed)
        val expected = sameEdgeProfile(parsed, args, Transport.WS)
        val savedWs = repository.profiles.value.firstOrNull { stored ->
            if (stored.accountId != source.accountId || stored.transport != Transport.WS) return@firstOrNull false
            val saved = VlessUriParser.parse(stored.rawUri).getOrNull()
            saved?.copy(name = expected.name, rawUri = expected.rawUri) == expected
        } ?: error("The separate WebSocket profile is missing or changed")
        return mapOf(
            Transport.XHTTP to sameEdgeProfile(parsed, args, Transport.XHTTP).rawUri,
            Transport.WS to savedWs.rawUri
        )
    }

    @Test
    fun selectedProfileMeasuresSameEdgeBrowsingAndTransfers() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Same-edge comparison requires explicit consent", args.getString("sameEdgeComparison") == "true")
        requireNotNull(args.getString("comparisonEdge"))
        runLiveTest(acceptanceCheck = { _, client ->
            withContext(Dispatchers.IO) {
                repeat(4) { sample ->
                    val phase = "comparison_reused_${sample + 1}"
                    assertResponsiveQuorum(probeHttpsQuorum(client, phase), phase)
                }
                repeat(4) { sample ->
                    client.connectionPool.evictAll()
                    val phase = "comparison_fresh_${sample + 1}"
                    assertResponsiveQuorum(probeHttpsQuorum(client, phase), phase)
                }
            }
            verifyLoadedTransfers(client, chunks = 3)
        })
    }

    fun selectedProfileMeasuresInstagramOnSameEdge() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("sameEdgeComparison") == "true" && args.getString("smallProbesOnly") == "true")
        runLiveTest(acceptanceCheck = { context, client ->
            InstagramDeviceAcceptance().measure(context, ::report)
            assertResponsiveQuorum(probeHttpsQuorum(client, "after_instagram"), "after_instagram")
        })
    }

    @Test
    fun selectedProfileSavesVerifiedSameEdgeWebSocket() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Saving a separate profile requires owner approval",
            args.getString("sameEdgeComparison") == "true" && args.getString("saveSameEdgeWebSocket") == "true")
        require(args.getString("transport").equals("ws", ignoreCase = true))
        runLiveTest(acceptanceCheck = { context, _ ->
            val app = context.applicationContext as G2RayApplication
            val repository = app.accountRepository
            val selection = repository.activeSelection.value
            val originals = repository.profiles.value.toList()
            val keys = repository.apiKeys.value.toList()
            val settings = VpnEnginePreferences(app.secureStore).readSettings()
            val source = originals.first { it.id == selection.profileId && it.accountId == selection.accountId }
            val profile = sameEdgeProfile(VlessUriParser.parse(source.rawUri).getOrThrow(), args, Transport.WS)
            val added = repository.importProfile(source.accountId, profile.name, profile.rawUri, profile)
            assertTrue("An existing config was changed", originals.all { it in repository.profiles.value })
            assertTrue("Account or profile selection changed", repository.activeSelection.value == selection)
            assertTrue("Credentials changed", repository.apiKeys.value == keys)
            assertTrue("VPN or routing settings changed", VpnEnginePreferences(app.secureStore).readSettings() == settings)
            assertTrue("The WebSocket profile was not persisted", added in repository.profiles.value && added.transport == Transport.WS)
            report("event=same_edge_ws_saved originals_unchanged=true selection_unchanged=true routing_unchanged=true")
        })
    }

    private fun sameEdgeProfile(source: G2RayProfile, args: Bundle, transport: Transport): G2RayProfile {
        val edge = requireNotNull(args.getString("comparisonEdge")).let { if (it == "saved") source.address else it }
        require(':' !in edge && SocketProtector.isNumericAddress(edge)) { "The comparison edge must be a literal IPv4 address" }
        require(!SocketProtector.isNumericAddress(source.address) || source.address == edge) {
            "The comparison must use the saved profile's edge"
        }
        require(source.transport == Transport.XHTTP && source.security == "tls" && !source.allowInsecure)
        val sourceUri = Uri.parse(source.rawUri)
        val authority = "${source.uuid}@$edge:${source.port}"
        if (transport == Transport.XHTTP) {
            require(!source.sni.isNullOrBlank() && !source.hostHeader.isNullOrBlank()) {
                "Refuse to change the saved XHTTP TLS or HTTP host during address pinning"
            }
            return VlessUriParser.parse(sourceUri.buildUpon().encodedAuthority(authority).build().toString()).getOrThrow()
        }
        val owner = requireNotNull(args.getString("expectedCodespace"))
        val host = requireNotNull(args.getString("comparisonWsHost"))
        require(host.matches(Regex("[a-z0-9.-]+")) && host.startsWith("$owner-8443.")) {
            "The WebSocket host must be the expected Codespace's dedicated port"
        }
        val path = requireNotNull(args.getString("comparisonWsPath"))
        require(path.startsWith("/") && path.none(Char::isWhitespace))
        val uri = Uri.Builder().scheme("vless").encodedAuthority(authority)
            .appendQueryParameter("encryption", "none")
            .appendQueryParameter("type", "ws")
            .appendQueryParameter("security", "tls")
            .appendQueryParameter("host", host)
            .appendQueryParameter("sni", host)
            .appendQueryParameter("alpn", "http/1.1")
            .appendQueryParameter("path", path)
            .apply {
                source.fingerprint?.let { appendQueryParameter("fp", it) }
                source.cipherSuites?.let { appendQueryParameter("cs", it) }
                source.finalMaskJson?.let { appendQueryParameter("fm", it) }
            }
            .fragment("Same-edge WebSocket (comparison)")
            .build()
        return VlessUriParser.parse(uri.toString()).getOrThrow()
    }

    private fun assertExpectedDirectWake(
        context: G2RayApplication,
        expectedCodespace: String,
        profileAccountId: String,
        profile: G2RayProfile
    ) {
        require(InstrumentationRegistry.getArguments().getString("wakeBackend") == null) {
            "Expected-origin checks must use the saved wake mode"
        }
        val repository = context.accountRepository
        val selectedAccountId = repository.activeSelection.value.accountId
        val request = selectedWakeRequest(context)
        val profileMatches = CodespaceProfileIdentity.matches(profile, expectedCodespace)
        val accountMatches = request.githubCodespaceName.equals(expectedCodespace, ignoreCase = true) &&
            repository.accounts.value.any { it.id == selectedAccountId && it.enabled }
        val bindingMatches = profileAccountId == selectedAccountId
        val directFirst = WakeBackendSelector.order(request.mode, request.workerConfigured, request.githubDirectConfigured)
            .firstOrNull() == WakeControlBackend.GITHUB_DIRECT
        report("event=expected_origin_setup account_matches=$accountMatches profile_matches=$profileMatches " +
            "account_binding_matches=$bindingMatches direct_configured=${request.githubDirectConfigured} " +
            "direct_first=$directFirst transport=${profile.transport} " +
            "vpn_permission_granted=${VpnService.prepare(context) == null}")
        assertTrue("Select the enabled account and profile belonging to the expected Codespace",
            accountMatches && profileMatches && bindingMatches)
        assertTrue("Configure direct GitHub wake for the expected Codespace", directFirst)
    }

    @Test
    fun selectedAccountWakesOnPhysicalNetwork() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Wake tests require -e liveWake true", args.getString("liveWake") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        assertTrue("Stop the VPN before the standalone wake test",
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
        val request = selectedWakeRequest(context)
        report("event=wake_configuration mode=${request.mode} " +
            "worker_configured=${request.workerConfigured} direct_configured=${request.githubDirectConfigured} " +
            "worker_aliases=${request.workerBaseUrls.size}")
        val coordinator = CodespaceWakeCoordinator(
            WorkerRouteCoordinator(WorkerNetwork.createApiService(loggingEnabled = false)),
            GitHubCodespaceCoordinator(GitHubNetwork.createApiService(loggingEnabled = false))
        )
        val startedAt = SystemClock.elapsedRealtime()
        val outcome = coordinator.ensureReady(request, maxWaitMs = 90_000L) {
            report("event=wake_progress backend=${it.backend} phase=${it.phase} attempt=${it.attempt} " +
                "retry_after_ms=${it.retryAfterMs} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        }
        when (outcome) {
            is CodespaceWakeOutcome.Ready -> report("event=wake_ready backend=${outcome.backend} " +
                "route_ready=${outcome.routeReady} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
            is CodespaceWakeOutcome.Failed -> report("event=wake_failed backend=${outcome.backend} " +
                "http=${outcome.httpCode} control_plane_unavailable=${outcome.controlPlaneUnavailable} " +
                "retry_allowed=${outcome.retryAllowed} retry_after_ms=${outcome.retryAfterMs} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
            is CodespaceWakeOutcome.TimedOut -> report("event=wake_timeout backend=${outcome.backend} " +
                "retry_after_ms=${outcome.retryAfterMs} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        }
        assertTrue("The selected account could not wake its Codespace on the physical network",
            outcome is CodespaceWakeOutcome.Ready)
    }

    private fun selectedWakeRequest(context: G2RayApplication): CodespaceWakeRequest {
        val repository = context.accountRepository
        assertTrue("Saved data failed to load", repository.loadError.value == null)
        val selection = repository.activeSelection.value
        val account = repository.accounts.value.firstOrNull { it.id == selection.accountId }
            ?: error("Select a Codespace account before this test")
        val workerKey = repository.apiKeys.value.firstOrNull {
            it.id == selection.apiKeyId && it.accountId == account.id && it.enabled &&
                it.kind == ApiKeyKind.WORKER_WAKE_SECRET
        } ?: repository.enabledApiKey(account.id, ApiKeyKind.WORKER_WAKE_SECRET)
        val githubKey = repository.enabledApiKey(account.id, ApiKeyKind.GITHUB_TOKEN)
        val controlPlane = repository.workerControlPlane.value
        val mode = InstrumentationRegistry.getArguments().getString("wakeBackend")?.let {
            CodespaceWakeMode.valueOf(it)
        } ?: account.wakeMode
        return CodespaceWakeRequest(
            mode = mode,
            githubCodespaceName = account.codespaceName.orEmpty(),
            workerCodespaceId = account.workerCodespaceId ?: account.codespaceName,
            workerBaseUrls = controlPlane?.workerBaseUrls()?.takeIf { it.isNotEmpty() }
                ?: account.workerBaseUrls(),
            workerSecret = controlPlane?.encryptedWakeSecret?.takeIf { it.isNotBlank() }
                ?: workerKey?.encryptedValue,
            githubToken = githubKey?.encryptedValue
        )
    }

    @Test
    fun selectedProfileCarriesTrafficAndRecoversAfterBackgroundIdle() = runLiveTest()

    @Test
    fun selectedProfileAutomaticallyWakesAfterProviderIdleShutdown() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Provider idle shutdown requires -e liveIdleShutdown true",
            args.getString("liveIdleShutdown") == "true")
        require(args.getString("smallProbesOnly") == "true" && args.getString("resumeVpnActivity") == "false") {
            "Use only small probes and do not reopen the app before automatic recovery"
        }
        require(!args.getString("expectedCodespace").isNullOrBlank()) { "Supply the expected active Codespace" }
        runLiveTest(naturalIdleWake = true)
    }

    @Test
    fun selectedProfileStartsThroughUiAndSurvivesIdle() = runLiveTest(uiStart = true)

    @Test
    fun selectedAccountControlPlaneWorksWhileVpnIsActive() = runLiveTest(controlPlaneCheck = true)

    @Test
    fun selectedProfileStartsWithSmallProbes() = runLiveTest(startupOnly = true)

    @Test
    fun selectedProfileVerifiesSyntheticIntegrity() {
        assumeTrue("Requires explicit liveIntegrity=true",
            InstrumentationRegistry.getArguments().getString("liveIntegrity") == "true")
        runLiveTest(acceptanceCheck = { context, client ->
            withContext(Dispatchers.IO) { verifySyntheticIntegrity(context, client, ::report) }
        })
    }

    @Test
    fun selectedProfileCompletesSyntheticEventStream() {
        assumeTrue("Owned SSE requires explicit liveEventStream=true",
            InstrumentationRegistry.getArguments().getString("liveEventStream") == "true")
        runLiveTest(acceptanceCheck = { context, client ->
            withContext(Dispatchers.IO) { verifySyntheticEventStream(context, client, ::report) }
        })
    }

    @Test
    fun selectedProfileSustainsPublicEventStream() {
        assumeTrue("Public SSE requires explicit livePublicEventStream=true",
            InstrumentationRegistry.getArguments().getString("livePublicEventStream") == "true")
        runLiveTest(acceptanceCheck = { context, client ->
            withContext(Dispatchers.IO) { verifyPublicEventStream(context, client, ::report) }
        })
    }

    @Test
    fun optionalDomainBypassUsesPhysicalExitWithoutChangingDefaultVpnRouting() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Bypass checks require -e liveRouting true and -e liveVpn true",
            args.getString("liveRouting") == "true" && args.getString("liveVpn") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val preferences = VpnEnginePreferences(context.secureStore)
        val original = preferences.readSettings()
        val fakeDns = args.getString("routingFakeDns") == "true"
        try {
            preferences.setRoutingPolicy(RoutingPolicy(bypassDomains = listOf("www.cloudflare.com")))
            preferences.setFastDnsEnabled(fakeDns)
            runLiveTest(acceptanceCheck = { _, client ->
                withContext(Dispatchers.IO) {
                    val network = requireNotNull(SocketProtector.underlyingNetworks.value)
                    val url = "https://www.cloudflare.com/cdn-cgi/trace"
                    val direct = network.openConnection(java.net.URL(url)) as java.net.HttpURLConnection
                    val expectedIp = try {
                        direct.connectTimeout = 10_000; direct.readTimeout = 10_000
                        assertEquals("Physical trace endpoint unavailable", 200, direct.responseCode)
                        direct.inputStream.use(::traceIp)
                    } finally { direct.disconnect() }
                    val bypassIp = client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        assertEquals("Bypass trace endpoint unavailable", 200, response.code)
                        requireNotNull(response.body).byteStream().use(::traceIp)
                    }
                    assertEquals("Domain rule did not use the physical exit", expectedIp, bypassIp)
                    report("optional_domain_bypass_verified=true fake_dns=$fakeDns physical_ip_match=true")
                }
            })
        } finally {
            preferences.setRoutingPolicy(original.routingPolicy)
            preferences.setFastDnsEnabled(original.fastDnsEnabled)
        }
    }

    @Test
    fun selectedProfileChangesIpv4EgressAndCapturesUdpDns() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Egress checks require -e liveEgress true -e liveVpn true -e smallProbesOnly true",
            args.getString("liveEgress") == "true" && args.getString("liveVpn") == "true" &&
                args.getString("smallProbesOnly") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val physical = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        assertTrue("A VPN-off cellular baseline is required",
            physical?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                !physical.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        val physicalClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).strictSyntheticRequests()
            .callTimeout(12, TimeUnit.SECONDS).build()
        val before = try {
            observeIpv4Egress(physicalClient)
        } finally {
            physicalClient.connectionPool.evictAll()
        }
        try {
            verifyUdpDnsCapture(timeoutMs = 1_500)
            error("The mobile network also answered the reserved DNS destination; interception cannot be attributed")
        } catch (_: SocketTimeoutException) {
            // No matching answer without the VPN.
        } catch (_: PortUnreachableException) {
            // Some networks reject a reserved destination instead of dropping it.
        }
        runLiveTest(acceptanceCheck = { _, client ->
            withContext(Dispatchers.IO) {
                val after = observeIpv4Egress(client)
                assertTrue("The tunneled request was observed at the same public IPv4 as the cellular baseline",
                    before.ip != after.ip)
                val link = requireNotNull(connectivity.getLinkProperties(connectivity.activeNetwork))
                assertEquals(setOf("1.1.1.1", "8.8.8.8"), link.dnsServers.map { it.hostAddress }.toSet())
                verifyUdpDnsCapture(timeoutMs = 7_000)
                report("event=egress_verified physical_ip_reused=false " +
                    "physical_country=${before.country} vpn_country=${after.country} " +
                    "vpn_dns_link_configured=true test_net_udp_dns_captured=true")
            }
        })
    }

    private data class Ipv4Egress(val ip: String, val country: String)

    private fun observeIpv4Egress(client: OkHttpClient): Ipv4Egress {
        // Literal IPv4 separates egress observation from DNS availability and cache state.
        val request = Request.Builder().url("https://1.1.1.1/cdn-cgi/trace")
            .header("Cache-Control", "no-store").build()
        return client.newCall(request).execute().use { response ->
            assertEquals("IPv4 observer did not return a successful trace", 200, response.code)
            val fields = requireNotNull(response.body).byteStream().use(::readBoundedTrace)
            val address = fields.firstOrNull { it.startsWith("ip=") }?.substringAfter("ip=").orEmpty()
            val octets = address.split('.')
            require(octets.size == 4 && octets.all { it.matches(Regex("[0-9]{1,3}")) && it.toInt() <= 255 }) {
                "The trace did not contain a numeric IPv4 address"
            }
            val country = fields.firstOrNull { it.startsWith("loc=") }?.substringAfter("loc=")
                ?.takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "unknown"
            Ipv4Egress(address, country)
        }
    }

    private fun verifyUdpDnsCapture(timeoutMs: Int) {
        val id = kotlin.random.Random.nextInt(0x10000)
        val query = DnsMessage.builder().setQuestion(egressDnsQuestion).setId(id)
            .setRecursionDesired(true).build().toArray()
        DatagramSocket().use { socket ->
            // TEST-NET-1 has no public DNS service. A valid answer must be intercepted.
            socket.connect(InetSocketAddress("192.0.2.1", 53))
            socket.soTimeout = timeoutMs
            socket.send(DatagramPacket(query, query.size))
            val reply = DatagramPacket(ByteArray(512), 512)
            socket.receive(reply)
            val packet = reply.data.copyOfRange(reply.offset, reply.offset + reply.length)
            assertTrue("DNS capture requires a complete matching IPv4 answer", answersEgressQuery(packet, id))
        }
    }

    private fun traceIp(input: InputStream): String = readBoundedTrace(input)
        .firstOrNull { it.startsWith("ip=") }?.substringAfter("ip=")
        ?.takeIf { it.isNotBlank() } ?: error("Trace response omitted its IP")

    private fun readBoundedTrace(input: InputStream): List<String> {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= 16_384) { "Trace response exceeded its budget" }
            bytes.write(buffer, 0, count)
        }
        return bytes.toString(Charsets.UTF_8.name()).lineSequence().map { it.trim() }.toList()
    }

    @Test
    fun selectedProfileComparesHevLatencyAndBulk() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("hevComparison") == "true")
        require(args.getString("engine") == "hev" && args.getString("sameEdgeComparison") == "true")
        runLiveTest(acceptanceCheck = { _, client ->
            val connections = java.util.concurrent.atomic.AtomicInteger()
            val pooled = client.newBuilder().strictSyntheticRequests()
                .eventListener(object : EventListener() {
                    override fun connectStart(call: okhttp3.Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connections.incrementAndGet()
                    }
                })
                .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
                .callTimeout(6, TimeUnit.SECONDS).build()
            val fresh = pooled.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
            val bulk = pooled.newBuilder().callTimeout(30, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS).build()
            val expected = observeIpv4Egress(pooled)
            val splitBody = object : okhttp3.RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength() = 2L
                override fun writeTo(sink: okio.BufferedSink) {
                    sink.writeByte(1).flush()
                    sink.writeByte(2).flush()
                }
            }
            var failures = 0
            fun sample(kind: String, index: Int, operation: () -> Unit) {
                val start = SystemClock.elapsedRealtime()
                val before = connections.get()
                val result = try {
                    operation()
                    check(kind != "fresh" || connections.get() > before)
                    if (kind in setOf("pooled", "split") && connections.get() != before) "reopened" else "ok"
                } catch (error: IOException) {
                    failures++
                    error.javaClass.simpleName
                }
                report("event=hev_sample kind=$kind index=$index result=$result " +
                    "elapsed_ms=${SystemClock.elapsedRealtime() - start}")
            }
            try {
                repeat(2) { block ->
                    // Prime the two hosts separately and exclude both warmups from latency results.
                    check(observeIpv4Egress(pooled) == expected)
                    fun splitPost() {
                        val request = Request.Builder().url("https://speed.cloudflare.com/__up")
                            .post(splitBody).build()
                        pooled.newCall(request).execute().use { response ->
                            check(response.isSuccessful)
                            requireNotNull(response.body).byteStream().use { input ->
                                var bytes = 0
                                while (input.read() != -1) check(++bytes <= 4096)
                            }
                        }
                    }
                    splitPost()
                    repeat(10) { n ->
                        val index = 10 * block + n
                        sample("pooled", index) { check(observeIpv4Egress(pooled) == expected) }
                        sample("fresh", index) { check(observeIpv4Egress(fresh) == expected) }
                        if (n % 2 == 0) sample("split", index) { splitPost() }
                    }
                    sample("download", block) {
                        val url = "https://speed.cloudflare.com/__down?bytes=$BOUNDED_DOWNLOAD_BYTES&nonce=" +
                            SystemClock.elapsedRealtimeNanos()
                        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
                        bulk.newCall(request).execute().use { response ->
                            check(response.code == 200)
                            readTransferBody(requireNotNull(response.body).byteStream(), BOUNDED_DOWNLOAD_BYTES)
                        }
                    }
                }
                assertEquals(expected, observeIpv4Egress(fresh))
                assertEquals("HEV comparison had failed requests", 0, failures)
            } finally {
                pooled.connectionPool.evictAll()
                fresh.connectionPool.evictAll()
            }
        })
    }

    @Test
    fun selectedProfileCarriesBoundedTransferSamples() {
        assumeTrue("Larger transfers require -e liveTransfers true",
            InstrumentationRegistry.getArguments().getString("liveTransfers") == "true")
        runLiveTest(transferOnly = true)
    }

    @Test
    fun selectedProfilePlaysBoundedYoutubeSample() {
        assumeTrue("Third-party video tests require -e liveVideo true",
            InstrumentationRegistry.getArguments().getString("liveVideo") == "true")
        runLiveTest(videoOnly = true)
    }

    @Test
    fun transferReaderRejectsTruncatedAndOversizedBodies() {
        assertEquals(4, readTransferBody(ByteArrayInputStream(ByteArray(4)), 4))
        assertThrows(IOException::class.java) { readTransferBody(ByteArrayInputStream(ByteArray(3)), 4) }
        val oversized = ByteArrayInputStream(ByteArray(100))
        assertThrows(IOException::class.java) { readTransferBody(oversized, 4) }
        assertEquals("Oversized responses must stop after one extra byte", 95, oversized.available())
    }

    @Test
    fun youtubeObservationNeverCreditsAnUnobservedGapOrAStoppedPlayer() {
        val observation = PlayingObservation()
        observation.record(0L, true)
        observation.record(100L, true)
        assertEquals(100L, observation.observedMs)
        observation.record(10_000L, true)
        assertEquals("A suspended observer cannot certify uninterrupted playback", 100L, observation.observedMs)
        observation.record(10_100L, false)
        observation.record(10_200L, true)
        assertEquals("A stopped interval cannot count as playing", 100L, observation.observedMs)
        observation.record(10_300L, true)
        assertEquals(200L, observation.observedMs)
    }

    @Test
    fun youtubeLimitsKeepBudgetDefaultsAndRequireLongerPlaybackForExtendedRuns() {
        assertEquals(VideoTestLimits(60_000L, 12L * 1024 * 1024, 15_000L), videoTestLimits(Bundle()))
        val extended = Bundle().apply {
            putString("videoDurationSeconds", "180")
            putString("videoBudgetMiB", "256")
        }
        assertEquals(VideoTestLimits(180_000L, 256L * 1024 * 1024, 150_000L), videoTestLimits(extended))
        for ((key, values) in mapOf(
            "videoDurationSeconds" to listOf("", "invalid", "59", "601", "9223372036854775807"),
            "videoBudgetMiB" to listOf("", "invalid", "11", "2049", "9223372036854775807")
        )) {
            values.forEach { value ->
                assertThrows(IllegalArgumentException::class.java) {
                    videoTestLimits(Bundle().apply { putString(key, value) })
                }
            }
        }
        assertEquals(2_048L * 1024 * 1024,
            videoTestLimits(Bundle().apply { putString("videoBudgetMiB", "2048") }).mobileBudgetBytes)
    }

    @Test
    fun selectedProfileRecoversAfterRepeatedCoreFailures() {
        assumeTrue(
            "Core failure injection requires -e liveCoreRecovery true",
            InstrumentationRegistry.getArguments().getString("liveCoreRecovery") == "true"
        )
        runLiveTest(coreFailureCycles = 2)
    }

    @Test
    fun selectedProfileMakesOneLiveStandbyRoundTrip() {
        val args = InstrumentationRegistry.getArguments()
        val resetMode = args.getString("livePrimaryRestart")
        val simulateReset = resetMode == "simulate"
        assumeTrue("Choose one authorized restart or a read-only provider simulation",
            args.getString("liveVpn") == "true" && args.getString("liveStandby") == "true" &&
                (resetMode == "once" || simulateReset))
        require(!simulateReset || args.getString("coldStandby") != "true")
        require(args.getString("smallProbesOnly") == "true" && args.getString("transport") == null &&
            args.getString("sameEdgeComparison") == null && args.getString("xhttpTuning") == null)
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repo = context.accountRepository
        val selection = repo.activeSelection.value
        val saved = repo.profiles.value.associate { it.id to it.rawUri }
        val prefs = VpnEnginePreferences(context.secureStore)
        val settings = prefs.readSettings()
        val primary = requireNotNull(args.getString("expectedCodespace"))
        val secondary = requireNotNull(args.getString("expectedStandby"))
        val accountId = requireNotNull(selection.accountId)
        val profile = VlessUriParser.parse(requireNotNull(saved[selection.profileId])).getOrThrow()
        assertExpectedDirectWake(context, primary, accountId, profile)
        val backup = requireNotNull(selectCodespaceStandby(
            accountId, primary, profile, settings.standbyAccountId, repo.accounts.value, repo.profiles.value
        ))
        require(secondary == backup.codespaceName && secondary != primary)
        val coldToken = if (args.getString("coldStandby") == "true") {
            requireNotNull(repo.enabledApiKey(backup.accountId, ApiKeyKind.GITHUB_TOKEN)?.encryptedValue)
        } else null
        var standbyExit: String? = null
        if (coldToken == null) runLiveTest(standbyControl = backup, acceptanceCheck = { _, client ->
            standbyExit = observeIpv4Egress(client).ip
            report("event=standby_control_verified")
        })
        fun checkSettings() {
            check(repo.activeSelection.value == selection && settings == prefs.readSettings())
            check(saved == repo.profiles.value.associate { it.id to it.rawUri })
        }
        checkSettings()
        runLiveTest(uiStart = true, acceptanceCheck = { _, client ->
            checkSettings()
            val probe = client.newBuilder().callTimeout(4, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).connectionPool(ConnectionPool(1, 20, TimeUnit.SECONDS)).build()
            val initialExit = observeIpv4Egress(probe).ip
            val fresh = probe.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
            val control = fresh.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .callTimeout(8, TimeUnit.SECONDS).build()
            report("event=round_trip_control cold=${coldToken != null} numeric_peer=${SocketProtector.isNumericAddress(backup.profile.address)} " +
                "provider_reset=$resetMode")
            try {
                StandbyRoundTripAcceptance(
                    requireNotNull(SocketProtector.vpnService), context.getSystemService(ConnectivityManager::class.java),
                    accountId, primary, profile, backup, ::report
                ).run(
                    primaryToken = requireNotNull(selectedWakeRequest(context).githubToken),
                    coldStandbyToken = coldToken,
                    simulateReset = simulateReset,
                    checkBackup = {
                        val liveExit = observeIpv4Egress(control).ip
                        if (coldToken != null) {
                            check(liveExit != initialExit) { "Cannot distinguish standby from initial exit" }
                            standbyExit = liveExit
                        } else check(liveExit == standbyExit) { "Standby exit did not match the control" }
                    },
                    checkHandback = {
                        check(standbyExit != null && observeIpv4Egress(control).ip != standbyExit) {
                            "Cannot distinguish restored primary from standby exit"
                        }
                    },
                    probe = { observeIpv4Egress(probe).ip },
                    freshProbe = { observeIpv4Egress(fresh).ip }
                )
                client.connectionPool.evictAll()
                val finalExit = observeIpv4Egress(client).ip
                check(initialExit == standbyExit || finalExit != standbyExit) { "Still using standby exit after return" }
                report("event=round_trip_primary_return same_primary_exit=${initialExit == finalExit}")
                assertResponsiveQuorum(probeHttpsQuorum(client, "after_handback"), "after_handback")
                verifyUdpDnsCapture(timeoutMs = 7_000)
                checkSettings()
                report("event=round_trip_verified configs_and_settings_unchanged=true")
            } finally {
                probe.connectionPool.evictAll()
            }
        })
    }

    @Test
    fun selectedProfileHandsOffToLiveStandby() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires a separate authorized standby and an operator-controlled outage",
            args.getString("liveStandby") == "true" && args.getString("liveVpn") == "true")
        require(args.getString("smallProbesOnly") == "true" && args.getString("transport") == null &&
            args.getString("sameEdgeComparison") == null && args.getString("xhttpTuning") == null)
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repo = context.accountRepository
        val selection = repo.activeSelection.value
        val saved = repo.profiles.value.associate { it.id to it.rawUri }
        val prefs = VpnEnginePreferences(context.secureStore)
        val settings = prefs.readSettings()
        val primary = requireNotNull(args.getString("expectedCodespace"))
        val secondary = requireNotNull(args.getString("expectedStandby"))
        val accountId = requireNotNull(selection.accountId)
        val profile = VlessUriParser.parse(requireNotNull(saved[selection.profileId])).getOrThrow()
        assertExpectedDirectWake(context, primary, accountId, profile)
        val backup = requireNotNull(selectCodespaceStandby(
            accountId, primary, profile, settings.standbyAccountId, repo.accounts.value, repo.profiles.value
        )) { "Choose an enabled standby with a valid, distinct origin" }
        require(backup.codespaceName == secondary)

        // Observe the actual backup exit first. This test never sends a provider stop.
        var expectedExit: String? = null
        runLiveTest(standbyControl = backup, acceptanceCheck = { _, client ->
            expectedExit = observeIpv4Egress(client).ip
            report("event=standby_control_verified")
        })
        requireNotNull(expectedExit)
        check(repo.activeSelection.value == selection && settings == prefs.readSettings())
        runLiveTest(acceptanceCheck = { _, client ->
            val service = requireNotNull(SocketProtector.vpnService)
            fun read(name: String) = G2RayVpnService::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(service)
            val tun = requireNotNull(read("vpnInterface") as? ParcelFileDescriptor)
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val vpn = requireNotNull(connectivity.activeNetwork)
            val primaryExit = observeIpv4Egress(client).ip
            check(read("activeAccountId") == accountId && read("activeProfile") == profile)
            val simulate = args.getString("simulateShutdownSignal") == "true"
            val watch = client.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()
            val start = SystemClock.elapsedRealtime()
            var lastPrimary = start
            var failures = 0
            if (simulate) {
                report("event=standby_rehearsal shutdown_signal=simulated")
                rehearseShutdown(service, primary)
            } else {
                report("event=standby_ready_for_operator distinct_exits=${primaryExit != expectedExit}")
            }
            withTimeout(180_000L) {
                while (true) {
                    delay(1_000L)
                    check(read("vpnInterface") === tun && tun.fileDescriptor.valid() &&
                        vpn == connectivity.activeNetwork &&
                        connectivity.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    ) { "VPN capture changed during standby handoff" }
                    // Two workspaces can share an outbound IP, or a restart can
                    // change it. Require the verified runtime identity before I/O.
                    val state = VpnStateRepository.state.value
                    val onBackup = state.tunnelState == TunnelState.Connected && state.tunnelVerified &&
                        read("activeAccountId") == backup.accountId && read("activeProfile") == backup.profile
                    watch.connectionPool.evictAll()
                    val exit = try {
                        observeIpv4Egress(watch).ip
                    } catch (_: IOException) {
                        failures++
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (!onBackup) {
                        if (exit == primaryExit && read("activeAccountId") == accountId &&
                            VpnStateRepository.state.value.tunnelVerified) lastPrimary = now
                        continue
                    }
                    check(exit == expectedExit) { "Unexpected public exit during handoff" }
                    report("event=standby_first_response observed_gap_ms=${now - lastPrimary} " +
                        "watch_ms=${now - start} failed_observations=$failures")
                    break
                }
                VpnStateRepository.state.first {
                    it.tunnelState == TunnelState.Connected && it.tunnelVerified &&
                        read("activeAccountId") == backup.accountId
                }
            }
            check(read("activeProfile") == backup.profile && read("activeStandbyName") == backup.displayName)
            assertResponsiveQuorum(probeHttpsQuorum(client, "after_standby"), "after_standby")
            verifyUdpDnsCapture(timeoutMs = 7_000)
            if (args.getString("standbyTrafficControl") == "true") {
                // Correlate a bounded transfer with the standby server's read-only counters.
                val id = traceIdentity.nextRequestId()
                recordBulkRequest(SyntheticTransferRecorder.Kind.Download, id) { trace, progress ->
                    downloadControl(client, 512 * 1024, id, trace, progress)
                }
            }
            check(read("vpnInterface") === tun && tun.fileDescriptor.valid() && vpn == connectivity.activeNetwork)
            check(observeIpv4Egress(client).ip == expectedExit)
            check(read("activeAccountId") == backup.accountId && read("activeProfile") == backup.profile)
            check(repo.activeSelection.value == selection && prefs.readSettings() == settings)
            check(repo.profiles.value.associate { it.id to it.rawUri } == saved)
            report("event=standby_verified exit_matched=true tun_retained=true configs_and_settings_unchanged=true " +
                "simulated_signal=$simulate")
        })
    }

    /** Simulate only the failure trigger and provider status. Both data paths are live. */
    private suspend fun rehearseShutdown(service: G2RayVpnService, primary: String) {
        val serviceClass = G2RayVpnService::class.java
        val field = serviceClass.getDeclaredField("githubCoordinator\$delegate").apply { isAccessible = true }
        val previous = field.get(service)
        val reads = AtomicInteger()
        val api = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                check(codespaceName == primary)
                reads.incrementAndGet()
                return Response.success(GitHubCodespaceResponse(
                    name = primary, state = "ShuttingDown", pending_operation = false
                ))
            }

            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> =
                error("Rehearsal must not request a start")
        }
        val schedule = serviceClass.getDeclaredMethod(
            "scheduleRouteRecovery", String::class.java, java.lang.Long.TYPE, RouteFailureScope::class.java
        ).apply { isAccessible = true }
        val recovery = serviceClass.getDeclaredField("routeRecoveryJob").apply { isAccessible = true }
        try {
            val job = synchronized(service) {
                val prior = recovery.get(service)
                field.set(service, lazyOf(GitHubCodespaceCoordinator(api)))
                schedule.invoke(service, "Standby test route loss", 0L, RouteFailureScope.XrayRoute)
                requireNotNull((recovery.get(service) as? Job)?.takeIf { it !== prior })
            }
            withTimeout(45_000L) { job.join() }
            check(!job.isCancelled && reads.get() == 1)
        } finally {
            field.set(service, previous)
        }
    }

    @Test
    fun selectedProfileFallsBackAfterInjectedIdleWakeFailure() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Wake error injection requires -e liveIdleWakeFailure true", args.getString("liveIdleWakeFailure") == "true")
        require(args.getString("smallProbesOnly") == "true") { "This control requires small probes only" }
        val expected = requireNotNull(args.getString("expectedCodespace")) { "Supply the expected active Codespace" }
        runLiveTest(acceptanceCheck = { _, client ->
            val service = requireNotNull(SocketProtector.vpnService)
            val serviceClass = G2RayVpnService::class.java
            fun field(name: String) = serviceClass.getDeclaredField(name).apply { isAccessible = true }
            val tun = requireNotNull(field("vpnInterface").get(service))
            val token = field("activeLifecycleToken").getLong(service)
            val accountId = requireNotNull(field("activeAccountId").get(service) as? String)
            val timer = field("codespaceIdleWakeTimer").get(service) as CodespaceIdleWakeTimer
            val delegate = field("codespaceWakeCoordinator\$delegate")
            val original = delegate.get(service)
            val wakeCalls = AtomicInteger()
            val fixture = CodespaceWakeCoordinator(
                workerWake = { _, _ -> error("The Direct GitHub control must not call a Worker") },
                githubWake = { request, _ ->
                    assertEquals(expected, request.codespaceName)
                    assertTrue("Expected the idle-priority attempt before local recovery", request.prioritizeIdleWake)
                    assertEquals(1, wakeCalls.incrementAndGet())
                    report("event=injected_idle_wake_failure status=503 external_start_sent=false")
                    GitHubCodespaceOutcome.Failed("Injected wake failure", controlPlaneUnavailable = true, httpCode = 503)
                }
            )
            val schedule = serviceClass.getDeclaredMethod(
                "scheduleRouteRecovery", String::class.java, java.lang.Long.TYPE, RouteFailureScope::class.java
            ).apply { isAccessible = true }
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val job = synchronized(service) {
                    val previousJob = field("routeRecoveryJob").get(service)
                    // Use a test clock observation, not the host's real idle policy.
                    timer.clear()
                    timer.observe(
                        IdleWakeTarget(token, accountId, expected),
                        GitHubCodespaceResponse(
                            name = expected, state = "Available", last_used_at = "2030-01-01T00:00:00Z",
                            idle_timeout_minutes = 89
                        ),
                        wallMs = 1_893_456_000_000L + 89 * 60_000L,
                        elapsedMs = startedAt
                    )
                    delegate.set(service, lazyOf(fixture))
                    schedule.invoke(service, "Injected route failure for idle wake control", 0L, RouteFailureScope.XrayRoute)
                    requireNotNull((field("routeRecoveryJob").get(service) as? Job)?.takeIf { it !== previousJob })
                }
                withTimeout(50_000L) { job.join() }
                assertFalse("Recovery job was cancelled", job.isCancelled)
                assertEquals(1, wakeCalls.get())
                val recovered = VpnStateRepository.state.value
                assertEquals(TunnelState.Connected, recovered.tunnelState)
                assertTrue("Normal recovery did not verify the route", recovered.tunnelVerified)
                assertTrue("Normal recovery did not retain the VPN interface", tun === field("vpnInterface").get(service))
                val recoveryMs = SystemClock.elapsedRealtime() - startedAt
                client.connectionPool.evictAll()
                assertResponsiveQuorum(probeHttpsQuorum(client, "after_injected_idle_wake_failure"), "after_injected_idle_wake_failure")
                report("event=idle_wake_failure_fallback_verified wake_attempts=1 tun_retained=true recovered_ms=$recoveryMs")
            } finally {
                delegate.set(service, original)
                timer.clear()
            }
        })
    }

    @Test
    fun selectedProfileRecoversAfterMobileDataOutage() {
        assumeTrue("Physical network changes require -e liveNetworkRecovery true",
            InstrumentationRegistry.getArguments().getString("liveNetworkRecovery") == "true")
        assumeTrue("The on-device restoration script requires Android 12 or newer",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        runLiveTest(acceptanceCheck = ::verifyMobileDataOutage)
    }

    @Test
    fun selectedProfileReverifiesOnSameNetworkLinkChange() {
        assumeTrue("Injecting a selected-link callback requires liveLinkChange=true",
            InstrumentationRegistry.getArguments().getString("liveLinkChange") == "true")
        assumeTrue("The fixture requires the public LinkProperties setter", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        runLiveTest(acceptanceCheck = { context, client ->
            val service = requireNotNull(SocketProtector.vpnService)
            val network = requireNotNull(SocketProtector.underlyingNetworks.value)
            val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
            val original = requireNotNull(manager.getLinkProperties(network))
            val parcel = Parcel.obtain()
            val changed = try {
                original.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                LinkProperties.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
            val newResolver = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
            changed.setDnsServers(listOf(newResolver) + original.dnsServers.filter { it != newResolver })
            check(changed.dnsServers != original.dnsServers)
            fun field(name: String): Any? = G2RayVpnService::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(service)

            val tun = requireNotNull(field("vpnInterface"))
            val recoveryBefore = field("routeRecoveryJob")
            val generation = field("underlyingNetworkGeneration") as AtomicLong
            val callback = field("underlyingNetworkCallback") as ConnectivityManager.NetworkCallback
            val queued = synchronized(service) {
                // Reset the test baseline, not the Android network configuration.
                G2RayVpnService::class.java.getDeclaredField("underlyingLinkSnapshot")
                    .apply { isAccessible = true }.set(service, null)
                val before = generation.get()
                val socketsBefore = SocketProtector.underlyingNetworkGeneration()
                callback.onLinkPropertiesChanged(network, original)
                assertEquals(before, generation.get())
                callback.onLinkPropertiesChanged(network, changed)
                val job = requireNotNull(field("networkHandoffJob") as? Job)
                callback.onLinkPropertiesChanged(network, changed)
                assertEquals(before + 1, generation.get())
                assertEquals(socketsBefore + 1, SocketProtector.underlyingNetworkGeneration())
                assertTrue(job === field("networkHandoffJob"))
                job
            }
            withTimeout(30_000L) { queued.join() }
            assertFalse("Same-network verification was cancelled", queued.isCancelled)
            assertTrue("A healthy link change replaced the TUN", tun === field("vpnInterface"))
            assertTrue("A healthy link change requested core recovery", recoveryBefore === field("routeRecoveryJob"))
            assertTrue("VPN did not stay verified", VpnStateRepository.state.value.tunnelVerified)
            client.connectionPool.evictAll()
            assertResponsiveQuorum(probeHttpsQuorum(client, "same_network_link_change"), "same_network_link_change")
            report("event=selected_link_change_verified same_network=true injected_callback=true tun_retained=true")
        })
    }

    @Test
    fun selectedProfileKeepsResponsiveDuringConcurrentTransfers() {
        assumeTrue("Loaded transfers require -e liveLoadedTransfers true",
            InstrumentationRegistry.getArguments().getString("liveLoadedTransfers") == "true")
        runLiveTest(acceptanceCheck = { _, client -> verifyLoadedTransfers(client) })
    }

    @Test
    fun selectedProfileUploadsThroughTunAndSocksControls() {
        assumeTrue("Upload controls require -e liveUploadControls true",
            InstrumentationRegistry.getArguments().getString("liveUploadControls") == "true")
        runLiveTest(acceptanceCheck = { context, client ->
            verifyTransferControls(context, client, SyntheticTransferRecorder.Kind.Upload)
        })
    }

    @Test
    fun selectedProfileDownloadsThroughTunAndSocksControls() {
        assumeTrue("Download controls require -e liveDownloadControls true",
            InstrumentationRegistry.getArguments().getString("liveDownloadControls") == "true")
        runLiveTest(acceptanceCheck = { context, client ->
            verifyTransferControls(context, client, SyntheticTransferRecorder.Kind.Download)
        })
    }

    @Test
    fun selectedAccountDiscoversAndMeasuresEdgesWithoutSaving() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires liveDiscovery=true", args.getString("liveDiscovery") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repo = context.accountRepository
        val selection = repo.activeSelection.value
        val saved = repo.profiles.value.toList()
        val prefs = VpnEnginePreferences(context.secureStore)
        val settings = prefs.readSettings()
        val selected = saved.single { it.id == selection.profileId && it.accountId == selection.accountId }
        val profile = VlessUriParser.parse(selected.rawUri).getOrThrow()
        val expected = requireNotNull(args.getString("expectedCodespace"))
        assertExpectedDirectWake(context, expected, selected.accountId, profile)
        val profiles = saved.filter { it.accountId == selected.accountId }
            .mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
            .filter { CodespaceProfileIdentity.matches(it, expected) }
        val networks = context.routeMeasurementContext
        val observer = launch { networks.changes().collect {} }
        try {
            val network = withTimeout(5_000L) {
                while (networks.capture() == null) delay(50)
                requireNotNull(networks.capture())
            }
            val targets = G2RayViewModel.discoveryTargets(profiles)
            val discovery = G2RayViewModel.newRouteDiscovery()
            val start = SystemClock.elapsedRealtime()
            val hints = prefs.edgeHints(targets.keys)
            val found = discovery.discover(targets, network, hints = hints)
            val elapsed = SystemClock.elapsedRealtime() - start
            check(networks.isCurrent(network))
            val generated = G2RayViewModel.generateRouteCandidates(profiles, found)
            check(generated.all { CodespaceProfileIdentity.matches(it, expected) })
            val fresh = found.count { item -> item.sources.any { it != "saved" && it != RouteCandidateDiscovery.SOURCE_HINT } }
            val cached = found.count { RouteCandidateDiscovery.SOURCE_HINT in it.sources }
            report("event=discovery_hints cached=$cached endpoints=${hints.size}")
            val doh = found.count { item -> item.sources.any { it.endsWith("_doh") || it.startsWith("google_ecs_") } }
            report("event=discovery saved=${profiles.size} targets=${targets.size} candidates=${found.size} " +
                "fresh=$fresh doh=$doh generated=${generated.size} elapsed_ms=$elapsed")
            val samples = listOf(profile) + generated.take(4)
            val results = withContext(Dispatchers.IO) {
                XrayCoreManager().measureDelaySummaryBatch(
                    samples, context.filesDir.absolutePath, dpiCompatibilityEnabled = settings.dpiCompatibilityEnabled,
                    checkActive = { check(networks.isCurrent(network)) }
                )
            }
            check(networks.isCurrent(network))
            check(results.size == samples.size)
            results.forEachIndexed { index, result ->
                report("event=discovery_measure saved=${index == 0} success=${result.successfulSamples} " +
                    "total=${result.totalSamples} median_ms=${result.medianMs}")
            }
            check(results.first().successfulSamples >= 2) { "Selected route did not pass repeated probes" }
            if (args.getString("requireHints") == "true") {
                check(cached > 0) { "No verified-session hints survived disconnect" }
            } else {
                check(fresh > 0) { "Only saved addresses were available on this network" }
            }
        } finally {
            observer.cancelAndJoin()
            check(selection == repo.activeSelection.value && saved == repo.profiles.value && settings == prefs.readSettings())
        }
    }

    @Test
    fun selectedProfileSamplesOptimizerWithoutSaving() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires liveOptimizerSample=true", args.getString("liveOptimizerSample") == "true")
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repository = context.accountRepository
        assertNull(repository.loadError.value)
        val selection = repository.activeSelection.value
        val saved = repository.profiles.value.toList()
        val stored = saved.single { it.id == selection.profileId && it.accountId == selection.accountId }
        val profile = VlessUriParser.parse(stored.rawUri).getOrThrow()
        assertExpectedDirectWake(context, requireNotNull(args.getString("expectedCodespace")), stored.accountId, profile)
        val prefs = VpnEnginePreferences(context.secureStore)
        val settings = prefs.readSettings()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val physical = requireNotNull(connectivity.activeNetwork)
        check(connectivity.getNetworkCapabilities(physical)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false) {
            "Stop the VPN before testing the optimizer"
        }
        try {
            val probe = SocksRoutePerformanceProbe.forOptimization(manual = true)
            val manager = XrayCoreManager(probe)
            val result = withContext(Dispatchers.IO) {
                manager.measureRoutePerformance(profile, context.filesDir.absolutePath, settings.dpiCompatibilityEnabled)
            }
            assertEquals(physical, connectivity.activeNetwork)
            report("event=manual_transfer_probe bytes_requested=${probe.downloadBytes} " +
                "download_bps=${result.downloadBps} upload_bps=${result.uploadBps} success=${result.success}")
            assertTrue("Manual transfer download did not complete", result.success && (result.downloadBps ?: 0L) > 0L)
            assertTrue("Manual transfer upload did not complete", (result.uploadBps ?: 0L) > 0L)
        } finally {
            assertTrue("Optimizer probe changed selection", selection == repository.activeSelection.value)
            assertTrue("Optimizer probe changed saved profiles", saved == repository.profiles.value)
            assertTrue("Optimizer probe changed settings", settings == prefs.readSettings())
        }
    }

    @Test
    fun compareXhttpEdgeDownloadWithoutChangingSelection() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Edge controls require -e liveEdgeDownloads true", args.getString("liveEdgeDownloads") == "true")
        val outerControl = args.getString("compareOuterHttp")?.toBooleanStrict() ?: false
        val startupControl = args.getString("compareStartupProbe")?.toBooleanStrict() ?: false
        val standbyControl = args.getString("compareStandbyEdges")?.toBooleanStrict() ?: false
        val alternateEdge = args.getString("alternateEdge")
        require(listOf(outerControl, startupControl, standbyControl, alternateEdge != null).count { it } == 1) {
            "Choose exactly one comparison: alternateEdge, compareOuterHttp, compareStandbyEdges or compareStartupProbe"
        }
        require(alternateEdge == null || VlessUriParser.isUsablePublicIpv4(alternateEdge))
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        val repository = context.accountRepository
        assertNull(repository.loadError.value)
        val selection = repository.activeSelection.value
        val saved = repository.profiles.value.toList()
        val profile = saved.single { it.id == selection.profileId && it.accountId == selection.accountId }
        val source = VlessUriParser.parse(profile.rawUri).getOrThrow()
        val expected = requireNotNull(args.getString("expectedCodespace"))
        assertExpectedDirectWake(context, expected, profile.accountId, source)
        require(source.transport == Transport.XHTTP && source.security == "tls" && !source.allowInsecure &&
            VlessUriParser.isUsablePublicIpv4(source.address) && source.address != alternateEdge)
        val prefs = VpnEnginePreferences(context.secureStore)
        val settings = prefs.readSettings()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val physical = requireNotNull(connectivity.activeNetwork)
        check(connectivity.getNetworkCapabilities(physical)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false) {
            "Stop the VPN before running isolated edge download controls"
        }

        val size = if (standbyControl) 512 * 1024 else BOUNDED_DOWNLOAD_BYTES
        val probeProfile = if (standbyControl) {
            val backup = requireNotNull(selectCodespaceStandby(
                profile.accountId, expected, source, settings.standbyAccountId, repository.accounts.value, saved
            ))
            require(backup.codespaceName == args.getString("expectedStandby"))
            require(backup.profile.transport == Transport.XHTTP && VlessUriParser.isUsablePublicIpv4(backup.profile.address))
            backup
        } else null
        val arms = if (probeProfile != null) {
            val selected = probeProfile.profile
            val candidates = saved.asSequence().filter { it.accountId == probeProfile.accountId }
                .mapNotNull { VlessUriParser.parse(it.rawUri).getOrNull() }
                .filter { !it.allowInsecure && VlessUriParser.isUsablePublicIpv4(it.address) &&
                    VlessUriParser.transportTemplateKey(it) == VlessUriParser.transportTemplateKey(selected) }
                .map { it.address }.filter { it != selected.address }.distinct()
                .sortedByDescending { it == source.address }.take(4).toList()
            report("event=standby_edge_controls alternatives=${candidates.size} selected_matches_primary=${source.address == selected.address}")
            listOf(DownloadArm("standby", selected.address)) + candidates.mapIndexed { index, edge ->
                DownloadArm(if (edge == source.address) "same_edge" else "alternative_$index", edge)
            }
        } else if (startupControl) {
            listOf(DownloadArm("cold", source.address), DownloadArm("probed", source.address, probeFirst = true))
        } else if (outerControl) {
            require(!settings.dpiCompatibilityEnabled && source.finalMaskJson == null && source.cipherSuites == null)
            listOf(DownloadArm("saved", source.address), DownloadArm("go_h2", source.address, "h2"),
                DownloadArm("go_h1", source.address, "http/1.1"))
        } else {
            listOf(DownloadArm("saved", source.address), DownloadArm("alternate", requireNotNull(alternateEdge)))
        }
        var completed = 0
        var successfulWarmups = 0
        try {
            repeat(3) { index ->
                val offset = index % arms.size
                for ((label, edge, alpn, probeFirst) in arms.drop(offset) + arms.take(offset)) {
                    check(connectivity.activeNetwork == physical) { "Physical network changed across edge controls" }
                    val id = traceIdentity.nextRequestId()
                    val manager = XrayCoreManager(
                        downloadBridge(alpn), SocksRunningRouteProbe(),
                        routePerformanceProbe = RoutePerformanceProbe { port ->
                            if (probeFirst) {
                                val started = SystemClock.elapsedRealtime()
                                val probe = SocksRunningRouteProbe()
                                val warmup = try { probe.probe(port) } finally { probe.reset() }
                                if (warmup.success) successfulWarmups++
                                report("event=isolated_startup_probe sample=${index + 1} success=${warmup.success} " +
                                    "elapsed_ms=${SystemClock.elapsedRealtime() - started} ${correlation(id)}")
                                // Keep the transfer even if the preceding quorum failed.
                            }
                            val client = OkHttpClient.Builder().strictSyntheticRequests()
                                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
                                .protocols(listOf(Protocol.HTTP_1_1))
                                .callTimeout(if (standbyControl) 8L else 30L, TimeUnit.SECONDS)
                                .eventListenerFactory { call ->
                                    call.request().tag(VpnProbeTimingTrace::class.java)
                                        ?.listenerFor(call.request().url.host) ?: EventListener.NONE
                                }.build()
                            try {
                                recordBulkRequest(SyntheticTransferRecorder.Kind.Download, id) { trace, progress ->
                                    downloadControl(client, size, id, trace, progress)
                                }
                                RoutePerformanceSummary(true)
                            } finally {
                                client.connectionPool.evictAll()
                                client.dispatcher.executorService.shutdown()
                            }
                        }
                    )
                    val started = SystemClock.elapsedRealtime()
                    val result = withContext(Dispatchers.IO) {
                        manager.measureRoutePerformance(
                            (probeProfile?.profile ?: source).copy(address = edge),
                            context.filesDir.absolutePath, settings.dpiCompatibilityEnabled
                        )
                    }
                    if (result.success) completed++
                    report("event=isolated_edge_download route=$label sample=${index + 1} " +
                        "completed=${result.success} elapsed_ms=${SystemClock.elapsedRealtime() - started} ${correlation(id)}")
                    check(connectivity.activeNetwork == physical) { "Physical network changed during an edge control" }
                }
            }
        } finally {
            traceIdentity.releaseConnections()
            assertTrue("Comparison changed selection", selection == repository.activeSelection.value)
            assertTrue("Comparison changed saved profiles", saved == repository.profiles.value)
            assertTrue("Comparison changed settings", settings == prefs.readSettings())
            report("event=isolated_controls_restored selection_unchanged=true profiles_unchanged=true settings_unchanged=true")
        }
        assertEquals("Some isolated XHTTP downloads did not complete; compare the per-arm records", 3 * arms.size, completed)
        if (startupControl) assertEquals("Not all startup probes succeeded", 3, successfulWarmups)
    }

    private data class DownloadArm(
        val label: String, val edge: String, val alpn: String? = null, val probeFirst: Boolean = false
    )

    // Compare H1 vs H2 with the same TLS implementation, alongside the untouched
    // production profile. Only this ephemeral loopback probe sees the override.
    private fun downloadBridge(alpn: String?): XrayBridge {
        val delegate = ReflectionXrayBridge()
        if (alpn == null) return delegate
        require(alpn == "h2" || alpn == "http/1.1")
        return object : XrayBridge by delegate {
            override fun newRunFromJsonRequest(datDir: String, configJson: String): String {
                val root = JSONObject(configJson)
                val stream = root.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
                check(stream.getString("network") == "xhttp" && stream.getString("security") == "tls")
                val tls = stream.getJSONObject("tlsSettings")
                check(!tls.getBoolean("allowInsecure") && tls.getString("serverName").isNotBlank())
                tls.put("fingerprint", "hellogolang").put("alpn", JSONArray().put(alpn))
                return delegate.newRunFromJsonRequest(datDir, root.toString())
            }
        }
    }

    @Test
    fun deviceShellScriptExecutesMultipleCommandsThroughStdin() {
        assumeTrue("Bidirectional shell commands require Android 12 or newer",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        assertEquals("first\nsecond\n", executeOnDeviceScript("printf 'first\\n'\nprintf 'second\\n'"))
    }

    private fun engineFromTestArgument(value: String?): VpnEngineMode {
        val storageValue = value ?: VpnEngineMode.Hev.storageValue
        return requireNotNull(VpnEngineMode.entries.firstOrNull { it.storageValue == storageValue }) {
            "Test engine must be auto, hev, or xray_native"
        }
    }

    private fun runLiveTest(
        coreFailureCycles: Int = 0,
        uiStart: Boolean = false,
        controlPlaneCheck: Boolean = false,
        startupOnly: Boolean = false,
        transferOnly: Boolean = false,
        videoOnly: Boolean = false,
        naturalIdleWake: Boolean = false,
        standbyControl: CodespaceStandby? = null,
        acceptanceCheck: (suspend (Context, OkHttpClient) -> Unit)? = null
    ) = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Live network tests require -e liveVpn true", args.getString("liveVpn") == "true")
        val mobileRxBefore = TrafficStats.getMobileRxBytes()
        val mobileTxBefore = TrafficStats.getMobileTxBytes()
        val context = ApplicationProvider.getApplicationContext<G2RayApplication>()
        assertTrue("Grant VPN permission in the app before this test", VpnService.prepare(context) == null)
        val repository = context.accountRepository
        assertTrue("Saved data failed to load", repository.loadError.value == null)
        val selection = repository.activeSelection.value
        val selected = repository.profiles.value.firstOrNull { it.id == selection.profileId }
        assertNotNull("Select a working profile in the app before this test", selected)
        val transport = args.getString("transport")?.let { value ->
            Transport.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
                ?: error("Test transport must be xhttp or ws")
        }
        val comparing = args.getString("sameEdgeComparison") == "true"
        require(!comparing || !uiStart) { "A controlled comparison cannot use the saved-profile UI start" }
        val savedProfile = if (comparing || transport == null || transport == selected!!.transport) selected else {
            repository.profiles.value.firstOrNull {
                it.accountId == selected!!.accountId && it.address == selected.address && it.transport == transport
            }
        }
        assertNotNull("No matching saved transport profile exists on the selected edge", savedProfile)
        val tuning = args.getString("xhttpTuning") ?: "saved"
        require(tuning == "saved" || !uiStart) { "UI startup must use the unchanged saved profile" }
        val savedSource = VlessUriParser.parse(savedProfile!!.rawUri).getOrThrow()
        val parsedProfile = if (comparing) {
            require(tuning == "saved") { "A transport comparison must preserve the saved XHTTP tuning" }
            sameEdgeProfile(savedSource, args, requireNotNull(transport))
        } else savedSource
        val expectedCodespace = standbyControl?.codespaceName ?: args.getString("expectedCodespace")
        if (standbyControl != null) {
            require(!uiStart && args.getString("liveStandby") == "true" &&
                args.getString("expectedStandby") == standbyControl.codespaceName &&
                standbyControl.accountId == VpnEnginePreferences(context.secureStore).getStandbyAccountId())
        } else if (expectedCodespace != null) {
            assertExpectedDirectWake(context, expectedCodespace, savedProfile.accountId, parsedProfile)
        }
        val factors = Regex("ablate-(60000|1000000)-(10|30)-(0|20)").matchEntire(tuning)
        val profile = when {
            tuning == "saved" -> standbyControl?.profile ?: parsedProfile
            tuning == "core-default" -> SyntheticProfileVariants.withoutXhttpExtra(parsedProfile)
            factors != null -> SyntheticProfileVariants.controlledXhttp(parsedProfile,
                factors.groupValues[1].toInt(), factors.groupValues[2].toInt(), factors.groupValues[3].toInt())
            else -> error("Unknown controlled XHTTP tuning variant")
        }
        fun assertControlledRuntimeIdentity() {
            if (tuning == "saved" && !comparing) return
            val service = requireNotNull(SocketProtector.vpnService)
            val actual = G2RayVpnService::class.java.getDeclaredField("activeProfile")
                .apply { isAccessible = true }.get(service)
            assertTrue("Controlled comparison changed route or tuning during recovery", actual == profile)
            if (comparing) {
                val routes = G2RayVpnService::class.java.getDeclaredMethod("liveRouteProfilesFor", G2RayProfile::class.java)
                    .apply { isAccessible = true }.invoke(service, profile) as List<*>
                assertTrue("Multiple or changed edge candidates would invalidate this comparison",
                    routes == listOf(profile))
                report("event=same_edge_runtime verified=true transport=${profile.transport} single_candidate=true")
            }
            val extraHash = profile.xhttpExtraJson?.let {
                java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
                    .joinToString("") { byte -> "%02x".format(byte) }
            } ?: "absent"
            report("event=controlled_runtime_identity matched=true extra_sha256=$extraHash")
        }
        report("event=profile_variant xhttp_tuning=$tuning " +
            "extra_present=${profile.xhttpExtraJson != null} saved_profile_unchanged=true")
        assertTrue("UI startup uses the selected profile, not a transport override",
            !uiStart || transport == null || transport == selected!!.transport)
        val settings = VpnEnginePreferences(context.secureStore).readSettings()
        val mode = if (uiStart) settings.mode else {
            engineFromTestArgument(args.getString("engine"))
        }
        report("event=startup_settings fast_dns=${settings.fastDnsEnabled} ipv4_only=${settings.ipv4OnlyEnabled} " +
            "dpi_compatibility=${settings.dpiCompatibilityEnabled} seamless_failover=${settings.seamlessFailoverEnabled}")
        val idleSeconds = (args.getString("idleSeconds")?.toLongOrNull() ?: 60L).coerceIn(60L, 600L)
        val resumeVpnActivity = args.getString("resumeVpnActivity") != "false"
        val smallProbesOnly = args.getString("smallProbesOnly") == "true"
        require(!startupOnly || smallProbesOnly) { "Startup timing tests require -e smallProbesOnly true" }
        require(!transferOnly || !smallProbesOnly) { "Transfer tests cannot run with smallProbesOnly=true" }
        require(!videoOnly || smallProbesOnly) { "Video tests require smallProbesOnly=true to reserve their budget" }
        val downloadBytes = if (transferOnly) BOUNDED_DOWNLOAD_BYTES else DOWNLOAD_BYTES
        val uploadBytes = if (transferOnly) BOUNDED_UPLOAD_BYTES else UPLOAD_BYTES
        val screenOff = args.getString("screenOff") == "true"
        require(!screenOff || !resumeVpnActivity) {
            "Controlled screen-off tests require -e resumeVpnActivity false"
        }
        val client = OkHttpClient.Builder()
            // No SOCKS proxy, socket protection, or underlying-network binding:
            // these requests must traverse Android's default full-device VPN.
            .proxy(Proxy.NO_PROXY)
            .strictSyntheticRequests()
            .connectionPool(ConnectionPool(5, 10, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .eventListenerFactory { call ->
                call.request().tag(VpnProbeTimingTrace::class.java)
                    ?.listenerFor(call.request().url.host) ?: EventListener.NONE
            }
            .build()

        var scenario = ActivityScenario.launch(MainActivity::class.java)
        var startRequested = false
        var uiViewModel: G2RayViewModel? = null
        val watchStartedAt = AtomicLong(Long.MAX_VALUE)
        val idleWakeAttempts = AtomicInteger()
        val firstIdleStart = CompletableDeferred<Long>()
        val lifecycleTrace = launch(Dispatchers.Default) {
            VpnStateRepository.state
                .map { Triple(it.tunnelState, it.tunnelVerified, it.activeVpnEngine) to startupPhase(it.message) }
                .distinctUntilChanged()
                .collect { (stateInfo, phase) ->
                    val (state, verified, engine) = stateInfo
                    val now = SystemClock.elapsedRealtime()
                    if (naturalIdleWake && now >= watchStartedAt.get() && phase == "direct_start") {
                        idleWakeAttempts.incrementAndGet()
                        firstIdleStart.complete(now)
                    }
                    report("event=tunnel_state state=$state verified=$verified engine=$engine " +
                        "phase=$phase elapsed_ms=$now")
                }
        }
        try {
            val startedAt = SystemClock.elapsedRealtime()
            scenario.onActivity { activity ->
                if (uiStart) {
                    uiViewModel = ViewModelProvider(activity)[G2RayViewModel::class.java]
                    uiViewModel!!.startVpn(activity)
                } else {
                    ContextCompat.startForegroundService(activity, Intent(activity, G2RayVpnService::class.java).apply {
                        action = G2RayVpnService.ACTION_START
                        putExtra(G2RayVpnService.EXTRA_DIAGNOSTIC_SESSION, true)
                        putExtra(G2RayVpnService.EXTRA_SINGLE_EDGE, comparing)
                        putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, profile.rawUri)
                        putExtra(G2RayVpnService.EXTRA_ACCOUNT_ID, standbyControl?.accountId ?: selection.accountId)
                        putExtra(G2RayVpnService.EXTRA_VPN_ENGINE_MODE, mode.storageValue)
                    })
                }
                startRequested = true
            }
            val connected = withTimeout(180_000L) {
                VpnStateRepository.state.first {
                    (it.tunnelState == TunnelState.Connected && it.tunnelVerified) ||
                        it.tunnelState in setOf(TunnelState.Error, TunnelState.Blocked)
                }
            }
            assertEquals("Tunnel failed to verify: ${connected.message}", TunnelState.Connected, connected.tunnelState)
            if (comparing) assertControlledRuntimeIdentity()
            if (expectedCodespace != null) {
                val service = requireNotNull(SocketProtector.vpnService)
                val actualProfile = G2RayVpnService::class.java.getDeclaredField("activeProfile")
                    .apply { isAccessible = true }.get(service) as? G2RayProfile
                assertTrue("The verified route did not belong to the expected Codespace",
                    actualProfile != null && CodespaceProfileIdentity.matches(actualProfile, expectedCodespace))
                report("event=expected_runtime_origin matched=true")
            }
            val actualEngine = requireNotNull(connected.activeVpnEngine) { "Verified VPN has no active engine" }
            if (mode != VpnEngineMode.Auto) {
                val requestedEngine = if (mode == VpnEngineMode.XrayNative) ActiveVpnEngine.XrayNative else ActiveVpnEngine.Hev
                assertEquals("The requested engine was not exercised", requestedEngine, actualEngine)
            }
            report("engine=${mode.storageValue} transport=${profile.transport} ui_start=$uiStart " +
                "actual_engine=$actualEngine verified_start_ms=${SystemClock.elapsedRealtime() - startedAt}")

            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            assertTrue(
                "Default network is not the VPN",
                connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            )
            assertResponsiveQuorum(probeHttpsQuorum(client, "initial"), "initial")
            if (smallProbesOnly) {
                report("transfer_sample_skipped=true small_probes_only=true")
            } else {
                transferSample(client, downloadBytes, uploadBytes)
            }
            if (actualEngine == ActiveVpnEngine.Hev) {
                val minimumRxBytes = if (smallProbesOnly) 1L else downloadBytes.toLong()
                val counters = withTimeout(15_000L) {
                    VpnStateRepository.state.first {
                        it.tunnelTrafficSource == TunnelTrafficSource.HevTun && it.totalRxBytes >= minimumRxBytes
                    }
                }
                assertTrue("Real TUN upload counters did not advance", counters.totalTxBytes > 0L)
                report("hev_tun_rx_bytes=${counters.totalRxBytes} hev_tun_tx_bytes=${counters.totalTxBytes}")
            } else {
                val nativeSource = VpnStateRepository.state.value.tunnelTrafficSource
                assertTrue("Native mode must not display HEV counters",
                    nativeSource in setOf(TunnelTrafficSource.NativeUid, TunnelTrafficSource.Unavailable))
                if (nativeSource == TunnelTrafficSource.NativeUid) {
                    val counters = withTimeout(15_000L) {
                        VpnStateRepository.state.first { it.totalRxBytes > 0L && it.totalTxBytes > 0L }
                    }
                    report("native_uid_rx_bytes=${counters.totalRxBytes} native_uid_tx_bytes=${counters.totalTxBytes} approximate=true")
                } else report("native_uid_counters_unavailable=true")
            }

            if (startupOnly) {
                report("startup_only_acceptance=true")
                return@runBlocking
            }
            if (transferOnly) {
                assertResponsiveQuorum(probeHttpsQuorum(client, "after_transfer"), "after_transfer")
                report("bounded_transfer_acceptance=true payload_budget_bytes=${downloadBytes + uploadBytes}")
                return@runBlocking
            }
            if (videoOnly) {
                playBoundedYoutubeSample(context)
                assertResponsiveQuorum(probeHttpsQuorum(client, "after_video"), "after_video")
                if (comparing) assertControlledRuntimeIdentity()
                return@runBlocking
            }
            if (controlPlaneCheck) {
                verifyActiveControlPlane(context)
                return@runBlocking
            }
            if (acceptanceCheck != null) {
                assertControlledRuntimeIdentity()
                acceptanceCheck(context, client)
                assertControlledRuntimeIdentity()
                return@runBlocking
            }
            if (coreFailureCycles > 0) {
                repeatCoreFailureRecovery(client, coreFailureCycles)
                return@runBlocking
            }

            scenario.moveToState(Lifecycle.State.CREATED)
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (screenOff) {
                ParcelFileDescriptor.AutoCloseInputStream(
                    InstrumentationRegistry.getInstrumentation().uiAutomation
                        .executeShellCommand("input keyevent KEYCODE_SLEEP")
                ).use { output ->
                    while (output.read() != -1) { /* Drain the completed shell command. */ }
                }
                withTimeout(5_000L) {
                    while (power.isInteractive) delay(50L)
                }
            }
            val idleStartedAt = SystemClock.elapsedRealtime()
            if (naturalIdleWake) {
                watchStartedAt.set(idleStartedAt)
                report("event=natural_idle_watch wait_seconds=$idleSeconds device_interactive=${power.isInteractive}")
                // Observe a start and then independently allow time for the route
                // to come back. Neither the test nor an activity resume wakes it.
                val wakeStartedAt = withTimeout(idleSeconds * 1_000L) { firstIdleStart.await() }
                withTimeout(NATURAL_IDLE_RECONNECT_LIMIT_MS) {
                    VpnStateRepository.state.first { it.tunnelState == TunnelState.Connected && it.tunnelVerified }
                }
                val verifiedMs = SystemClock.elapsedRealtime() - wakeStartedAt
                assertTrue("Recovery left the Android VPN",
                    connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                client.connectionPool.evictAll()
                assertResponsiveQuorum(probeHttpsQuorum(client, "after_natural_idle_shutdown"), "after_natural_idle_shutdown")
                assertEquals("Expected one logical direct Start during the idle shutdown", 1, idleWakeAttempts.get())
                report("event=natural_idle_recovery_verified start_phases=1 verified_after_start_ms=$verifiedMs")
                return@runBlocking
            }
            report("background_idle_seconds=$idleSeconds device_interactive=${power.isInteractive} " +
                "controlled_screen_off=$screenOff")
            waitForBackgroundIdle(idleSeconds * 1_000L, power.takeIf { screenOff })
            val afterIdle = VpnStateRepository.state.value
            assertEquals("Service lost the VPN during background idle", TunnelState.Connected, afterIdle.tunnelState)
            // Reopen through Android's normal activity launch path. Trying to
            // force a stopped test activity to RESUMED after screen-off can
            // fail in the harness without demonstrating any VPN failure.
            if (resumeVpnActivity) {
                scenario.close()
                scenario = ActivityScenario.launch(MainActivity::class.java)
            }
            assertTrue(
                "Default network left the VPN after idle or activity recreation",
                connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            )
            report("idle_finished_device_interactive=${power.isInteractive} " +
                "resumed_vpn_activity=$resumeVpnActivity " +
                "actual_idle_gap_ms=${SystemClock.elapsedRealtime() - idleStartedAt}")
            val retainedResponsive = probeHttpsQuorum(client, "idle_resume_retained_pool")
            client.connectionPool.evictAll()
            val freshResponsive = probeHttpsQuorum(client, "idle_resume_fresh_socket")
            assertResponsiveQuorum(retainedResponsive, "idle_resume_retained_pool")
            assertResponsiveQuorum(freshResponsive, "idle_resume_fresh_socket")
            report("idle_resume_success=true")
        } finally {
            try {
                if (startRequested) {
                    // Cleanup must not depend on restoring a foreground UI.
                    if (uiViewModel != null) {
                        InstrumentationRegistry.getInstrumentation().runOnMainSync {
                            uiViewModel!!.stopVpn(context)
                        }
                    } else {
                        context.startService(Intent(context, G2RayVpnService::class.java).apply {
                            action = G2RayVpnService.ACTION_STOP
                        })
                    }
                    withTimeout(15_000L) {
                        VpnStateRepository.state.first { it.tunnelState == TunnelState.Disconnected }
                    }
                }
            } finally {
                try {
                    scenario.close()
                } finally {
                    lifecycleTrace.cancelAndJoin()
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                    traceIdentity.releaseConnections()
                    val mobileRxAfter = TrafficStats.getMobileRxBytes()
                    val mobileTxAfter = TrafficStats.getMobileTxBytes()
                    if (mobileRxBefore >= 0L && mobileTxBefore >= 0L &&
                        mobileRxAfter >= mobileRxBefore && mobileTxAfter >= mobileTxBefore) {
                        report("event=mobile_budget_delta rx_bytes=${mobileRxAfter - mobileRxBefore} " +
                            "tx_bytes=${mobileTxAfter - mobileTxBefore} includes_other_apps=true")
                    } else {
                        report("event=mobile_budget_delta unavailable=true")
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun verifyActiveControlPlane(context: G2RayApplication) {
        val service = SocketProtector.vpnService ?: error("The test VPN service is not active")
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val physical = connectivity.allNetworks.firstOrNull {
            val capabilities = connectivity.getNetworkCapabilities(it)
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } ?: error("No physical network is available")
        Socket().use { socket ->
            report("event=socket_descriptor_probe protect_before_materialization=" +
                runCatching { service.protect(socket) }.getOrDefault(false))
        }
        Socket().use { socket ->
            physical.bindSocket(socket)
            report("event=socket_descriptor_probe protect_after_network_bind=${service.protect(socket)}")
        }
        Socket().use { socket ->
            assertTrue("The production recovery socket was rejected before connect",
                SocketProtector.protectControlPlane(socket))
            assertTrue("Protection unexpectedly connected the recovery socket", !socket.isConnected)
        }
        val coordinator = CodespaceWakeCoordinator(
            WorkerRouteCoordinator(WorkerNetwork.createApiService(
                loggingEnabled = false,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            )),
            GitHubCodespaceCoordinator(GitHubNetwork.createApiService(
                loggingEnabled = false,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            ))
        )
        val startedAt = SystemClock.elapsedRealtime()
        val outcome = coordinator.ensureReady(selectedWakeRequest(context), maxWaitMs = 30_000L)
        report("event=active_control_plane outcome=${outcome.javaClass.simpleName} " +
            "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        assertTrue("Recovery could not contact its backend while the VPN was active",
            outcome is CodespaceWakeOutcome.Ready)
    }

    private suspend fun repeatCoreFailureRecovery(client: OkHttpClient, cycles: Int) =
        kotlinx.coroutines.coroutineScope {
            repeat(cycles) { index ->
                val cycle = index + 1
                val startedAt = SystemClock.elapsedRealtime()
                // Stop the actual native core, not the service or user intent.
                // A second recovery demonstrates that health monitoring survives
                // the first, while the HTTPS checks prove a working data path.
                val disconnected = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(60_000L) {
                        VpnStateRepository.state.first {
                            it.tunnelState != TunnelState.Connected || !it.tunnelVerified
                        }
                    }
                }
                val bridge = ReflectionXrayBridge()
                assertTrue("Could not inject core failure $cycle", bridge.stop().success)
                assertTrue("Native core did not stop for failure $cycle", !bridge.getState())
                report("event=core_failure_injected cycle=$cycle")
                disconnected.await()
                val reconnected = withTimeout(180_000L) {
                    VpnStateRepository.state.first {
                        (it.tunnelState == TunnelState.Connected && it.tunnelVerified) ||
                            it.tunnelState in setOf(TunnelState.Error, TunnelState.Blocked)
                    }
                }
                assertEquals("Core failure $cycle did not recover: ${reconnected.message}",
                    TunnelState.Connected, reconnected.tunnelState)
                client.connectionPool.evictAll()
                assertResponsiveQuorum(probeHttpsQuorum(client, "core_recovery_$cycle"), "core_recovery_$cycle")
                report("event=core_recovery_verified cycle=$cycle " +
                    "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
            }
        }

    @Suppress("DEPRECATION")
    private suspend fun verifyMobileDataOutage(context: Context, client: OkHttpClient) =
        kotlinx.coroutines.coroutineScope {
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            fun physicalInternet() = connectivity.allNetworks.mapNotNull { network ->
                connectivity.getNetworkCapabilities(network)?.takeIf {
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                }
            }
            val physical = physicalInternet()
            assertTrue("This test requires LTE only, with no second Internet network",
                physical.isNotEmpty() && physical.all { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) })
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand(command)
            ).bufferedReader().use { it.readText() }
            assertEquals("Refuse to change a radio that was not originally enabled",
                "1", shell("settings get global mobile_data").trim())
            assertResponsiveQuorum(probeHttpsQuorum(client, "pre_outage_pool"), "pre_outage_pool")
            val startedAt = SystemClock.elapsedRealtime()
            // Keep restoration in the on-device script and the non-cancellable cleanup.
            val radioCycle = async(Dispatchers.IO) {
                executeOnDeviceScript("svc data disable\nsleep 8\nsvc data enable")
            }
            try {
                withTimeout(20_000L) {
                    while (physicalInternet().isNotEmpty()) delay(100L)
                }
                report("event=physical_network_lost elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
                val unverified = withTimeout(8_000L) {
                    VpnStateRepository.state.first { !it.tunnelVerified }
                }
                assertTrue("Network loss discarded the user's connected intent",
                    unverified.tunnelState !in setOf(TunnelState.Disconnected, TunnelState.Disabled, TunnelState.Error))
                radioCycle.await()
                withTimeout(30_000L) {
                    while (physicalInternet().isEmpty()) delay(100L)
                }
                val restoredAt = SystemClock.elapsedRealtime()
                report("event=physical_network_returned clock_ms=$restoredAt " +
                    "elapsed_ms=${restoredAt - startedAt}")
                val recovered = withTimeout(90_000L) {
                    VpnStateRepository.state.first {
                        (it.tunnelState == TunnelState.Connected && it.tunnelVerified) ||
                            it.tunnelState in setOf(TunnelState.Error, TunnelState.Blocked)
                    }
                }
                assertEquals("VPN did not recover automatically after the LTE outage: ${recovered.message}",
                    TunnelState.Connected, recovered.tunnelState)
                report("event=physical_network_tunnel_verified " +
                    "after_network_return_ms=${SystemClock.elapsedRealtime() - restoredAt}")
                // Keep the pre-outage client and its pool for the first requests.
                // OkHttp can still reconnect individual sockets; see the timing trace.
                var firstRetainedResponseMs: Long? = null
                val retained = probeHttpsQuorum(client, "physical_network_retained_pool") { _, finished ->
                    if (firstRetainedResponseMs == null) firstRetainedResponseMs = finished - restoredAt
                }
                report("event=physical_network_retained_pool " +
                    "first_responsive_after_return_ms=$firstRetainedResponseMs responsive=$retained")
                client.connectionPool.evictAll()
                val fresh = probeHttpsQuorum(client, "physical_network_recovery")
                assertResponsiveQuorum(retained, "physical_network_retained_pool")
                assertResponsiveQuorum(fresh, "physical_network_recovery")
                report("event=physical_network_recovery_verified outage_command_ms=8000 " +
                    "after_network_return_ms=${SystemClock.elapsedRealtime() - restoredAt} " +
                    "total_ms=${SystemClock.elapsedRealtime() - startedAt}")
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    shell("svc data enable")
                    assertEquals("The test did not restore mobile data",
                        "1", shell("settings get global mobile_data").trim())
                }
            }
        }

    private fun executeOnDeviceScript(script: String): String {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "Bidirectional shell commands require Android 12 or newer"
        }
        val descriptors = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("sh")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptors[0]).use { output ->
            ParcelFileDescriptor.AutoCloseOutputStream(descriptors[1]).use { input ->
                input.write((script + "\n").toByteArray(Charsets.UTF_8))
            }
            output.bufferedReader().readText()
        }
    }

    private data class RequestInterval(val startedMs: Long, val finishedMs: Long) {
        fun containsComplete(probe: RequestInterval): Boolean =
            finishedMs > startedMs && probe.finishedMs > probe.startedMs &&
                probe.startedMs >= startedMs && probe.finishedMs <= finishedMs
    }

    @Test
    fun loadedOverlapRequiresACompleteProbeInsideAnActualTransferRequest() {
        val transfer = RequestInterval(100L, 200L)
        assertTrue(transfer.containsComplete(RequestInterval(110L, 190L)))
        assertTrue(transfer.containsComplete(RequestInterval(100L, 200L)))
        assertFalse(transfer.containsComplete(RequestInterval(50L, 90L)))
        assertFalse(transfer.containsComplete(RequestInterval(210L, 250L)))
        assertFalse(transfer.containsComplete(RequestInterval(90L, 110L)))
        assertFalse(transfer.containsComplete(RequestInterval(190L, 210L)))
        assertFalse(transfer.containsComplete(RequestInterval(150L, 150L)))
        assertFalse(RequestInterval(100L, 100L).containsComplete(RequestInterval(100L, 100L)))
    }

    private suspend fun verifyLoadedTransfers(client: OkHttpClient, chunks: Int = LOADED_TRANSFER_CHUNKS) =
        kotlinx.coroutines.coroutineScope {
            val startedAt = SystemClock.elapsedRealtime()
            val transferStarted = CompletableDeferred<Unit>()
            val transfers = Collections.synchronizedList(mutableListOf<RequestInterval>())
            val responsiveProbes = mutableListOf<RequestInterval>()
            val workload = async(Dispatchers.IO) {
                transferStarted.complete(Unit)
                repeat(chunks) { index ->
                    coroutineContext.ensureActive()
                    report("event=loaded_transfer_chunk chunk=${index + 1}")
                    transferSample(client, BOUNDED_DOWNLOAD_BYTES, BOUNDED_UPLOAD_BYTES) { start, end ->
                        transfers.add(RequestInterval(start, end))
                    }
                }
            }
            transferStarted.await()
            var quorumChecks = 0
            while (!workload.isCompleted) {
                val phase = "during_transfer_${quorumChecks + 1}"
                withContext(Dispatchers.IO) {
                    assertResponsiveQuorum(probeHttpsQuorum(client, phase) { start, end ->
                        responsiveProbes.add(RequestInterval(start, end))
                    }, phase)
                }
                quorumChecks++
                delay(250L)
            }
            workload.await()
            // A scheduled coroutine (or an unfinished quorum) does not prove overlap.
            // Require a complete usable, responsive request inside a completed bulk
            // request's lifetime. This proves request concurrency, not link saturation.
            val completedTransfers = synchronized(transfers) { transfers.toList() }
            val overlappedProbes = responsiveProbes.count { probe ->
                completedTransfers.any { it.containsComplete(probe) }
            }
            assertTrue("No complete responsive HTTPS probe occurred inside a bulk request", overlappedProbes > 0)
            report("event=loaded_transfer_acceptance checks=$quorumChecks overlapped_probes=$overlappedProbes " +
                "chunks=$chunks " +
                "payload_bytes=${chunks.toLong() * (BOUNDED_DOWNLOAD_BYTES + BOUNDED_UPLOAD_BYTES)} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        }

    private suspend fun waitForBackgroundIdle(durationMs: Long, screenOffPower: PowerManager? = null) {
        // Coroutine timer delays exclude deep sleep on Android. Measure idle
        // with elapsedRealtime so screen-off time counts without a wake lock.
        val deadline = SystemClock.elapsedRealtime() + durationMs
        while (true) {
            assertTrue("Screen woke during the controlled screen-off interval", screenOffPower?.isInteractive != true)
            val remainingMs = deadline - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) return
            delay(minOf(remainingMs, 1_000L))
        }
    }

    private fun probeHttpsQuorum(
        client: OkHttpClient,
        phase: String,
        onResponsiveRequest: (Long, Long) -> Unit = { _, _ -> }
    ): Int {
        val endpoints = listOf(
            "https://www.gstatic.com/generate_204" to 204,
            "https://cp.cloudflare.com/generate_204" to 204,
            "https://example.com/" to 200
        )
        var responsive = 0
        for ((url, status) in endpoints) {
            val started = SystemClock.elapsedRealtime()
            val requestId = traceIdentity.nextRequestId()
            val trace = VpnProbeTimingTrace(SystemClock::elapsedRealtime, traceIdentity, requestId)
            try {
                client.newCall(Request.Builder().url(url).header("Cache-Control", "no-store")
                    .tag(VpnProbeTimingTrace::class.java, trace).build())
                    .execute().use { response ->
                        val body = response.body?.string().orEmpty()
                        val valid = response.code == status && (status == 204 || body.contains("Example Domain"))
                        val finished = SystemClock.elapsedRealtime()
                        val elapsedMs = finished - started
                        val fast = valid && elapsedMs <= RESPONSIVE_ENDPOINT_LIMIT_MS
                        if (fast) {
                            responsive++
                            onResponsiveRequest(started, finished)
                        }
                        report("phase=$phase ${correlation(requestId)} endpoint=${url.substringAfter("https://").substringBefore('/')} " +
                            "http=${response.code} usable=$valid responsive=$fast elapsed_ms=$elapsedMs " +
                            "request_start_ms=$started request_end_ms=$finished")
                    }
            } catch (error: Exception) {
                val finished = SystemClock.elapsedRealtime()
                report("phase=$phase ${correlation(requestId)} endpoint=${url.substringAfter("https://").substringBefore('/')} " +
                    "error=${error.javaClass.simpleName} elapsed_ms=${finished - started} " +
                    "request_start_ms=$started request_end_ms=$finished")
            } finally {
                trace.summaries().forEach { report("event=http_timing phase=$phase $it") }
            }
        }
        return responsive
    }

    private fun assertResponsiveQuorum(responsive: Int, phase: String) {
        assertTrue(
            "Only $responsive/3 full-VPN HTTPS endpoints completed within " +
                "$RESPONSIVE_ENDPOINT_LIMIT_MS ms during $phase",
            responsive >= 2
        )
    }

    private fun transferSample(
        client: OkHttpClient,
        downloadBytes: Int,
        uploadBytes: Int,
        onCompletedRequest: (Long, Long) -> Unit = { _, _ -> }
    ) {
        // A failed transfer must not silently consume another copy of the budget.
        val transferClient = client.newBuilder().strictSyntheticRequests().build()
        val nonce = SystemClock.elapsedRealtimeNanos()
        val started = SystemClock.elapsedRealtime()
        val downloadId = traceIdentity.nextRequestId()
        recordBulkRequest(SyntheticTransferRecorder.Kind.Download, downloadId) { trace, progress ->
            downloadControl(transferClient, downloadBytes, downloadId, trace, progress)
        }
        val downloadFinished = SystemClock.elapsedRealtime()
        onCompletedRequest(started, downloadFinished)
        report("download_bytes=$downloadBytes ${correlation(downloadId)} elapsed_ms=${downloadFinished - started} " +
            "request_start_ms=$started request_end_ms=$downloadFinished")
        val payload = ByteArray(uploadBytes) { (it and 0xff).toByte() }
        val uploadStarted = SystemClock.elapsedRealtime()
        val uploadId = traceIdentity.nextRequestId()
        recordBulkRequest(SyntheticTransferRecorder.Kind.Upload, uploadId) { trace, progress ->
            transferClient.newCall(Request.Builder()
                .url("https://speed.cloudflare.com/__up?nonce=$nonce")
                .tag(VpnProbeTimingTrace::class.java, trace)
                .post(SyntheticProgressRequestBody(payload.toRequestBody("application/octet-stream".toMediaType()), progress))
                .build()).execute().use { response ->
                    assertTrue("Upload endpoint rejected the transfer: HTTP ${response.code}", response.isSuccessful)
            }
        }
        val uploadFinished = SystemClock.elapsedRealtime()
        onCompletedRequest(uploadStarted, uploadFinished)
        report("upload_bytes=$uploadBytes ${correlation(uploadId)} elapsed_ms=${uploadFinished - uploadStarted} " +
            "request_start_ms=$uploadStarted request_end_ms=$uploadFinished")
    }

    private fun <T> recordBulkRequest(
        kind: SyntheticTransferRecorder.Kind,
        requestId: Long?,
        transfer: (VpnProbeTimingTrace, SyntheticTransferProgress) -> T
    ): T {
        val trace = VpnProbeTimingTrace(SystemClock::elapsedRealtime, traceIdentity, requestId)
        val progress = SyntheticTransferProgress(SystemClock::elapsedRealtime)
        try {
            return SyntheticTransferRecorder(SystemClock::elapsedRealtime, ::report, traceIdentity, requestId)
                .record(kind) { transfer(trace, progress) }
        } finally {
            // No diagnostic I/O in HTTP callbacks, and no reporter failure may
            // replace the original transfer/cancellation exception.
            runCatching {
                report("event=transfer_progress kind=${kind.name.lowercase()} ${correlation(requestId)} ${progress.summary()}")
                trace.summaries().forEach { report("event=http_timing phase=bulk_${kind.name.lowercase()} $it") }
            }
        }
    }

    private fun correlation(requestId: Long?): String =
        "run_id=${traceIdentity.runId} request_id=${requestId ?: "unknown"}"

    private suspend fun verifyTransferControls(
        context: Context, client: OkHttpClient, kind: SyntheticTransferRecorder.Kind
    ) = withContext(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("smallProbesOnly") == "true") { "Controls have their own explicit transfer budget" }
        val direction = kind.name.lowercase()
        val downloading = kind == SyntheticTransferRecorder.Kind.Download
        val samples = (args.getString("${direction}Samples") ?: if (downloading) "2" else "4")
            .toInt().also { require(it in 1..12) }
        val size = (args.getString("${direction}MiB") ?: if (downloading) "8" else "2")
            .toInt().also { require(it in 1..8) } * 1024 * 1024
        val socksFirst = when (args.getString("controlOrder")) {
            null, "tun-first" -> false
            "socks-first" -> true
            else -> error("controlOrder must be tun-first or socks-first")
        }
        val service = requireNotNull(SocketProtector.vpnService)
        val core = G2RayVpnService::class.java.getDeclaredField("core").apply { isAccessible = true }
            .get(service) as XrayCoreManager
        val port = requireNotNull(core.activeSocksPort())
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun requireSameTunnel() {
            check(SocketProtector.vpnService === service && core.activeSocksPort() == port) {
                "Runtime changed during the matched transfer comparison"
            }
            check(connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) { "Full VPN routing was lost" }
        }
        val tun = client.newBuilder().strictSyntheticRequests().apply {
            if (args.getString("controlHttp1") == "true") protocols(listOf(Protocol.HTTP_1_1))
        }.connectionPool(ConnectionPool(5, 10, TimeUnit.MINUTES)).build()
        val socks = tun.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            .connectionPool(ConnectionPool(5, 10, TimeUnit.MINUTES)).build()
        val payload = if (downloading) null else ByteArray(size) { (it and 255).toByte() }
        var failed = 0
        var attempted = 0
        report("event=${direction}_control_budget samples_per_path=$samples ${direction}_bytes_each=$size " +
            "payload_budget_bytes=${2L * samples * size} same_core=true no_direct_egress=true")
        try {
            repeat(samples) { index ->
                val paths = listOf("tun" to tun, "socks" to socks).let {
                    if ((index % 2 == 0) == socksFirst) it.reversed() else it
                }
                for ((path, pathClient) in paths) {
                    coroutineContext.ensureActive()
                    requireSameTunnel()
                    val generation = SocketProtector.underlyingNetworkGeneration()
                    val id = traceIdentity.nextRequestId()
                    attempted++
                    try {
                        recordBulkRequest(kind, id) { trace, progress ->
                            if (downloading) {
                                downloadControl(pathClient, size, id, trace, progress)
                            } else {
                                val nonce = SystemClock.elapsedRealtimeNanos()
                                val request = Request.Builder().tag(VpnProbeTimingTrace::class.java, trace)
                                    .url("https://speed.cloudflare.com/__up?nonce=$nonce")
                                    .header("Cache-Control", "no-store")
                                    .post(SyntheticProgressRequestBody(
                                        requireNotNull(payload).toRequestBody("application/octet-stream".toMediaType()),
                                        progress))
                                pathClient.newCall(request.build()).execute().use { response ->
                                    check(response.code == 200) { "Synthetic upload rejected" }
                                    response.body?.byteStream()?.use { input ->
                                        val buffer = ByteArray(65_537)
                                        var count = 0
                                        while (count < buffer.size) {
                                            val next = input.read(buffer, count, buffer.size - count)
                                            if (next < 0) break
                                            count += next
                                        }
                                        check(count <= 65_536) { "Synthetic upload response exceeded budget" }
                                    }
                                }
                            }
                        }
                        report("event=${direction}_control ${correlation(id)} path=$path attempt=${index + 1} " +
                            "outcome=completed expected_bytes=$size network_generation=$generation")
                    } catch (error: Exception) {
                        coroutineContext.ensureActive()
                        failed++
                        report("event=${direction}_control ${correlation(id)} path=$path attempt=${index + 1} " +
                            "outcome=failed error_type=${error.javaClass.simpleName} expected_bytes=$size " +
                            "network_generation=$generation")
                    }
                    requireSameTunnel()
                    check(generation == SocketProtector.underlyingNetworkGeneration()) {
                        "Physical network changed during a matched transfer; do not attribute it to TUN"
                    }
                }
                val phase = "after_${direction}_pair_${index + 1}"
                assertResponsiveQuorum(probeHttpsQuorum(client, phase), phase)
            }
            report("event=${direction}_control_acceptance attempts=$attempted failed=$failed")
            assertEquals("Matched $direction attempts failed; inspect per-call progress without discarding failures", 0, failed)
        } finally {
            tun.connectionPool.evictAll()
            socks.connectionPool.evictAll()
        }
    }

    private fun downloadControl(
        client: OkHttpClient, size: Int, id: Long?, trace: VpnProbeTimingTrace, progress: SyntheticTransferProgress
    ) {
        val nonce = SystemClock.elapsedRealtimeNanos()
        client.newCall(Request.Builder().tag(VpnProbeTimingTrace::class.java, trace)
            .url("https://speed.cloudflare.com/__down?bytes=$size&nonce=$nonce")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
            .build()).execute().use { response ->
            if (response.code != 200) throw IOException("Synthetic download rejected: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Synthetic download has no body")
            body.byteStream().use { readTransferBody(it, size, progress, id) }
        }
    }

    private fun readTransferBody(
        input: InputStream, expectedBytes: Int,
        progress: SyntheticTransferProgress? = null, requestId: Long? = null
    ): Int {
        require(expectedBytes > 0)
        var total = 0
        val buffer = ByteArray(8 * 1024)
        try {
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, expectedBytes - total + 1))
                if (count == -1) break
                total += count
                progress?.advance(count.toLong())
                if (total > expectedBytes) throw IOException("Download response exceeded the byte budget")
            }
            if (total != expectedBytes) throw IOException("Download response was truncated: $total/$expectedBytes bytes")
            return total
        } finally {
            runCatching { report("event=download_body ${correlation(requestId)} received_bytes=$total expected_bytes=$expectedBytes") }
        }
    }

    private suspend fun playBoundedYoutubeSample(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("Budgeted third-party playback requires Android 10 or newer")
        }
        val args = InstrumentationRegistry.getArguments()
        val limits = videoTestLimits(args)
        val uri = Uri.parse(requireNotNull(args.getString("videoUrl")) { "Pass an explicit public YouTube videoUrl" })
        require(uri.scheme == "https" && uri.host == "www.youtube.com" && uri.path == "/watch" &&
            !uri.getQueryParameter("v").isNullOrBlank()) { "videoUrl must be a public HTTPS YouTube watch URL" }
        val expectedTitle = requireNotNull(args.getString("videoTitle")) { "Pass the public video's expected title" }
        require(expectedTitle.isNotBlank())
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        assertTrue("Unlock the phone before third-party playback", power.isInteractive &&
            !(context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked)
        fun mobileBytes(): Long {
            val rx = TrafficStats.getMobileRxBytes()
            val tx = TrafficStats.getMobileTxBytes()
            check(rx >= 0L && tx >= 0L) { "Mobile counters are unavailable; refuse unbudgeted video" }
            return rx + tx
        }
        val initialBytes = mobileBytes()
        val started = SystemClock.elapsedRealtime()
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity(android.Manifest.permission.MEDIA_CONTENT_CONTROL)
        var controller: android.media.session.MediaController? = null
        var firstPlayingAt: Long? = null
        var initialPosition: Long? = null
        var maximumPosition = 0L
        val playingObservation = PlayingObservation()
        var bufferingTransitions = 0
        var previousState: Int? = null
        var budgetReached = false
        report("event=youtube_limits duration_ms=${limits.durationMs} " +
            "mobile_budget_bytes=${limits.mobileBudgetBytes} required_playing_ms=${limits.requiredPlayingMs}")
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            while (SystemClock.elapsedRealtime() - started < limits.durationMs) {
                val elapsed = SystemClock.elapsedRealtime() - started
                val used = mobileBytes() - initialBytes
                check(used >= 0L) { "Mobile counters reset during video; stop rather than guess the budget" }
                if (used >= limits.mobileBudgetBytes) {
                    budgetReached = true
                    break
                }
                controller = manager.getActiveSessions(null).firstOrNull { it.packageName == "com.google.android.youtube" }
                    ?: controller
                val metadata = controller?.metadata
                val titleMatches = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?.contains(expectedTitle, ignoreCase = true) == true
                val playback = controller?.playbackState
                val state = playback?.state
                val playingLocally = titleMatches && state == PlaybackState.STATE_PLAYING &&
                    controller?.playbackInfo?.playbackType == android.media.session.MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL
                playingObservation.record(elapsed, playingLocally)
                if (playingLocally) {
                    if (firstPlayingAt == null) {
                        firstPlayingAt = elapsed
                        initialPosition = playback?.position
                        report("event=youtube_first_play elapsed_ms=$elapsed")
                    }
                    maximumPosition = maxOf(maximumPosition, playback?.position ?: 0L)
                }
                if (firstPlayingAt != null && state == PlaybackState.STATE_BUFFERING && previousState != state) {
                    bufferingTransitions++
                }
                if (state != previousState) report("event=youtube_state state=$state title_matches=$titleMatches elapsed_ms=$elapsed")
                previousState = state
                delay(100L)
            }
        } finally {
            try {
                controller?.transportControls?.pause()
                // Stop only the explicitly launched video app, so it cannot
                // continue prefetching after the test or its budget guard ends.
                ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(
                    "am force-stop --user current com.google.android.youtube"
                )).use { output -> while (output.read() != -1) { /* Drain shell completion. */ } }
            } finally {
                automation.dropShellPermissionIdentity()
            }
            val usedBytes = runCatching { mobileBytes() - initialBytes }.getOrNull()
            report("event=youtube_sample elapsed_ms=${SystemClock.elapsedRealtime() - started} " +
                "mobile_bytes=$usedBytes budget_reached=$budgetReached " +
                "reported_position_delta_ms=${maximumPosition - (initialPosition ?: maximumPosition)} " +
                "observed_playing_ms=${playingObservation.observedMs} " +
                "buffering_transitions=$bufferingTransitions")
        }
        assertNotNull("The requested video never reported active playback", firstPlayingAt)
        assertTrue("The requested video did not report local Playing state for ${limits.requiredPlayingMs} observed ms",
            playingObservation.observedMs >= limits.requiredPlayingMs)
        assertTrue("YouTube reported rebuffering during the bounded sample", bufferingTransitions == 0)
        report("bounded_youtube_acceptance=true")
    }

    private data class VideoTestLimits(
        val durationMs: Long,
        val mobileBudgetBytes: Long,
        val requiredPlayingMs: Long
    )

    private fun videoTestLimits(args: Bundle): VideoTestLimits {
        fun argument(name: String, default: Long, allowed: LongRange): Long {
            val value = args.getString(name)?.let {
                requireNotNull(it.toLongOrNull()) { "$name must be an integer" }
            } ?: default
            require(value in allowed) { "$name must be in $allowed" }
            return value
        }
        val durationSeconds = argument("videoDurationSeconds", 60L, 60L..600L)
        val budgetMiB = argument("videoBudgetMiB", 12L, 12L..2_048L)
        // Preserve the limited-data check; extended runs require all but 30 s playing.
        val requiredSeconds = if (durationSeconds == 60L) 15L else durationSeconds - 30L
        return VideoTestLimits(durationSeconds * 1_000L, budgetMiB * 1024 * 1024, requiredSeconds * 1_000L)
    }

    private class PlayingObservation {
        var observedMs = 0L
            private set
        private var previousPlayingAt: Long? = null

        fun record(elapsedMs: Long, playing: Boolean) {
            // A MediaSession position is an update-time snapshot, not a frame
            // counter. Count only adjacent observations of local Playing state.
            val gap = previousPlayingAt?.let { elapsedMs - it }
            if (playing && gap != null && gap in 1L..1_500L) observedMs += gap
            previousPlayingAt = elapsedMs.takeIf { playing }
        }
    }

    private fun report(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "\nLIVE_VPN $message\n")
        })
    }

    private fun startupPhase(message: String): String = when {
        message.startsWith("Contacting Codespace Worker") -> "worker_contact"
        message.startsWith("Worker is unreachable") -> "direct_fallback"
        message.startsWith("Codespace route is settling") -> "route_settling"
        message.startsWith("Checking Codespace route") -> "route_check"
        message.startsWith("The route failed near the estimated Codespace idle timeout") -> "idle_wake_priority"
        message.startsWith("Checking Codespace state with GitHub") -> "direct_check"
        message.startsWith("Starting Codespace through GitHub") -> "direct_start"
        message.startsWith("Waiting for GitHub") -> "direct_settling"
        message.startsWith("Codespace is available; verifying") -> "direct_route_verification"
        message.startsWith("No underlying network") -> "network_wait"
        message.contains("Retrying automatically") -> "retry_backoff"
        message.contains("Recovering...") -> "initial_route_failure"
        message.startsWith("Checking config route") -> "initial_route_check"
        message.startsWith("The Android packet path stalled") -> "packet_engine_repair"
        else -> "other"
    }

    private companion object {
        const val DOWNLOAD_BYTES = 2 * 1024 * 1024
        const val UPLOAD_BYTES = 64 * 1024
        const val BOUNDED_DOWNLOAD_BYTES = 8 * 1024 * 1024
        const val BOUNDED_UPLOAD_BYTES = 2 * 1024 * 1024
        const val LOADED_TRANSFER_CHUNKS = 12
        const val NATURAL_IDLE_RECONNECT_LIMIT_MS = 75_000L
        // A generous regression ceiling, not a promise of instant browsing.
        const val RESPONSIVE_ENDPOINT_LIMIT_MS = 6_000L
    }
}
