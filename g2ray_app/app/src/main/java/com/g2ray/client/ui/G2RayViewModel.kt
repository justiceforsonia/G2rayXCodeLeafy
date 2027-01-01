package com.g2ray.client.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.g2ray.client.BuildConfig
import com.g2ray.client.G2RayApplication
import com.g2ray.client.data.ProfileDelayUpdate
import com.g2ray.client.model.*
import com.g2ray.client.network.CodespaceWakeCoordinator
import com.g2ray.client.network.CodespaceWakeOutcome
import com.g2ray.client.network.CodespaceWakePhase
import com.g2ray.client.network.CodespaceWakeRequest
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.data.DirectTransfer
import com.g2ray.client.data.PortableSetup
import com.g2ray.client.data.TransferOutcome
import com.g2ray.client.data.TransferService
import com.g2ray.client.network.GitHubNetwork
import com.g2ray.client.update.CodespaceUpdateService
import com.g2ray.client.update.UpdateTarget
import com.g2ray.client.network.DiscoveredRouteCandidate
import com.g2ray.client.network.EdgeDistance
import com.g2ray.client.network.WarmDelay
import com.g2ray.client.network.RouteCandidateDiscovery
import com.g2ray.client.network.RouteEndpoint
import com.g2ray.client.network.RouteMeasurementContext
import com.g2ray.client.network.WakeBackendSelector
import com.g2ray.client.network.WakeControlBackend
import com.g2ray.client.network.WorkerNetwork
import com.g2ray.client.network.WorkerRouteCoordinator
import com.g2ray.client.network.WorkerRouteEndpoint
import com.g2ray.client.network.WorkerUrlNormalizer
import com.g2ray.client.network.WorkerWakeResponse
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.vpn.DOWNLOAD_FAILURE_COOLDOWN_MS
import com.g2ray.client.vpn.G2RayVpnService
import com.g2ray.client.vpn.SocksRoutePerformanceProbe
import com.g2ray.client.vpn.hasRecentFailedDownload
import com.g2ray.client.vpn.SocketProtector
import com.g2ray.client.vpn.RoutePerformanceSummary
import com.g2ray.client.vpn.VpnEnginePreferences
import com.g2ray.client.vpn.standbyProfileFor
import com.g2ray.client.vpn.VpnSettingsSnapshot
import com.g2ray.client.vpn.XrayDelaySummary
import com.g2ray.client.vpn.XrayCoreManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ProfileDelayState(
    val testing: Boolean = false,
    val delayMs: Long? = null,
    val p95Ms: Long? = null,
    val jitterMs: Long? = null,
    val successfulSamples: Int = 0,
    val sampleCount: Int = 0,
    val error: String? = null,
    val testedAt: Long? = null,
    val networkKey: String? = null
)

private fun failedDelaySummary(message: String): XrayDelaySummary {
    return XrayDelaySummary(
        success = false,
        medianMs = null,
        p95Ms = null,
        jitterMs = null,
        successfulSamples = 0,
        totalSamples = 0,
        error = message.ifBlank { "Delay test failed" }
    )
}

internal data class RouteOptimizationProbe(
    val stored: StoredG2RayProfile?,
    val profile: G2RayProfile,
    val generated: Boolean
)

class G2RayViewModel internal constructor(
    application: Application,
    private val routeProbeManagerFactory: (manualTransfer: Boolean) -> XrayCoreManager,
    private val vpnEnginePreferences: VpnEnginePreferences,
    private val measureWarmDelays: suspend (List<G2RayProfile>) -> Map<String, Long> = { emptyMap() },
    private val measureEdgeDistances: suspend (List<G2RayProfile>) -> Map<String, Long> = { emptyMap() }
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application,
        { manual -> XrayCoreManager(SocksRoutePerformanceProbe.forOptimization(manual)) },
        VpnEnginePreferences((application as G2RayApplication).secureStore),
        { WarmDelay.measure(it) },
        { EdgeDistance.measure(it) }
    )

    val repository = (application as G2RayApplication).accountRepository
    private val _preferenceLoadError = MutableStateFlow<String?>(null)
    private val initialSettings = try {
        vpnEnginePreferences.readSettings()
    } catch (e: Exception) {
        _preferenceLoadError.value = preferenceReadError(e)
        // Presentation defaults only; unreadable settings block startup and
        // probes until a complete read succeeds. Never persist these defaults.
        VpnSettingsSnapshot()
    }
    private val measurementContext = (application as G2RayApplication).routeMeasurementContext
    val measurementNetworkKey = measurementContext.changes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val accounts: StateFlow<List<G2RayAccount>> = repository.accounts
    val apiKeys: StateFlow<List<G2RayApiKey>> = repository.apiKeys
    val profiles: StateFlow<List<StoredG2RayProfile>> = repository.profiles
    val activeSelection: StateFlow<ActiveSelection> = repository.activeSelection
    val repositoryLoadError: StateFlow<String?> = combine(repository.loadError, _preferenceLoadError) { data, settings ->
        savedDataMessage(data, settings)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, savedDataMessage(repository.loadError.value, _preferenceLoadError.value))
    val savedDataReady: StateFlow<Boolean> = combine(repository.savedDataReady, _preferenceLoadError) { dataReady, settingsError ->
        dataReady && settingsError == null
    }.stateIn(viewModelScope, SharingStarted.Eagerly, repository.savedDataReady.value && _preferenceLoadError.value == null)
    val legacyProfileForRecovery = repository.legacyProfileForRecovery
    private val _isReloadingSavedData = MutableStateFlow(false)
    val isReloadingSavedData = _isReloadingSavedData.asStateFlow()
    val workerControlPlane = repository.workerControlPlane

    val activeAccount: StateFlow<G2RayAccount?> = accounts.combine(activeSelection) { accs, sel ->
        accs.find { it.id == sel.accountId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeProfile: StateFlow<StoredG2RayProfile?> = profiles.combine(activeSelection) { profs, sel ->
        profs.find { it.id == sel.profileId && it.accountId == sel.accountId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeCodespaceProfiles: StateFlow<List<StoredG2RayProfile>> = combine(profiles, activeSelection, measurementNetworkKey) { profs, sel, networkKey ->
        rankedCodespaceProfiles(profs, sel.accountId, networkKey)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeApiKey: StateFlow<G2RayApiKey?> = apiKeys.combine(activeSelection) { keys, sel ->
        keys.find {
            it.id == sel.apiKeyId && it.accountId == sel.accountId && it.enabled &&
                it.kind == ApiKeyKind.WORKER_WAKE_SECRET
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeGitHubToken: StateFlow<G2RayApiKey?> = apiKeys.combine(activeSelection) { keys, sel ->
        keys.asSequence()
            .filter {
                it.accountId == sel.accountId && it.enabled && it.kind == ApiKeyKind.GITHUB_TOKEN
            }
            .minWithOrNull(compareBy<G2RayApiKey> { it.priority }.thenBy { it.createdAt })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _statusMessage = MutableStateFlow("Idle")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _isWakingUp = MutableStateFlow(false)
    val isWakingUp: StateFlow<Boolean> = _isWakingUp.asStateFlow()

    private val _isVpnCoreAvailable = MutableStateFlow(XrayCoreManager().isAvailable())
    val isVpnCoreAvailable: StateFlow<Boolean> = _isVpnCoreAvailable.asStateFlow()

    private val _profileDelayStates = MutableStateFlow<Map<String, ProfileDelayState>>(emptyMap())
    val profileDelayStates: StateFlow<Map<String, ProfileDelayState>> = _profileDelayStates.asStateFlow()

    private val _vpnEngineMode = MutableStateFlow(initialSettings.mode)
    val vpnEngineMode: StateFlow<VpnEngineMode> = _vpnEngineMode.asStateFlow()

    private val _fastDnsEnabled = MutableStateFlow(initialSettings.fastDnsEnabled)
    val fastDnsEnabled: StateFlow<Boolean> = _fastDnsEnabled.asStateFlow()

    private val _ipv4OnlyEnabled = MutableStateFlow(initialSettings.ipv4OnlyEnabled)
    val ipv4OnlyEnabled: StateFlow<Boolean> = _ipv4OnlyEnabled.asStateFlow()

    private val _dpiCompatibilityEnabled = MutableStateFlow(initialSettings.dpiCompatibilityEnabled)
    val dpiCompatibilityEnabled: StateFlow<Boolean> = _dpiCompatibilityEnabled.asStateFlow()

    private val _autoRouteOptimizationEnabled = MutableStateFlow(
        initialSettings.autoRouteOptimizationEnabled
    )
    val autoRouteOptimizationEnabled: StateFlow<Boolean> = _autoRouteOptimizationEnabled.asStateFlow()

    private val _seamlessFailoverEnabled = MutableStateFlow(
        initialSettings.seamlessFailoverEnabled
    )
    val seamlessFailoverEnabled: StateFlow<Boolean> = _seamlessFailoverEnabled.asStateFlow()
    private val _localProxy = MutableStateFlow(initialSettings.localProxyEnabled to initialSettings.localProxyPort)
    /** Whether the local proxy is wanted, and its port. */
    val localProxy: StateFlow<Pair<Boolean, Int>> = _localProxy.asStateFlow()
    private val _standbyAccountId = MutableStateFlow(initialSettings.standbyAccountId)
    val standbyAccountId: StateFlow<String?> = _standbyAccountId.asStateFlow()
    private val _routingPolicy = MutableStateFlow(initialSettings.routingPolicy)
    val routingPolicy = _routingPolicy.asStateFlow()
    private val _diagnosticsEnabled = MutableStateFlow(initialSettings.diagnosticsEnabled)
    val diagnosticsEnabled = _diagnosticsEnabled.asStateFlow()
    internal val quotaEstimates = (application as G2RayApplication).quotaEstimates
    val newestAccounts = accounts.map(G2RayAccount::newestFirst)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), G2RayAccount.newestFirst(accounts.value))
    private var accountSwitchJob: Job? = null
    internal fun saveQuotaFromBundle(accountId: String, input: String) =
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val bundle = org.json.JSONObject(com.g2ray.client.parser.ConfigImportPayload.expand(input))
                if (bundle.optInt("schema_version") !in 1..2) return@runCatching
                val expected = accounts.value.firstOrNull { it.id == accountId }?.codespaceName ?: return@runCatching
                if (bundle.optString("codespace_name") != expected) return@runCatching
                val quota = bundle.optJSONObject("quota_estimate") ?: return@runCatching
                quotaEstimates.save(accountId, com.g2ray.client.data.QuotaEstimateStore.fromJson(quota))
            }
        }

    fun saveRoutingPolicy(policy: com.g2ray.client.vpn.RoutingPolicy, onResult: (Result<Unit>) -> Unit) {
        if (!userChangeAllowedNow()) {
            onResult(Result.failure(IllegalStateException("Disconnect VPN and wait for route tests before changing bypass rules.")))
            return
        }
        if (getApplication<Application>().packageName in policy.excludedPackages) {
            onResult(Result.failure(IllegalArgumentException("The VPN app cannot exclude itself")))
            return
        }
        launchConfigurationMutation("save routing", { vpnEnginePreferences.setRoutingPolicy(policy) }) { result ->
            result.onSuccess { _routingPolicy.value = policy; _statusMessage.value = "Routing saved for the next connection." }
            onResult(result)
        }
    }

    fun setDiagnosticsEnabled(enabled: Boolean) {
        launchConfigurationMutation("save diagnostics", { vpnEnginePreferences.setDiagnosticsEnabled(enabled) }) { result ->
            result.onSuccess {
                _diagnosticsEnabled.value = enabled
                com.g2ray.client.vpn.DiagnosticEvents.setEnabled(enabled)
                _statusMessage.value = if (enabled) "Bounded diagnostics enabled." else "Diagnostics disabled and cleared."
            }
        }
    }

    fun connectToAccount(accountId: String) {
        if (accountSwitchJob?.isActive == true || !requireSavedData()) return
        val account = accounts.value.firstOrNull { it.id == accountId && it.enabled } ?: return
        if (profiles.value.none { it.accountId == accountId }) {
            _statusMessage.value = "Import at least one config for ${account.displayName} first."
            return
        }
        if (VpnStateRepository.state.value.alwaysOnVpn == true) {
            _statusMessage.value = "Turn off Android always-on before switching Codespaces. Your current VPN was not changed."
            return
        }
        accountSwitchJob = viewModelScope.launch {
            routeOptimizationJob?.cancelAndJoin()
            currentDelayProbeJob?.cancelAndJoin()
            currentWakeJob?.cancelAndJoin()
            if (configurationMutationJob?.isActive == true) {
                _statusMessage.value = "Wait for the current settings change to finish."
                return@launch
            }
            try {
                if (VpnStateRepository.state.value.tunnelState !in setOf(TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error)) {
                    getApplication<Application>().startService(Intent(getApplication(), G2RayVpnService::class.java).apply {
                        action = G2RayVpnService.ACTION_STOP
                    })
                    kotlinx.coroutines.withTimeout(20_000L) {
                        VpnStateRepository.state.first { it.tunnelState in setOf(TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error) }
                    }
                }
                withContext(Dispatchers.IO) { repository.selectAccount(accountId) }
                startVpnForSelection(getApplication())
            } catch (cancelled: CancellationException) {
                if (cancelled is kotlinx.coroutines.TimeoutCancellationException) _statusMessage.value = "Previous VPN is still stopping. No account was switched."
                else throw cancelled
            } catch (error: Exception) { _statusMessage.value = "Could not switch Codespace: ${error.localizedMessage}" }
        }
    }

    private val _isRouteOptimizing = MutableStateFlow(false)
    val isRouteOptimizing: StateFlow<Boolean> = _isRouteOptimizing.asStateFlow()
    private val availableWakeAt = mutableMapOf<String, Long>()

    private val apiService by lazy {
        WorkerNetwork.createApiService(
            loggingEnabled = BuildConfig.DEBUG,
            protectSocket = SocketProtector::protectControlPlane,
            dnsLookup = SocketProtector::lookupControlPlane
        )
    }
    private val workerCoordinator by lazy { WorkerRouteCoordinator(apiService) }
    private val githubCoordinator by lazy {
        GitHubCodespaceCoordinator(
            GitHubNetwork.createApiService(
                loggingEnabled = BuildConfig.DEBUG,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            )
        )
    }
    private val codespaceWakeCoordinator by lazy {
        CodespaceWakeCoordinator(workerCoordinator, githubCoordinator)
    }
    private val routeCandidateDiscovery by lazy { newRouteDiscovery() }

    companion object {
        internal fun newRouteDiscovery(): RouteCandidateDiscovery {
            val client = WorkerNetwork.createHttpClient(
                loggingEnabled = false,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            ).newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            return RouteCandidateDiscovery(client, systemLookup = SocketProtector::lookupControlPlane)
        }

        private fun rankedCodespaceProfiles(
            profiles: List<StoredG2RayProfile>, accountId: String?, networkKey: String?
        ): List<StoredG2RayProfile> = ProfileHealth.sortForBrowsing(
            profiles.filter { it.accountId == accountId }, networkKey = networkKey
        )

        internal fun routeOptimizationProbes(
            existing: List<Pair<StoredG2RayProfile, G2RayProfile>>,
            generated: List<G2RayProfile>,
            manual: Boolean
        ): List<RouteOptimizationProbe> = buildList {
            val saved = if (manual) existing else
                existing.take((MAX_ROUTE_OPTIMIZATION_PROBES - generated.size).coerceAtLeast(1))
            saved.forEach { (stored, profile) -> add(RouteOptimizationProbe(stored, profile, generated = false)) }
            val discoveries = if (manual) generated else generated.take((MAX_ROUTE_OPTIMIZATION_PROBES - size).coerceAtLeast(0))
            discoveries.forEach { add(RouteOptimizationProbe(null, it, generated = true)) }
        }

        private fun preferenceReadError(error: Exception): String =
            "Saved VPN settings could not be read. Stored data was not changed: ${error.javaClass.simpleName}"

        private fun savedDataMessage(data: String?, settings: String?): String? =
            listOfNotNull(data, settings).distinct().joinToString("\n").takeIf { it.isNotBlank() }

        internal fun discoveryTargets(profiles: List<G2RayProfile>): Map<RouteEndpoint, List<String>> =
            profiles.mapNotNull { profile -> discoveryEndpoint(profile)?.let { it to profile.address } }
                .groupBy({ it.first }, { it.second })

        private fun discoveryEndpoint(profile: G2RayProfile): RouteEndpoint? = RouteEndpoint.from(profile)

        internal fun generateRouteCandidates(
            existing: List<G2RayProfile>,
            candidates: List<DiscoveredRouteCandidate>,
            limit: Int = MAX_GENERATED_ROUTE_PROBES
        ): List<G2RayProfile> {
            val known = existing.mapTo(hashSetOf(), VlessUriParser::semanticRouteKey)
            val templates = existing.groupBy(::discoveryEndpoint).mapValues { (_, profiles) ->
                profiles.groupBy { it.sni?.lowercase() to it.hostHeader?.lowercase() }
                    .values.flatMap(::preferredRouteTemplates)
            }
            return buildList {
                candidateLoop@ for (discovery in candidates) {
                    // Share the bounded budget between transports, not just the
                    // first template when DNS discovers many new addresses.
                    for (template in templates[discovery.endpoint].orEmpty()) {
                        if (size >= limit) break@candidateLoop
                        val candidate = VlessUriParser.withEndpointAddress(template, discovery.address).getOrNull()
                            ?: continue
                        if (known.add(VlessUriParser.semanticRouteKey(candidate))) add(candidate)
                    }
                }
            }
        }

        private fun preferredRouteTemplates(profiles: List<G2RayProfile>): List<G2RayProfile> {
            val unique = profiles.sortedBy { VlessUriParser.isIpv4Literal(it.address) }
                .distinctBy(VlessUriParser::transportTemplateKey)
            val xhttp = unique.firstOrNull { it.transport == Transport.XHTTP }
            val ws = unique.filter { it.transport == Transport.WS }.minByOrNull {
                when {
                    it.alpn.isEmpty() -> 0
                    it.alpn == listOf("http/1.1") -> 1
                    else -> 2
                }
            }
            return listOfNotNull(xhttp, ws).ifEmpty { unique.take(1) }
        }

        /** Nearest edge first. Without any distance (all connects blocked) nothing is dropped. */
        internal fun nearestCandidates(
            candidates: List<DiscoveredRouteCandidate>, distances: Map<String, Long>
        ): List<DiscoveredRouteCandidate> {
            if (distances.isEmpty()) return candidates
            fun key(candidate: DiscoveredRouteCandidate) = "${candidate.address}:${candidate.endpoint.port}"
            return candidates.filter { key(it) in distances }.sortedBy { distances.getValue(key(it)) }
        }

        internal fun edgesOf(
            profiles: List<G2RayProfile>, candidates: List<DiscoveredRouteCandidate>
        ): List<G2RayProfile> {
            val templates = profiles.groupBy(::discoveryEndpoint)
            return candidates.mapNotNull { candidate ->
                templates[candidate.endpoint]?.firstOrNull()
                    ?.let { VlessUriParser.withEndpointAddress(it, candidate.address).getOrNull() }
            }
        }

        /**
         * The scanner keeps a new route that passed the repeated check, or whose single check is
         * close to the best route of this scan. The list then offers real alternatives, not every edge.
         */
        internal fun generatedRoutesToKeep(
            measured: List<Triple<G2RayProfile, XrayDelaySummary, Boolean>>,
            edgeDistances: Map<String, Long> = emptyMap()
        ): List<G2RayProfile> {
            val scored = measured.map {
                it to routeOptimizationScore(it.second, it.first.transport, edgeMs = edgeMs(it.first, edgeDistances))
            }
                .filter { it.second != Long.MAX_VALUE }.sortedBy { it.second }
            val best = scored.firstOrNull()?.second ?: return emptyList()
            return scored.filter { (route, score) ->
                route.third && (routeIsConfirmed(route.second) || score <= best + best / 2 + KEEP_ROUTE_MARGIN_MS)
            }.take(MAX_KEPT_ROUTES_PER_SCAN).map { it.first.first }
        }

        internal fun optimizationGuardCandidates(
            selected: G2RayProfile,
            ranked: List<G2RayProfile>
        ): List<G2RayProfile> = (listOf(selected) +
            ranked.firstOrNull { it.transport != selected.transport }.let(::listOfNotNull) + ranked)
            .distinctBy(VlessUriParser::semanticRouteKey).take(3)

        /** The nearest edges are confirmed as well: on some networks a long way to the edge loses downloads. */
        internal fun optimizationConfirmationCandidates(
            selected: G2RayProfile?,
            measured: List<Pair<G2RayProfile, XrayDelaySummary>>,
            edgeDistances: Map<String, Long> = emptyMap()
        ): List<G2RayProfile> {
            val ranked = measured.filter { (_, summary) ->
                summary.success && summary.medianMs?.let { it in 1..9999 } == true
            }.sortedBy { (profile, summary) ->
                routeOptimizationScore(summary, profile.transport, edgeMs = edgeMs(profile, edgeDistances))
            }
                .map { it.first }
            val first = selected?.takeIf { current ->
                ranked.any { VlessUriParser.semanticRouteKey(it) == VlessUriParser.semanticRouteKey(current) }
            } ?: ranked.firstOrNull() ?: return emptyList()
            val nearest = ranked.filter { it.transport == first.transport && EdgeDistance.key(it) in edgeDistances }
                .sortedBy { edgeDistances.getValue(EdgeDistance.key(it)) }.take(2)
            return (optimizationGuardCandidates(first, ranked) + nearest).distinctBy(VlessUriParser::semanticRouteKey)
        }

        /**
         * The selected route, the quickest over open connections, the nearest edge, and then the next
         * quickest ones. Without the direct measurement the nearest edge comes second.
         */
        internal fun transferTestOrder(
            routes: List<Triple<StoredG2RayProfile, G2RayProfile, XrayDelaySummary>>,
            selectedId: String?,
            edgeDistances: Map<String, Long>
        ): List<Triple<StoredG2RayProfile, G2RayProfile, XrayDelaySummary>> {
            val byDelay = routes.sortedWith(
                compareBy<Triple<StoredG2RayProfile, G2RayProfile, XrayDelaySummary>> {
                    if (it.first.id == selectedId) 0 else 1
                }.thenBy { (_, profile, summary) ->
                    routeOptimizationScore(summary, profile.transport, edgeMs = edgeMs(profile, edgeDistances))
                }
            )
            val selected = byDelay.filter { it.first.id == selectedId }
            val nearest = byDelay.filter { it.first.id != selectedId && EdgeDistance.key(it.second) in edgeDistances }
                .minByOrNull { edgeDistances.getValue(EdgeDistance.key(it.second)) }
            val quickest = byDelay.filter { it.first.id != selectedId && it.third.warmMs != null }
                .sortedBy { requireNotNull(it.third.warmMs) }
            return (selected + quickest.take(1) + listOfNotNull(nearest) + quickest + byDelay).distinctBy { it.first.id }
        }

        internal fun optionalRouteTestsAllowed(tunnelState: TunnelState): Boolean =
            tunnelState in setOf(TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error)

        private fun routeIsConfirmed(summary: XrayDelaySummary): Boolean =
            summary.success && summary.medianMs?.let { it in 1..9999 } == true &&
                summary.totalSamples >= 3 &&
                summary.successfulSamples in (summary.totalSamples / 2 + 1)..summary.totalSamples

        internal fun hasOptimizationReadinessEvidence(
            availableWakeAt: Long?,
            profiles: List<StoredG2RayProfile>,
            now: Long,
            networkKey: String? = null,
            verifiedSessionEndedAt: Long? = null
        ): Boolean = availableWakeAt?.let { now - it in 0..OPTIMIZATION_WAKE_FRESHNESS_MS } == true ||
            verifiedSessionEndedAt?.let { now - it in 0..ProfileHealth.DELAY_FRESHNESS_MS } == true ||
            profiles.any { ProfileHealth.isDelayFresh(it, now, networkKey) &&
                it.lastDelayMs?.let { delay -> delay in 1..9_999 } == true && it.delayFailureCount == 0 }

        enum class WorkerEndpoint {
            WAKE,
            HEALTH
        }

        fun buildWorkerHttpClientVisibleForTesting(loggingEnabled: Boolean): OkHttpClient {
            return buildWorkerHttpClient(loggingEnabled)
        }

        fun shouldPollWorkerWakeResponseVisibleForTesting(httpCode: Int, body: WorkerWakeResponse?): Boolean {
            return shouldPollWorkerWakeResponse(httpCode, body)
        }

        fun shouldCheckHealthAfterWakeErrorVisibleForTesting(httpCode: Int, body: WorkerWakeResponse?): Boolean {
            return shouldCheckHealthAfterWakeError(httpCode, body)
        }

        fun normalizeWorkerUrlVisibleForTesting(input: String, endpoint: WorkerEndpoint): String {
            return normalizeWorkerUrl(input, endpoint)
        }

        fun mergeRouteStateVisibleForTesting(
            previous: AppConnectionState,
            routeState: RouteState,
            message: String,
            activeAccountId: String?,
            activeProfileId: String?,
            routeReady: Boolean
        ): AppConnectionState {
            return mergeRouteState(previous, routeState, message, activeAccountId, activeProfileId, routeReady)
        }

        fun vpnStartAllowedVisibleForTesting(tunnelState: TunnelState): Boolean {
            return vpnStartAllowed(tunnelState)
        }

        fun configurationMutationAllowedVisibleForTesting(
            tunnelState: TunnelState,
            startupBusy: Boolean = false
        ): Boolean {
            return configurationMutationAllowed(tunnelState, startupBusy)
        }

        fun delayScanCompletionMessageVisibleForTesting(
            total: Int,
            persistenceFailures: Int,
            successful: Int = total
        ): String {
            return delayScanCompletionMessage(total, persistenceFailures, successful)
        }

        fun routeOptimizationScoreVisibleForTesting(
            summary: XrayDelaySummary,
            transport: Transport,
            performance: RoutePerformanceSummary? = null
        ): Long = routeOptimizationScore(summary, transport, performance)

        fun routeOptimizationComparisonScoreVisibleForTesting(
            summary: XrayDelaySummary,
            transport: Transport,
            performance: RoutePerformanceSummary?,
            hasPerformanceEvidence: Boolean
        ): Long = routeOptimizationComparisonScore(
            summary,
            transport,
            performance,
            hasPerformanceEvidence
        )

        fun shouldAutoOptimizeRoutesVisibleForTesting(
            enabled: Boolean,
            lastAttemptAt: Long,
            now: Long,
            routeWasReady: Boolean,
            profileCount: Int,
            tunnelState: TunnelState,
            busy: Boolean,
            availableWakeAt: Long? = null
        ): Boolean {
            return shouldAutoOptimizeRoutes(
                enabled,
                lastAttemptAt,
                now,
                routeWasReady,
                profileCount,
                tunnelState,
                busy,
                availableWakeAt
            )
        }

        internal fun clearInterruptedDelayStatesVisibleForTesting(
            states: Map<String, ProfileDelayState>,
            ids: Set<String>,
            message: String,
            testedAt: Long
        ): Map<String, ProfileDelayState> {
            return clearInterruptedDelayStates(states, ids, message, testedAt)
        }

        private fun clearInterruptedDelayStates(
            states: Map<String, ProfileDelayState>,
            ids: Set<String>,
            message: String,
            testedAt: Long
        ): Map<String, ProfileDelayState> {
            if (ids.isEmpty()) return states
            return states.mapValues { (id, state) ->
                if (id in ids && state.testing) {
                    state.copy(
                        testing = false,
                        error = message,
                        testedAt = testedAt
                    )
                } else {
                    state
                }
            }
        }

        private fun delayScanCompletionMessage(
            total: Int,
            persistenceFailures: Int,
            successful: Int
        ): String {
            return when {
                persistenceFailures > 0 ->
                    "Quick delay scan measured $total configs, but $persistenceFailures result(s) could not be saved."
                successful <= 0 ->
                    "Ping all finished, but none of $total configs responded. Check route readiness or try a per-config test."
                successful < total ->
                    "Ping all complete: $successful/$total configs responded. Failed configs show their error."
                else ->
                    "Quick delay scan complete for $total configs. Use the per-config test for a 3-sample measurement."
            }
        }

        /**
         * Connect time to the gateway of this route. A host name can lead to any, so it gets the nearest.
         * An address without an answer keeps an unknown time instead of a credit it has not earned.
         */
        internal fun edgeMs(profile: G2RayProfile, edgeDistances: Map<String, Long>): Long? =
            edgeDistances[EdgeDistance.key(profile)]
                ?: edgeDistances.values.minOrNull().takeUnless { SocketProtector.isNumericAddress(profile.address) }

        private fun routeOptimizationScore(
            summary: XrayDelaySummary,
            transport: Transport,
            performance: RoutePerformanceSummary? = null,
            edgeMs: Long? = null,
            bestTransferCost: Long = 0L
        ): Long {
            val median = summary.medianMs?.takeIf { summary.success && it in 1..9999 }
                ?: return Long.MAX_VALUE
            val deprecatedTransportPenalty = if (transport == Transport.WS) 20L else 0L
            return ProfileHealth.responseCost(median, summary.p95Ms, summary.jitterMs,
                summary.successfulSamples, summary.totalSamples, edgeMs, summary.warmMs) + deprecatedTransportPenalty +
                (if (summary.warmMs != null) ProfileHealth.transferExcess(performance, bestTransferCost)
                else ProfileHealth.transferCost(performance))
        }

        private fun routeOptimizationComparisonScore(
            summary: XrayDelaySummary,
            transport: Transport,
            performance: RoutePerformanceSummary?,
            hasPerformanceEvidence: Boolean,
            edgeMs: Long? = null,
            bestTransferCost: Long = 0L
        ): Long {
            if (!routeIsConfirmed(summary)) return Long.MAX_VALUE
            val score = routeOptimizationScore(summary, transport, performance, edgeMs, bestTransferCost)
            if (score == Long.MAX_VALUE) return score
            return score + if (hasPerformanceEvidence && performance?.success != true) {
                ProfileHealth.UNKNOWN_TRANSFER_PENALTY_MS
            } else {
                0L
            }
        }

        internal fun automaticRouteChoice(
            measured: List<Triple<StoredG2RayProfile, G2RayProfile, XrayDelaySummary>>,
            selectedId: String?,
            selectedTransport: Transport?,
            transfers: Map<String, RoutePerformanceSummary>,
            nowMs: Long,
            networkKey: String?,
            edgeDistances: Map<String, Long> = emptyMap()
        ): StoredG2RayProfile? {
            val confirmed = measured.filter { (stored, _, summary) ->
                (selectedTransport == null || stored.transport == selectedTransport) && routeIsConfirmed(summary)
            }
            fun failed(stored: StoredG2RayProfile) = transfers[stored.id]?.let { !it.success }
                ?: stored.hasRecentFailedDownload(nowMs, networkKey, DOWNLOAD_FAILURE_COOLDOWN_MS)
            val current = confirmed.firstOrNull { it.first.id == selectedId }
            val currentFailed = current?.first?.let(::failed) == true
            val hasEvidence = confirmed.any { transfers[it.first.id]?.success == true }
            // A fixed score penalty cannot protect a proven download when ping
            // differences are large. Only promote another measured route then.
            val requireTransfer = currentFailed || hasEvidence
            // A small upload often fits in one or two POSTs. It cannot establish that
            // dropping the selected XHTTP tuning on the identical edge is an upgrade.
            val preserveExtraFor = current?.second?.takeIf {
                !currentFailed && it.transport == Transport.XHTTP &&
                    it.xhttpExtraJson?.let { json -> org.json.JSONObject(json).has("scMaxEachPostBytes") } == true &&
                    (!hasEvidence || (transfers[selectedId]?.uploadBps ?: 0L) > 0L)
            }?.let { VlessUriParser.semanticRouteKey(it.copy(xhttpExtraJson = null)) }
            val bestTransferCost = confirmed.mapNotNull { transfers[it.first.id] }.filter { it.success }
                .minOfOrNull(ProfileHealth::transferCost) ?: 0L
            fun score(route: Triple<StoredG2RayProfile, G2RayProfile, XrayDelaySummary>): Long =
                routeOptimizationComparisonScore(
                    route.third, route.second.transport, transfers[route.first.id], hasEvidence,
                    edgeMs(route.second, edgeDistances), bestTransferCost
                )
            val best = confirmed.asSequence()
                .filterNot { failed(it.first) }
                .filterNot { (stored, profile, _) ->
                    if (preserveExtraFor == null || profile.xhttpExtraJson != null ||
                        VlessUriParser.semanticRouteKey(profile) != preserveExtraFor) return@filterNot false
                    val selectedRate = transfers[selectedId]?.downloadBps ?: 0L
                    val candidateRate = transfers[stored.id]?.downloadBps ?: 0L
                    candidateRate <= selectedRate + selectedRate / 10
                }
                .filter { !requireTransfer || transfers[it.first.id]?.success == true }
                .minByOrNull(::score) ?: return null
            if (current == null || currentFailed || current.first.id == best.first.id) return best.first
            val currentScore = score(current)
            return if (score(best) + maxOf(25L, currentScore / 10L) < currentScore) best.first else current.first
        }

        private fun shouldAutoOptimizeRoutes(
            enabled: Boolean,
            lastAttemptAt: Long,
            now: Long,
            routeWasReady: Boolean,
            profileCount: Int,
            tunnelState: TunnelState,
            busy: Boolean,
            availableWakeAt: Long? = null
        ): Boolean {
            val stopped = optionalRouteTestsAllowed(tunnelState)
            val elapsed = now - lastAttemptAt
            val freshWakeAfterAttempt = availableWakeAt?.let {
                it > lastAttemptAt && now - it in 0..OPTIMIZATION_WAKE_FRESHNESS_MS
            } == true
            return enabled && routeWasReady && profileCount > 0 && stopped && !busy &&
                (lastAttemptAt <= 0L || elapsed >= AUTO_ROUTE_OPTIMIZATION_INTERVAL_MS || freshWakeAfterAttempt)
        }

        private const val AUTO_ROUTE_OPTIMIZATION_INTERVAL_MS = 30 * 60 * 1000L
        private const val AUTO_ROUTE_OPTIMIZATION_START_DELAY_MS = 1_500L
        private const val SESSION_END_NETWORK_WAIT_MS = 10_000L
        private const val OPTIMIZATION_WAKE_FRESHNESS_MS = 5 * 60 * 1000L
        private const val MAX_ROUTE_OPTIMIZATION_PROBES = 36
        private const val MAX_GENERATED_ROUTE_PROBES = 18
        private const val MAX_KEPT_ROUTES_PER_SCAN = 10
        private const val KEEP_ROUTE_MARGIN_MS = 100L
        private const val MAX_MANUAL_THROUGHPUT_PROBES = 3
        private const val MAX_AUTO_THROUGHPUT_PROBES = 3
        private const val MAX_FAILED_THROUGHPUT_PROBES = 2

        private fun mergeRouteState(
            previous: AppConnectionState,
            routeState: RouteState,
            message: String,
            activeAccountId: String?,
            activeProfileId: String?,
            routeReady: Boolean
        ): AppConnectionState {
            // A manual wake describes the saved selection, not necessarily the
            // live route. Only the service can report a running or retained TUN.
            when (previous.tunnelState) {
                TunnelState.Starting, TunnelState.Connected, TunnelState.Stopping, TunnelState.Blocked -> return previous
                else -> Unit
            }
            return previous.copy(
                routeState = routeState,
                message = message,
                activeAccountId = activeAccountId ?: previous.activeAccountId,
                activeProfileId = activeProfileId ?: previous.activeProfileId,
                routeReady = routeReady
            )
        }

        private fun vpnStartAllowed(tunnelState: TunnelState): Boolean {
            return tunnelState != TunnelState.Starting &&
                tunnelState != TunnelState.Connected &&
                tunnelState != TunnelState.Stopping
        }

        private fun configurationMutationAllowed(tunnelState: TunnelState, startupBusy: Boolean): Boolean {
            return vpnStartAllowed(tunnelState) && !startupBusy
        }

        private fun buildWorkerHttpClient(loggingEnabled: Boolean): OkHttpClient {
            return WorkerNetwork.createHttpClient(
                loggingEnabled = loggingEnabled,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            )
        }

        private fun shouldPollWorkerWakeResponse(httpCode: Int, body: WorkerWakeResponse?): Boolean {
            return WorkerRouteCoordinator.shouldPoll(httpCode, body)
        }

        private fun shouldCheckHealthAfterWakeError(httpCode: Int, body: WorkerWakeResponse?): Boolean {
            return httpCode == 429 && body?.reason == "wake_recently_succeeded"
        }

        private fun workerPollDelaySeconds(body: WorkerWakeResponse?, defaultSeconds: Int = 5): Int {
            return WorkerRouteCoordinator.pollDelaySeconds(body, defaultSeconds)
        }

        private fun healthAfterWakeCooldownDelaySeconds(body: WorkerWakeResponse?): Int {
            return (body?.poll_after_seconds ?: 2).coerceIn(1, 5)
        }

        private fun normalizeWorkerUrl(input: String, endpoint: WorkerEndpoint): String {
            return WorkerUrlNormalizer.normalize(
                input,
                if (endpoint == WorkerEndpoint.WAKE) WorkerRouteEndpoint.WAKE else WorkerRouteEndpoint.HEALTH
            )
        }
    }

    private var currentWakeJob: Job? = null
    private var configurationMutationJob: Job? = null
    internal val configSync = ConfigSyncController(repository, viewModelScope, connectedAppendAllowed = { id ->
        !startupBusy() && configurationMutationJob?.isActive != true &&
            savedDataUnavailableNow() == null && !isReloadingSavedData.value &&
            SocketProtector.vpnService?.hasVerifiedPrimary(id) == true
    }, hasOwnerToken = { githubTokenFor(it) != null }, ownerToken = ::confirmedOwnerToken,
        onRoutesChanged = { id ->
            // The Codespace just answered, which is the evidence that a route test makes sense now.
            availableWakeAt[id] = System.currentTimeMillis()
            if (repository.activeSelection.value.accountId == id) autoOptimizeRoutesIfNeeded()
        }) {
        configurationMutationAllowedNow() && configurationMutationJob?.isActive != true && savedDataReady.value
    }
    private val _isSavingSettings = MutableStateFlow(false)
    val isSavingSettings = _isSavingSettings.asStateFlow()
    private var currentDelayProbeJob: Job? = null
    private var routeOptimizationJob: Job? = null
    @Volatile
    private var routeOptimizationProbeStarted = false
    private var routeOptimizationManual = false

    private fun savedDataUnavailableNow(): String? = when {
        !repository.savedDataReady.value -> repository.loadError.value ?: "Saved settings are being reloaded."
        _preferenceLoadError.value != null -> _preferenceLoadError.value
        else -> null
    }

    private fun requireSavedData(): Boolean {
        val error = savedDataUnavailableNow() ?: return true
        _statusMessage.value = error
        return false
    }

    private fun requireStableCommandSettings(): Boolean {
        if (!requireSavedData()) return false
        if (configurationMutationJob?.isActive != true) return true
        _statusMessage.value = "Wait for the current settings change to finish."
        return false
    }

    private data class SelectedCodespaceContext(
        val account: G2RayAccount?, val profile: StoredG2RayProfile?
    )

    private fun selectedCodespaceContext(): SelectedCodespaceContext {
        val selection = repository.activeSelection.value
        val account = repository.accounts.value.firstOrNull { it.id == selection.accountId }
        val profile = repository.profiles.value.firstOrNull {
            account != null && it.accountId == account.id && it.id == selection.profileId
        }
        return SelectedCodespaceContext(account, profile)
    }

    private fun startupBusy() =
        currentWakeJob?.isActive == true ||
            accountSwitchJob?.isActive == true ||
            currentDelayProbeJob?.isActive == true ||
            routeOptimizationJob?.isActive == true

    private fun configurationMutationAllowedNow() =
        configurationMutationAllowed(VpnStateRepository.state.value.tunnelState, startupBusy())

    /** The user's own change comes before the automatic route check, which starts again at the next chance. */
    private fun userChangeAllowedNow(): Boolean {
        if (!routeOptimizationManual) routeOptimizationJob?.cancel()
        return configurationMutationAllowedNow()
    }

    private fun refusal(whileVpnRuns: String) =
        if (vpnStartAllowed(VpnStateRepository.state.value.tunnelState)) "Wait until the route check has finished, then try again."
        else whileVpnRuns

    private fun <T> launchConfigurationMutation(
        operation: String,
        mutation: () -> T,
        allowUnavailableData: Boolean = false,
        onResult: (Result<T>) -> Unit = {}
    ): Job? {
        if (configurationMutationJob?.isActive == true) {
            val result = Result.failure<T>(
                IllegalStateException("Wait for the current settings change to finish.")
            )
            _statusMessage.value = result.exceptionOrNull()?.message.orEmpty()
            onResult(result)
            return null
        }
        val dataError = if (allowUnavailableData) null else savedDataUnavailableNow()
        if (dataError != null) {
            _statusMessage.value = dataError
            onResult(Result.failure(IllegalStateException(dataError)))
            return null
        }

        lateinit var job: kotlinx.coroutines.Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(mutation())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            result.exceptionOrNull()?.let {
                _statusMessage.value = it.localizedMessage ?: "Failed to $operation."
            }
            onResult(result)
        }
        configurationMutationJob = job
        _isSavingSettings.value = true
        job.invokeOnCompletion {
            if (configurationMutationJob === job) {
                configurationMutationJob = null
                _isSavingSettings.value = false
            }
        }
        job.start()
        return job
    }

    private fun publishSettings(settings: VpnSettingsSnapshot) {
        _vpnEngineMode.value = settings.mode
        _fastDnsEnabled.value = settings.fastDnsEnabled
        _ipv4OnlyEnabled.value = settings.ipv4OnlyEnabled
        _dpiCompatibilityEnabled.value = settings.dpiCompatibilityEnabled
        _autoRouteOptimizationEnabled.value = settings.autoRouteOptimizationEnabled
        _seamlessFailoverEnabled.value = settings.seamlessFailoverEnabled
        _localProxy.value = settings.localProxyEnabled to settings.localProxyPort
        _standbyAccountId.value = settings.standbyAccountId
        _routingPolicy.value = settings.routingPolicy
        _diagnosticsEnabled.value = settings.diagnosticsEnabled
        com.g2ray.client.vpn.DiagnosticEvents.setEnabled(settings.diagnosticsEnabled)
        _preferenceLoadError.value = null
    }

    private val directSender get() = getApplication<G2RayApplication>().directSender
    internal val transferOffer get() = directSender.offer

    /** @param chosen accounts for somebody else, or null for a full copy */
    internal fun transferSetup(chosen: List<String>?): PortableSetup =
        repository.transferSnapshot().let { if (chosen == null) it else it.only(chosen) }

    internal suspend fun openTransfer(chosen: List<String>?) {
        withContext(Dispatchers.IO) { directSender.open(transferSetup(chosen)) }
        TransferService.show(getApplication())
    }

    internal fun closeTransfer() = directSender.close()

    /** @param code six digits from this phone, or the scanned text of another one */
    internal fun receiveTransfer(code: String): PortableSetup {
        if (code.all(Char::isDigit)) return DirectTransfer.receiveOnThisPhone(code)
        // With another VPN active, only a socket of the Wi-Fi itself reaches the other phone.
        val connectivity = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = connectivity.allNetworks.filter {
            val transports = connectivity.getNetworkCapabilities(it)
            transports?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                !transports.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        return DirectTransfer.receiveFromLink(code, wifi.map { network -> { network.socketFactory.createSocket() } } + { java.net.Socket() })
    }

    internal fun restorePhoneSetup(setup: PortableSetup, complete: (Result<TransferOutcome>) -> Unit) {
        if (!userChangeAllowedNow() || _isReloadingSavedData.value) {
            complete(Result.failure(IllegalStateException("VPN is active")))
            return
        }
        launchConfigurationMutation("restore phone setup", mutation = {
            try {
                repository.restoreTransfer(setup)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Parser exceptions can include fields from the encrypted file.
                error("Could not add the received setup. Nothing was changed.")
            }
        }) { result ->
            result.onSuccess {
                publishSettings(it.settings)
                _statusMessage.value = it.summary
            }
            complete(result)
        }
    }

    fun reloadSavedData() {
        if (_isReloadingSavedData.value || configurationMutationJob?.isActive == true) {
            _statusMessage.value = "Wait for the current settings operation to finish."
            return
        }
        if (!configurationMutationAllowedNow()) {
            _statusMessage.value = "Stop VPN and finish the current operation before reloading saved settings."
            return
        }
        _isReloadingSavedData.value = true
        val job = launchConfigurationMutation(
            operation = "reload saved settings",
            allowUnavailableData = true,
            mutation = {
                repository.reloadSavedData()
                vpnEnginePreferences.readSettings()
            }
        ) { result ->
            result.onSuccess { settings ->
                publishSettings(settings)
                _statusMessage.value = repository.loadError.value ?: "Saved settings reloaded."
            }
            result.onFailure { failure ->
                val error = if (failure is Exception) preferenceReadError(failure) else "Saved settings could not be read."
                _preferenceLoadError.value = error
                _statusMessage.value = error
            }
        }
        if (job == null) _isReloadingSavedData.value = false
        job?.invokeOnCompletion { _isReloadingSavedData.value = false }
    }

    private fun workerKeyFor(accountId: String): G2RayApiKey? {
        val selection = repository.activeSelection.value
        return repository.apiKeys.value.firstOrNull {
            it.id == selection.apiKeyId && it.accountId == accountId && it.enabled &&
                it.kind == ApiKeyKind.WORKER_WAKE_SECRET
        } ?: repository.enabledApiKey(accountId, ApiKeyKind.WORKER_WAKE_SECRET)
    }

    /**
     * The sync request goes to an address made from the saved Codespace name. A mistyped name could
     * belong to someone else, so GitHub must first confirm that this token owns that Codespace.
     */
    private suspend fun confirmedOwnerToken(accountId: String): ConfigSyncController.OwnerToken {
        val name = accounts.value.firstOrNull { it.id == accountId }?.codespaceName?.trim().orEmpty()
        val token = githubTokenFor(accountId)?.encryptedValue?.trim().orEmpty()
        if (name.isEmpty() || token.isEmpty()) return ConfigSyncController.OwnerToken.None
        val reply = githubCoordinator.readIdleStatus(name, token)
        return when {
            reply?.name != name -> ConfigSyncController.OwnerToken.None
            reply.state?.lowercase() in setOf("available", "running") -> ConfigSyncController.OwnerToken.Confirmed(name, token)
            else -> ConfigSyncController.OwnerToken.Asleep
        }
    }

    /**
     * Everything after "Codespace name and token": start it, fetch its configs, find and add the
     * best routes, select one. A Codespace that already has configs is only refreshed.
     */
    private fun setUpAutomatically(accountId: String) {
        val account = accounts.value.firstOrNull { it.id == accountId } ?: return
        if (repository.activeSelection.value.accountId != accountId) return
        when {
            profiles.value.any { it.accountId == accountId } -> configSync.refreshActiveIfDue()
            wakeControlConfigured(account) -> wakeUpCodespace()
            else -> _statusMessage.value = "Add a GitHub token or import one config link to finish this Codespace."
        }
    }

    private suspend fun finishAfterWake(accountId: String) {
        if (repository.activeSelection.value.accountId != accountId) return
        val waiting = profiles.value.none { it.accountId == accountId }
        if (waiting) _statusMessage.value = "Codespace is running. Getting its configs..."
        val paired = configSync.pairWhenReady(accountId, patienceMs = if (waiting) 180_000L else 0L)
        if (waiting) _statusMessage.value = when {
            paired && profiles.value.any { it.accountId == accountId } -> "Configs received. Finding the best route..."
            else -> configSync.results.value[accountId]?.message ?: "The Codespace has not offered its configs yet."
        }
        if (repository.activeSelection.value.accountId == accountId) autoOptimizeRoutesIfNeeded()
    }

    private fun githubTokenFor(accountId: String): G2RayApiKey? {
        return repository.enabledApiKey(accountId, ApiKeyKind.GITHUB_TOKEN)
    }

    internal val codespaceUpdater get() = getApplication<G2RayApplication>().codespaceUpdater

    /** Every saved Codespace that has a name and a GitHub token, the newest first. */
    internal fun updateTargets(): List<UpdateTarget> = G2RayAccount.newestFirst(accounts.value).mapNotNull { account ->
        val name = account.codespaceName?.trim().orEmpty()
        val token = githubTokenFor(account.id)?.encryptedValue?.trim().orEmpty()
        if (name.isEmpty() || token.isEmpty()) null else UpdateTarget(account.id, account.displayName, name, token)
    }

    internal fun updateCodespaces(accountId: String? = null) {
        if (!requireSavedData()) return
        val targets = updateTargets().filter { accountId == null || it.accountId == accountId }
        // One Codespace that was chosen by hand is always looked at again.
        if (codespaceUpdater.start(targets, recheck = accountId != null)) CodespaceUpdateService.show(getApplication())
    }

    private fun wakeRequestFor(account: G2RayAccount): CodespaceWakeRequest {
        val controlPlane = workerControlPlane.value
        val workerKey = workerKeyFor(account.id)
        val githubToken = githubTokenFor(account.id)
        return CodespaceWakeRequest(
            mode = account.wakeMode,
            githubCodespaceName = account.codespaceName.orEmpty(),
            workerCodespaceId = account.workerCodespaceId ?: account.codespaceName,
            workerBaseUrls = controlPlane?.workerBaseUrls()?.takeIf { it.isNotEmpty() }
                ?: account.workerBaseUrls(),
            workerSecret = controlPlane?.encryptedWakeSecret?.takeIf { it.isNotBlank() }
                ?: workerKey?.encryptedValue,
            githubToken = githubToken?.encryptedValue
        )
    }

    fun wakeControlConfigured(account: G2RayAccount): Boolean {
        val request = wakeRequestFor(account)
        return WakeBackendSelector.order(
            mode = request.mode,
            workerConfigured = request.workerConfigured,
            githubDirectConfigured = request.githubDirectConfigured
        ).isNotEmpty()
    }

    private fun publishRouteState(
        routeState: RouteState,
        message: String,
        activeAccountId: String?,
        routeReady: Boolean,
        activeProfileId: String? = selectedCodespaceContext().profile
            ?.takeIf { it.accountId == activeAccountId }?.id
    ) {
        VpnStateRepository.state.update { previous ->
            mergeRouteState(
                previous = previous,
                routeState = routeState,
                message = message,
                activeAccountId = activeAccountId,
                activeProfileId = activeProfileId,
                routeReady = routeReady
            )
        }
    }

    fun wakeUpCodespace() {
        if (!requireStableCommandSettings()) return
        if (currentWakeJob?.isActive == true) return

        var readyAccountId: String? = null
        currentWakeJob = viewModelScope.launch {
            val selected = selectedCodespaceContext()
            val account = selected.account

            if (account == null) {
                _statusMessage.value = "No active account selected."
                return@launch
            }

            val request = wakeRequestFor(account)
            if (!wakeControlConfigured(account)) {
                _statusMessage.value = when (account.wakeMode) {
                    CodespaceWakeMode.AUTO -> "Configure the shared Worker or add a GitHub token for this Codespace."
                    CodespaceWakeMode.WORKER -> "Worker mode is selected, but the shared Worker is not configured."
                    CodespaceWakeMode.GITHUB_DIRECT -> "Direct GitHub mode is selected, but this Codespace has no GitHub token."
                }
                return@launch
            }

            _isWakingUp.value = true
            _statusMessage.value = "Checking Codespace wake method..."
            publishRouteState(
                routeState = RouteState.Waking,
                message = "Checking Codespace wake method...",
                activeAccountId = account.id,
                routeReady = false
            )

            try {
                val outcome = codespaceWakeCoordinator.ensureReady(
                    request = request
                ) { progress ->
                    _statusMessage.value = progress.message
                    publishRouteState(
                        routeState = if (progress.phase == CodespaceWakePhase.WAKING) {
                            RouteState.Waking
                        } else {
                            RouteState.Settling
                        },
                        message = progress.message,
                        activeAccountId = account.id,
                        routeReady = false
                    )
                }
                when (outcome) {
                    is CodespaceWakeOutcome.Ready -> {
                        withContext(Dispatchers.IO) { runCatching { quotaEstimates.clearConfirmedBlock(account.id) } }
                        availableWakeAt[account.id] = System.currentTimeMillis()
                        withContext(Dispatchers.IO) {
                            outcome.workerResponse?.let { response ->
                                repository.recordCodespaceHealth(
                                    accountId = account.id,
                                    routeReady = response.route_ready,
                                    quotaResetEstimateUtc = response.quota_reset_estimate_utc,
                                    retentionExpiresAt = response.retention_expires_at,
                                    message = response.message ?: "Route ready"
                                )
                            }
                            outcome.githubResponse?.let { response ->
                                repository.recordCodespaceHealth(
                                    accountId = account.id,
                                    routeReady = null,
                                    quotaResetEstimateUtc = null,
                                    retentionExpiresAt = response.retention_expires_at,
                                    message = "Codespace is ${response.state ?: "available"}; route verification is pending."
                                )
                            }
                            when (outcome.backend) {
                                WakeControlBackend.WORKER -> workerKeyFor(account.id)?.let {
                                    repository.updateApiKeyLastUsed(it.id)
                                }
                                WakeControlBackend.GITHUB_DIRECT -> githubTokenFor(account.id)?.let {
                                    repository.updateApiKeyLastUsed(it.id)
                                }
                            }
                        }
                        if (outcome.routeReady) {
                            _statusMessage.value = "Codespace route is ready."
                            publishRouteState(
                                routeState = RouteState.Ready,
                                message = "Codespace route ready",
                                activeAccountId = account.id,
                                activeProfileId = selected.profile?.id,
                                routeReady = true
                            )
                        } else {
                            _statusMessage.value = "Codespace is available. Wake alone does not verify the VPN route."
                            publishRouteState(
                                routeState = RouteState.Settling,
                                message = "Codespace available; route verification pending",
                                activeAccountId = account.id,
                                activeProfileId = selected.profile?.id,
                                routeReady = false
                            )
                        }
                        readyAccountId = account.id
                    }
                    is CodespaceWakeOutcome.Failed -> {
                        if (outcome.httpCode == 402 || outcome.workerResponse?.quota_blocked == true) {
                            withContext(Dispatchers.IO) { runCatching { quotaEstimates.recordConfirmedBlock(account.id) } }
                        }
                        withContext(Dispatchers.IO) {
                            outcome.workerResponse?.let { response ->
                                repository.recordCodespaceHealth(
                                    accountId = account.id,
                                    routeReady = response.route_ready,
                                    quotaResetEstimateUtc = response.quota_reset_estimate_utc,
                                    retentionExpiresAt = response.retention_expires_at,
                                    message = response.next_action ?: response.message ?: outcome.message
                                )
                            }
                        }
                        _statusMessage.value = "Error: ${outcome.message}"
                        publishRouteState(
                            routeState = RouteState.Error,
                            message = outcome.message,
                            activeAccountId = account.id,
                            routeReady = false
                        )
                    }
                    is CodespaceWakeOutcome.TimedOut -> {
                        _statusMessage.value = outcome.message
                        publishRouteState(
                            routeState = RouteState.Error,
                            message = outcome.message,
                            activeAccountId = account.id,
                            routeReady = false
                        )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (VpnStateRepository.state.value.tunnelState in setOf(
                        TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error
                    )
                ) {
                    _statusMessage.value = "Wake cancelled."
                    publishRouteState(
                        routeState = RouteState.Unknown,
                        message = "Wake cancelled",
                        activeAccountId = account.id,
                        routeReady = false
                    )
                }
                throw e
            } catch (e: Exception) {
                val err = "Failed: ${e.localizedMessage ?: e.javaClass.simpleName}"
                _statusMessage.value = err
                publishRouteState(
                    routeState = RouteState.Error,
                    message = err,
                    activeAccountId = account.id,
                    routeReady = false
                )
            } finally {
                _isWakingUp.value = false
            }
        }
        currentWakeJob?.invokeOnCompletion { cause ->
            val id = readyAccountId ?: return@invokeOnCompletion
            if (cause == null) viewModelScope.launch { finishAfterWake(id) }
        }
    }

    fun cancelWakeUp() {
        currentWakeJob?.cancel()
        _isWakingUp.value = false
        _statusMessage.value = "Wake cancelled."
        val activeAccId = selectedCodespaceContext().account?.id
        publishRouteState(
            routeState = RouteState.Unknown,
            message = "Wake cancelled",
            activeAccountId = activeAccId,
            routeReady = false
        )
    }

    fun startVpn(context: Context = getApplication()) {
        if (accountSwitchJob?.isActive == true) {
            _statusMessage.value = "Wait for the Codespace switch to finish."
            return
        }
        startVpnForSelection(context)
    }

    private fun startVpnForSelection(context: Context) {
        savedDataUnavailableNow()?.let { error ->
            _statusMessage.value = error
            if (vpnStartAllowed(VpnStateRepository.state.value.tunnelState)) reportVpnStartBlocked(error)
            return
        }
        if (!vpnStartAllowed(VpnStateRepository.state.value.tunnelState)) {
            _statusMessage.value = "VPN is already running or stopping."
            return
        }
        if (!isVpnCoreAvailable.value) {
            reportVpnStartBlocked(XrayCoreManager.MISSING_CORE_MESSAGE)
            return
        }
        if (configurationMutationJob?.isActive == true) {
            reportVpnStartBlocked("Wait for the current settings change to finish before starting VPN.")
            return
        }

        val selected = selectedCodespaceContext()
        val profile = selected.profile
        if (profile == null) {
            _statusMessage.value = "No active VLESS config selected."
            selected.account?.takeIf(::wakeControlConfigured)?.let { setUpAutomatically(it.id) }
            VpnStateRepository.state.update { previous ->
                previous.copy(
                    tunnelState = if (previous.tunnelState == TunnelState.Blocked) TunnelState.Blocked else TunnelState.Error,
                    message = "No active VLESS config selected."
                )
            }
            return
        }

        // The service captures traffic before any DNS/native probe or wake.
        // Its existing recovery coordinator owns direct-route and wake retries.
        routeOptimizationJob?.cancel()
        currentDelayProbeJob?.cancel()
        currentWakeJob?.cancel()
        startVpnService(profile.rawUri, context, selected.account?.id)
    }

    fun reportVpnStartBlocked(message: String) {
        _statusMessage.value = message
        VpnStateRepository.state.update { previous ->
            previous.copy(
                tunnelState = if (previous.tunnelState == TunnelState.Blocked) TunnelState.Blocked else TunnelState.Error,
                message = message
            )
        }
    }

    fun setVpnEngineMode(mode: VpnEngineMode) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing its engine.")
            return
        }
        launchConfigurationMutation(
            operation = "save VPN engine",
            mutation = { vpnEnginePreferences.setMode(mode) }
        ) { result ->
            result.onSuccess {
                _vpnEngineMode.value = mode
                _statusMessage.value = "VPN engine set to ${mode.label}."
            }
            result.onFailure {
                _statusMessage.value = "Could not save VPN engine: ${it.localizedMessage ?: it.javaClass.simpleName}"
            }
        }
    }

    fun setFastDnsEnabled(enabled: Boolean) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing Fast DNS.")
            return
        }
        launchConfigurationMutation(
            operation = "save Fast DNS",
            mutation = { vpnEnginePreferences.setFastDnsEnabled(enabled) }
        ) { result ->
            result.onSuccess {
                _fastDnsEnabled.value = enabled
                _statusMessage.value = if (enabled) {
                    "Fast DNS enabled for the next VPN connection."
                } else {
                    "Fast DNS disabled."
                }
            }
            result.onFailure {
                _statusMessage.value = "Could not save Fast DNS: ${it.localizedMessage ?: it.javaClass.simpleName}"
            }
        }
    }

    fun setIpv4OnlyEnabled(enabled: Boolean) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing IPv4-only mode.")
            return
        }
        launchConfigurationMutation(
            operation = "save IPv4-only mode",
            mutation = { vpnEnginePreferences.setIpv4OnlyEnabled(enabled) }
        ) { result ->
            result.onSuccess {
                _ipv4OnlyEnabled.value = enabled
                _statusMessage.value = if (enabled) {
                    "IPv4-only compatibility enabled for the next VPN connection."
                } else {
                    "Dual-stack VPN restored for the next connection."
                }
            }
            result.onFailure {
                _statusMessage.value = "Could not save IPv4-only mode: ${it.localizedMessage ?: it.javaClass.simpleName}"
            }
        }
    }

    fun setDpiCompatibilityEnabled(enabled: Boolean) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing DPI compatibility.")
            return
        }
        launchConfigurationMutation(
            operation = "save DPI compatibility",
            mutation = { vpnEnginePreferences.setDpiCompatibilityEnabled(enabled) }
        ) { result ->
            result.onSuccess {
                _dpiCompatibilityEnabled.value = enabled
                _statusMessage.value = if (enabled) {
                    "DPI compatibility enabled for the next VPN connection."
                } else {
                    "DPI compatibility disabled."
                }
            }
            result.onFailure {
                _statusMessage.value = "Could not save DPI compatibility: ${it.localizedMessage ?: it.javaClass.simpleName}"
            }
        }
    }

    fun setAutoRouteOptimizationEnabled(enabled: Boolean) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing route optimization.")
            return
        }
        launchConfigurationMutation(
            operation = "save automatic route optimization",
            mutation = { vpnEnginePreferences.setAutoRouteOptimizationEnabled(enabled) }
        ) { result ->
            result.onSuccess {
                _autoRouteOptimizationEnabled.value = enabled
                if (!enabled) {
                    routeOptimizationJob?.takeIf { !routeOptimizationProbeStarted }?.cancel()
                }
                _statusMessage.value = if (enabled) {
                    "Automatic phone-side route optimization enabled."
                } else {
                    "Automatic route optimization disabled."
                }
            }
            result.onFailure {
                _statusMessage.value = "Could not save route optimization: ${it.localizedMessage ?: it.javaClass.simpleName}"
            }
        }
    }

    fun setSeamlessFailoverEnabled(enabled: Boolean) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing seamless failover.")
            return
        }
        launchConfigurationMutation(
            operation = "save seamless failover",
            mutation = { vpnEnginePreferences.setSeamlessFailoverEnabled(enabled) }
        ) { result ->
            result.onSuccess {
                _seamlessFailoverEnabled.value = enabled
                _statusMessage.value = if (enabled) {
                    "Seamless phone-side route failover enabled."
                } else {
                    "Seamless route failover disabled; the selected config will be used alone."
                }
            }
            result.onFailure {
                _statusMessage.value = "Could not save seamless failover: ${it.localizedMessage ?: it.javaClass.simpleName}"
            }
        }
    }

    fun setLocalProxy(enabled: Boolean, port: Int) {
        // Route checks do not use this port, so they need not finish first.
        if (!vpnStartAllowed(VpnStateRepository.state.value.tunnelState)) {
            _statusMessage.value = "Stop VPN before changing the local proxy."
            return
        }
        launchConfigurationMutation(
            operation = "save the local proxy",
            mutation = { vpnEnginePreferences.setLocalProxy(enabled, port) }
        ) { result ->
            result.onSuccess {
                _localProxy.value = enabled to port
                _statusMessage.value = if (enabled) "Local proxy 127.0.0.1:$port opens with the next VPN connection."
                    else "Local proxy disabled."
            }
        }
    }

    fun stopVpn(context: Context = getApplication()) {
        accountSwitchJob?.cancel()
        if (VpnStateRepository.state.value.alwaysOnVpn == true) {
            _statusMessage.value = "Always-on VPN is controlled in Android VPN settings."
            return
        }
        val intent = Intent(context, G2RayVpnService::class.java).apply {
            action = G2RayVpnService.ACTION_STOP
        }
        context.startService(intent)
        _statusMessage.value = "VPN stop requested."
    }

    private fun startVpnService(profileUri: String, context: Context, accountId: String?) {
        if (!requireSavedData()) return
        val intent = Intent(context.applicationContext, G2RayVpnService::class.java).apply {
            action = G2RayVpnService.ACTION_START
            putExtra(G2RayVpnService.EXTRA_RAW_PROFILE_URI, profileUri)
            putExtra(G2RayVpnService.EXTRA_ACCOUNT_ID, accountId)
            putExtra(G2RayVpnService.EXTRA_VPN_ENGINE_MODE, vpnEngineMode.value.storageValue)
        }
        val previous = VpnStateRepository.state.value
        VpnStateRepository.state.update {
            it.copy(tunnelState = TunnelState.Starting, tunnelVerified = false,
                routeReady = false, message = "Starting VPN...")
        }
        try {
            ContextCompat.startForegroundService(context.applicationContext, intent)
            _statusMessage.value = "VPN start requested."
        } catch (error: Exception) {
            val message = "Could not start VPN: ${error.localizedMessage ?: error.javaClass.simpleName}"
            VpnStateRepository.state.update {
                if (it.tunnelState == TunnelState.Starting) {
                    it.copy(
                        tunnelState = if (previous.tunnelState == TunnelState.Blocked) TunnelState.Blocked else TunnelState.Error,
                        tunnelVerified = false, routeReady = false, message = message
                    )
                } else it
            }
            _statusMessage.value = message
        }
    }

    // Account logic
    fun saveAccount(
        id: String?,
        displayName: String,
        workerUrl: String,
        fallbackWorkerUrl: String? = null,
        codespaceName: String?,
        workerCodespaceId: String? = null,
        wakeMode: CodespaceWakeMode = CodespaceWakeMode.AUTO,
        githubToken: String = "",
        onResult: (Result<Unit>) -> Unit = {}
    ) {
        if (!userChangeAllowedNow()) {
            onResult(Result.failure(IllegalStateException(refusal("Stop VPN before changing Codespace accounts."))))
            return
        }
        val trimmedCodespace = codespaceName?.let(CodespaceProfileIdentity::nameFromInput)?.takeIf { it.isNotEmpty() }
        val trimmedName = displayName.trim().ifEmpty { trimmedCodespace?.let(CodespaceProfileIdentity::displayName).orEmpty() }
        val trimmedWorkerCodespaceId = workerCodespaceId?.trim()?.takeIf { it.isNotEmpty() && it != codespaceName?.trim() }
            ?: trimmedCodespace
        val trimmedUrl = workerUrl.trim().ifBlank { workerControlPlane.value?.workerBaseUrl.orEmpty() }
        val trimmedFallbackUrl = fallbackWorkerUrl?.trim()?.takeIf { it.isNotEmpty() }

        if (trimmedCodespace == null) {
            onResult(Result.failure(IllegalArgumentException("GitHub Codespace name is empty")))
            return
        }
        if (wakeMode == CodespaceWakeMode.GITHUB_DIRECT && githubToken.trim().isEmpty()) {
            onResult(Result.failure(IllegalArgumentException("Direct GitHub mode requires a GitHub token")))
            return
        }
        if (trimmedWorkerCodespaceId == null || !trimmedWorkerCodespaceId.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))) {
            onResult(Result.failure(IllegalArgumentException("Codespace selection name must use letters, numbers, _ or - only")))
            return
        }

        val normalizedUrl = if (trimmedUrl.isBlank()) {
            ""
        } else {
            try {
                WorkerUrlNormalizer.baseUrl(trimmedUrl)
            } catch (e: Exception) {
                onResult(Result.failure(IllegalArgumentException("Invalid Worker URL: ${e.message}")))
                return
            }
        }
        val normalizedFallbackUrl = try {
            trimmedFallbackUrl?.let(WorkerUrlNormalizer::baseUrl)
        } catch (e: Exception) {
            onResult(Result.failure(IllegalArgumentException("Invalid backup Worker URL: ${e.message}")))
            return
        }
        if (normalizedUrl.isBlank() && normalizedFallbackUrl != null) {
            onResult(Result.failure(IllegalArgumentException("Set a primary Worker URL before a backup URL")))
            return
        }
        if (normalizedFallbackUrl == normalizedUrl) {
            onResult(Result.failure(IllegalArgumentException("Backup Worker URL must be different from the primary URL")))
            return
        }

        launchConfigurationMutation(
            operation = "save Codespace account",
            mutation = {
                repository.saveAccountWithGitHubToken(
                    id = id,
                    displayName = trimmedName,
                    workerBaseUrl = normalizedUrl,
                    codespaceName = trimmedCodespace,
                    fallbackWorkerBaseUrl = normalizedFallbackUrl,
                    workerCodespaceId = trimmedWorkerCodespaceId,
                    wakeMode = wakeMode,
                    githubToken = githubToken
                ).id
            },
            onResult = { result ->
                onResult(result.map { })
                result.onSuccess(::setUpAutomatically)
            }
        )
    }

    fun setStandbyAccount(id: String?, onResult: (Result<Unit>) -> Unit) {
        if (!userChangeAllowedNow()) {
            val error = IllegalStateException(refusal("Stop VPN before changing the standby Codespace."))
            _statusMessage.value = error.message.orEmpty()
            onResult(Result.failure(error))
            return
        }
        launchConfigurationMutation("save standby Codespace", {
            if (id != null) {
                val account = repository.accounts.value.firstOrNull { it.id == id }
                    ?: error("This Codespace no longer exists.")
                val primary = repository.accounts.value.firstOrNull { it.id == repository.activeSelection.value.accountId }
                require(id != primary?.id && !account.codespaceName.orEmpty().trim()
                    .equals(primary?.codespaceName.orEmpty().trim(), ignoreCase = true)) {
                    "Choose a different Codespace as standby."
                }
                require(standbyProfileFor(account, repository.profiles.value) != null) {
                    "Import a matching TLS config for this Codespace first."
                }
            }
            vpnEnginePreferences.setStandbyAccountId(id)
        }) { result ->
            result.onSuccess { _standbyAccountId.value = id }
            onResult(result)
        }
    }

    fun deleteAccount(id: String) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing Codespace accounts.")
            return
        }
        launchConfigurationMutation(
            operation = "delete account",
            mutation = {
                val wasStandby = vpnEnginePreferences.getStandbyAccountId() == id
                repository.deleteAccount(id)
                // A failed preference cleanup must not report a committed deletion as failed.
                if (wasStandby) runCatching { vpnEnginePreferences.setStandbyAccountId(null) }
                Unit
            }
        ) { result ->
            if (result.isSuccess && _standbyAccountId.value == id) _standbyAccountId.value = null
        }
    }

    fun selectAccount(id: String) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before switching Codespaces.")
            return
        }
        launchConfigurationMutation(
            operation = "select Codespace",
            mutation = { repository.selectAccount(id) }
        ) { result ->
            if (result.isSuccess) {
                val account = repository.accounts.value.firstOrNull { it.id == id }
                _statusMessage.value = "Selected ${account?.displayName ?: "Codespace"}."
                publishRouteState(
                    routeState = RouteState.Unknown,
                    message = "Codespace selection changed",
                    activeAccountId = id,
                    routeReady = false,
                    activeProfileId = repository.activeSelection.value.profileId
                )
                configSync.refreshActiveIfDue()
            }
        }
    }

    fun saveWorkerControlPlane(
        workerUrl: String,
        fallbackWorkerUrl: String?,
        wakeSecret: String,
        onResult: (Result<Unit>) -> Unit = {}
    ) {
        if (!userChangeAllowedNow()) {
            onResult(Result.failure(IllegalStateException(refusal("Stop VPN before changing Worker settings."))))
            return
        }
        val primary = workerUrl.trim()
        val fallback = fallbackWorkerUrl?.trim()?.takeIf { it.isNotEmpty() }
        val secret = wakeSecret.trim()
        if (secret.isEmpty()) {
            onResult(Result.failure(IllegalArgumentException("Wake key is empty")))
            return
        }
        val normalizedPrimary: String
        val normalizedFallback: String?
        try {
            normalizedPrimary = WorkerUrlNormalizer.baseUrl(primary)
            normalizedFallback = fallback?.let(WorkerUrlNormalizer::baseUrl)
            require(normalizedPrimary != normalizedFallback) { "Backup Worker URL must be different from the primary URL" }
        } catch (e: Exception) {
            onResult(Result.failure(e))
            return
        }
        launchConfigurationMutation(
            operation = "save shared Worker",
            mutation = {
                repository.setWorkerControlPlane(normalizedPrimary, normalizedFallback, secret)
            }
        ) { result ->
            if (result.isSuccess) {
                _statusMessage.value = "Shared Worker control plane saved."
            }
            onResult(result)
        }
    }

    // API Key logic
    fun saveApiKey(
        id: String?,
        accountId: String,
        label: String,
        secret: String,
        enabled: Boolean,
        onResult: (Result<Unit>) -> Unit = {}
    ) {
        if (!userChangeAllowedNow()) {
            onResult(Result.failure(IllegalStateException(refusal("Stop VPN before changing wake keys."))))
            return
        }
        val trimmedLabel = label.trim()
        val trimmedSecret = secret.trim()

        if (trimmedLabel.isEmpty()) {
            onResult(Result.failure(IllegalArgumentException("Key label is empty")))
            return
        }

        if (id == null) {
            if (trimmedSecret.isEmpty()) {
                onResult(Result.failure(IllegalArgumentException("Wake Secret is empty")))
                return
            }
            launchConfigurationMutation(
                operation = "save wake key",
                mutation = {
                    repository.addApiKey(accountId, trimmedLabel, trimmedSecret, enabled)
                    Unit
                },
                onResult = onResult
            )
        } else {
            launchConfigurationMutation(
                operation = "update wake key",
                mutation = {
                    repository.updateApiKey(id, trimmedLabel, enabled, trimmedSecret.takeIf { it.isNotEmpty() })
                    Unit
                },
                onResult = onResult
            )
        }
    }

    fun deleteApiKey(id: String) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing wake keys.")
            return
        }
        launchConfigurationMutation(
            operation = "delete wake key",
            mutation = { repository.deleteApiKey(id) }
        )
    }

    fun selectApiKey(id: String) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before switching wake keys.")
            return
        }
        launchConfigurationMutation(
            operation = "select wake key",
            mutation = { repository.selectApiKey(id) }
        )
    }

    // Profiles / VLESS
    fun importProfilesText(
        accountId: String,
        input: String,
        allowUnidentifiedOrigins: Boolean = false,
        onResult: (Result<Int>) -> Unit = {}
    ) {
        if (!userChangeAllowedNow()) {
            onResult(Result.failure(IllegalStateException(refusal("Stop VPN before importing configs."))))
            return
        }
        launchConfigurationMutation(
            operation = "import configs",
            mutation = {
                val results = VlessUriParser.parseAllProfiles(input)
                require(results.isNotEmpty()) { "No valid vless:// profiles found in input" }

                val successes = results.mapIndexed { index, result ->
                    result.getOrElse { error ->
                        throw IllegalArgumentException("Config ${index + 1}: ${error.message}", error)
                    }
                }

                val expectedCodespace = repository.accounts.value
                    .firstOrNull { it.id == accountId }
                    ?.codespaceName
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                require(expectedCodespace == null || successes.all {
                    CodespaceProfileIdentity.matches(it, expectedCodespace) ||
                        (allowUnidentifiedOrigins && !CodespaceProfileIdentity.hasKnownOrigin(it))
                }) {
                    "Some selected configs do not match this Codespace. Choose the matching Codespace or deselect those configs. Nothing was imported."
                }
                repository.importProfiles(accountId, successes)
                successes.size
            },
            onResult = { result ->
                onResult(result)
                // One link is enough: the Codespace hands out its other routes for it.
                if (result.isSuccess) configSync.fetch(accountId, automatic = true)
            }
        )
    }

    fun deleteProfile(id: String) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing configs.")
            return
        }
        if (_profileDelayStates.value[id]?.testing == true) {
            _statusMessage.value = "Wait for the delay test to finish before deleting this config."
            return
        }
        launchConfigurationMutation(
            operation = "delete config",
            mutation = { repository.deleteProfile(id) }
        ) { result ->
            if (result.isSuccess) {
                _profileDelayStates.value = _profileDelayStates.value - id
            }
        }
    }

    fun deleteUnavailableProfiles() {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before changing configs.")
            return
        }
        val measurement = measurementContext.capture()
        if (measurement == null) {
            _statusMessage.value = "Connect to the tested network before deleting unavailable configs."
            return
        }
        val accountId = repository.activeSelection.value.accountId
        val ids = repository.profiles.value
            .filter { it.accountId == accountId }
            .filter {
                ProfileHealth.isUnavailableForCleanup(it, networkKey = measurement.networkKey) &&
                    _profileDelayStates.value[it.id]?.testing != true
            }
            .mapTo(linkedSetOf()) { it.id }
        if (ids.isEmpty()) {
            _statusMessage.value = "No configs have failed two consecutive delay checks."
            return
        }
        launchConfigurationMutation(
            operation = "delete unavailable configs",
            mutation = {
                checkMeasurementNetwork(measurement)
                check(repository.activeSelection.value.accountId == accountId) {
                    "Selected Codespace changed before cleanup; no configs were deleted."
                }
                repository.deleteProfiles(ids)
            }
        ) { result ->
            if (result.isSuccess) {
                _profileDelayStates.value = _profileDelayStates.value - ids
                _statusMessage.value = "Deleted ${ids.size} repeatedly unavailable configs."
            }
        }
    }

    fun selectProfile(id: String) {
        if (!userChangeAllowedNow()) {
            _statusMessage.value = refusal("Stop VPN before switching configs.")
            return
        }
        launchConfigurationMutation(
            operation = "select config",
            mutation = { repository.selectProfile(id) }
        )
    }

    /** The service lets go of the network a moment after it reports the end of the session. */
    suspend fun autoOptimizeRoutesAfterSession() {
        withTimeoutOrNull(SESSION_END_NETWORK_WAIT_MS) { measurementContext.changes().filterNotNull().first() }
        autoOptimizeRoutesIfNeeded()
    }

    fun autoOptimizeRoutesIfNeeded() {
        if (!requireSavedData()) return
        val networkKey = measurementContext.currentKey() ?: return
        val selection = repository.activeSelection.value
        val accountId = selection.accountId ?: return
        val account = repository.accounts.value.firstOrNull { it.id == accountId } ?: return
        val accountProfileCount = repository.profiles.value.count { it.accountId == accountId }
        val now = System.currentTimeMillis()
        val busy = currentWakeJob?.isActive == true ||
            accountSwitchJob?.isActive == true ||
            configurationMutationJob?.isActive == true ||
            currentDelayProbeJob?.isActive == true ||
            routeOptimizationJob?.isActive == true
        val lastAttemptAt = try {
            vpnEnginePreferences.getLastRouteOptimizationAttemptAt(accountId, networkKey)
        } catch (_: Exception) {
            _statusMessage.value = "Automatic route scan paused: its saved scan history could not be read."
            return
        }
        if (!shouldAutoOptimizeRoutes(
                enabled = autoRouteOptimizationEnabled.value,
                lastAttemptAt = lastAttemptAt,
                now = now,
                routeWasReady = VpnStateRepository.state.value.routeReady || account.lastRouteReady == true ||
                    hasOptimizationReadinessEvidence(
                        availableWakeAt[accountId],
                        repository.profiles.value.filter { it.accountId == accountId },
                        now,
                        networkKey,
                        VpnStateRepository.lastVerifiedSession?.takeIf { it.first == accountId }?.second
                    ),
                profileCount = accountProfileCount,
                tunnelState = VpnStateRepository.state.value.tunnelState,
                busy = busy,
                availableWakeAt = availableWakeAt[accountId]
            )
        ) {
            return
        }
        launchRouteOptimization(accountId = accountId, manual = false)
    }

    fun optimizeRoutes() {
        if (!requireStableCommandSettings()) return
        if (!isVpnCoreAvailable.value) {
            _statusMessage.value = XrayCoreManager.MISSING_CORE_MESSAGE
            return
        }
        if (!optionalRouteTestsAllowed(VpnStateRepository.state.value.tunnelState)) {
            _statusMessage.value = "Stop VPN before optimizing routes."
            return
        }
        if (currentDelayProbeJob?.isActive == true) {
            _statusMessage.value = "Wait for the real-delay test to finish before optimizing routes."
            return
        }
        val accountId = repository.activeSelection.value.accountId
        if (accountId == null) {
            _statusMessage.value = "Select a Codespace before optimizing routes."
            return
        }
        launchRouteOptimization(accountId = accountId, manual = true)
    }

    private fun launchRouteOptimization(accountId: String, manual: Boolean) {
        if (routeOptimizationJob?.isActive == true) {
            if (manual) _statusMessage.value = "Route optimization is already running."
            return
        }
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (!manual) delay(AUTO_ROUTE_OPTIMIZATION_START_DELAY_MS)
            if (repository.activeSelection.value.accountId != accountId) return@launch
            if (!optionalRouteTestsAllowed(VpnStateRepository.state.value.tunnelState)) {
                return@launch
            }

            _isRouteOptimizing.value = true
            routeOptimizationProbeStarted = true
            try {
                runRouteOptimization(accountId, manual)
            } catch (cancelled: CancellationException) {
                forgetRouteOptimizationAttempt(accountId)
                throw cancelled
            } catch (error: Exception) {
                forgetRouteOptimizationAttempt(accountId)
                clearInterruptedDelayTests(
                    ids = repository.profiles.value.filter { it.accountId == accountId }.map { it.id },
                    message = "Route optimization was interrupted; saved health was preserved."
                )
                _statusMessage.value = "Route optimization failed safely: ${error.localizedMessage ?: error.javaClass.simpleName}"
            }
        }
        routeOptimizationJob = job
        routeOptimizationManual = manual
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                clearInterruptedDelayTests(
                    ids = repository.profiles.value.filter { it.accountId == accountId }.map { it.id },
                    message = "Route optimization interrupted; saved health was preserved."
                )
            }
            if (routeOptimizationJob === job) {
                routeOptimizationJob = null
                routeOptimizationProbeStarted = false
                _isRouteOptimizing.value = false
            } else if (routeOptimizationJob == null) {
                routeOptimizationProbeStarted = false
                _isRouteOptimizing.value = false
            }
        }
        job.start()
    }

    /** A scan that a connection cut short has sorted nothing, so the next chance must not wait. */
    private suspend fun forgetRouteOptimizationAttempt(accountId: String) = withContext(NonCancellable + Dispatchers.IO) {
        runCatching { vpnEnginePreferences.setLastRouteOptimizationAttemptAt(accountId, 0L) }
    }

    private suspend fun runRouteOptimization(accountId: String, manual: Boolean) {
        val measurement = requireMeasurementNetwork()
        val networkKey = measurement.networkKey
        val selection = repository.activeSelection.value
        val storedProfiles = repository.profiles.value.filter { it.accountId == accountId }
        val codespace = repository.accounts.value.firstOrNull { it.id == accountId }?.codespaceName?.trim().orEmpty()
        val parsedProfiles = storedProfiles.mapNotNull { stored ->
            // The VPN refuses configs of another Codespace, which remain after the account got a new one.
            VlessUriParser.parse(stored.rawUri).getOrNull()
                ?.takeUnless { codespace.isNotEmpty() && CodespaceProfileIdentity.conflictsWith(it, codespace) }
                ?.let { stored to it }
        }
        val validIds = parsedProfiles.mapTo(hashSetOf()) { it.first.id }
        val invalidProfiles = if (manual) storedProfiles.filterNot { it.id in validIds } else emptyList()
        if (parsedProfiles.isEmpty()) {
            _statusMessage.value = "No valid configs are available for route optimization."
            return
        }

        if (!manual) {
            val selected = parsedProfiles.firstOrNull { it.first.id == selection.profileId }
                ?: parsedProfiles.first()
            _statusMessage.value = "Checking saved routes before automatic optimization..."
            val ranked = parsedProfiles.sortedWith(
                compareBy<Pair<StoredG2RayProfile, G2RayProfile>> { ProfileHealth.rank(it.first, networkKey = networkKey) }
                    .thenBy { ProfileHealth.delaySortValue(it.first, networkKey = networkKey) }
            ).map { it.second }
            val guards = measureQuickProfiles(optimizationGuardCandidates(selected.second, ranked), measurement = measurement)
            if (guards.none { it.success && it.medianMs?.let { ms -> ms in 1..9999 } == true }) {
                _statusMessage.value =
                    "Automatic route optimization postponed because none of the checked Codespace routes responded."
                return
            }
        }

        // An unavailable startup route is not a completed discovery attempt.
        // Start the heavy-scan cooldown only after the readiness guard passes.
        withContext(Dispatchers.IO) {
            checkMeasurementNetwork(measurement)
            vpnEnginePreferences.setLastRouteOptimizationAttemptAt(accountId, System.currentTimeMillis(), networkKey)
        }
        _statusMessage.value = "Discovering Codespaces routes from the phone network..."
        val (generatedProfiles, edgeDistances) = withContext(Dispatchers.IO) {
            val profiles = parsedProfiles.map { it.second }
            val targets = discoveryTargets(profiles)
            val discovered = routeCandidateDiscovery.discover(
                targets, measurement, hints = vpnEnginePreferences.edgeHints(targets.keys)
            )
            checkMeasurementNetwork(measurement)
            // A plain connect is nearly free and takes away the edges this network cannot reach,
            // so the real tests below go to the nearest ones first.
            val distances = measureEdgeDistances(profiles + edgesOf(profiles, discovered))
            checkMeasurementNetwork(measurement)
            val reachable = nearestCandidates(discovered, distances)
            generateRouteCandidates(profiles, reachable,
                limit = if (manual) reachable.size * 2 else MAX_GENERATED_ROUTE_PROBES) to distances
        }

        val now = System.currentTimeMillis()
        val orderedExisting = parsedProfiles.sortedWith(
            compareBy<Pair<StoredG2RayProfile, G2RayProfile>> {
                if (it.first.id == selection.profileId) 0 else 1
            }.thenBy { ProfileHealth.rank(it.first, now, networkKey) }
                .thenBy { ProfileHealth.delaySortValue(it.first, now, networkKey) }
                .thenBy { it.first.createdAt }
        )
        val probes = routeOptimizationProbes(orderedExisting, generatedProfiles, manual)
        if (probes.isEmpty()) {
            _statusMessage.value = "No bounded route candidates were available to verify."
            return
        }

        val testedIds = probes.mapNotNull { it.stored?.id }
        _profileDelayStates.value = _profileDelayStates.value +
            testedIds.associateWith { ProfileDelayState(testing = true) }
        _statusMessage.value = "Verifying ${probes.size} routes through libXray from this phone..."
        val profilesToMeasure = probes.map { it.profile }
        val summaries = if (manual) {
            withWarmDelays(profilesToMeasure, measureRepeatedProfiles(profilesToMeasure, measurement), measurement)
        } else {
            val quick = withWarmDelays(
                profilesToMeasure, measureQuickProfiles(profilesToMeasure, measurement = measurement), measurement
            )
            val finalists = optimizationConfirmationCandidates(
                parsedProfiles.firstOrNull { it.first.id == selection.profileId }?.second,
                profilesToMeasure.zip(quick), edgeDistances
            )
            val confirmed = measureRepeatedProfiles(finalists, measurement)
            val confirmationByRoute = finalists.map(VlessUriParser::semanticRouteKey).zip(confirmed).toMap()
            profilesToMeasure.zip(quick).map { (profile, summary) ->
                confirmationByRoute[VlessUriParser.semanticRouteKey(profile)]?.copy(warmMs = summary.warmMs) ?: summary
            }
        }
        val delayMeasuredAt = System.currentTimeMillis()
        val measured = probes.zip(summaries)
        val successful = measured.filter { (_, summary) ->
            summary.success && summary.medianMs?.let { it in 1..9999 } == true
        }

        if (successful.isEmpty()) {
            measured.forEach { (probe, summary) ->
                probe.stored?.let { stored ->
                    _profileDelayStates.value = _profileDelayStates.value + (
                        stored.id to ProfileDelayState(
                            testing = false,
                            error = summary.error ?: "Route unavailable; saved health was preserved.",
                            testedAt = System.currentTimeMillis(),
                            networkKey = networkKey
                        )
                    )
                }
            }
            _statusMessage.value =
                "No route passed from this phone. Saved configs and health were left unchanged; wake the Codespace and retry."
            return
        }

        val generatedSuccesses = generatedRoutesToKeep(measured.map { (probe, summary) ->
            Triple(probe.profile, summary, probe.generated)
        }, edgeDistances)
        val idsBeforeImport = repository.profiles.value.mapTo(hashSetOf()) { it.id }
        val importedGenerated = withContext(Dispatchers.IO) {
            checkMeasurementNetwork(measurement)
            repository.importProfiles(accountId, generatedSuccesses)
        }
        val generatedByUri = importedGenerated.associateBy { it.rawUri.trim() }
        val measuredStored = measured.mapNotNull { (probe, summary) ->
            val stored = probe.stored ?: generatedByUri[probe.profile.rawUri.trim()]
            stored?.let { Triple(it, probe.profile, summary) }
        }.distinctBy { it.first.id }

        val performanceNow = System.currentTimeMillis()
        fun persistedPerformance(stored: StoredG2RayProfile) =
            ProfileHealth.freshPerformance(stored, performanceNow, networkKey)
        val effectivePerformance = measuredStored.mapNotNull { (stored, _, _) ->
            persistedPerformance(stored)?.let { stored.id to it }
        }.toMap().toMutableMap()
        val performanceLimit = if (manual) {
            MAX_MANUAL_THROUGHPUT_PROBES
        } else {
            MAX_AUTO_THROUGHPUT_PROBES
        }
        val selectedTransport = storedProfiles.firstOrNull { it.id == selection.profileId }?.transport
        val untested = measuredStored
            .filter { (_, _, summary) -> routeIsConfirmed(summary) }
            .filter { (stored, _, _) -> manual || selectedTransport == null || stored.transport == selectedTransport }
            .filterNot { (stored, _, _) ->
                !manual && stored.hasRecentFailedDownload(performanceNow, networkKey, DOWNLOAD_FAILURE_COOLDOWN_MS)
            }
            .filter { (stored, _, _) -> manual || persistedPerformance(stored) == null }
        val performanceTargets = transferTestOrder(untested, selection.profileId, edgeDistances)
            .take(performanceLimit + MAX_FAILED_THROUGHPUT_PROBES)
        val measuredPerformance = linkedMapOf<String, RoutePerformanceSummary>()
        val measuredPerformanceAt = linkedMapOf<String, Long>()
        if (performanceTargets.isNotEmpty()) {
            val performanceManager = routeProbeManagerFactory(manual)
            for ((index, target) in performanceTargets.withIndex()) {
                // An edge can answer small requests fastest and still lose downloads. Such a route
                // must not use up the test of a good one.
                val failed = measuredPerformance.values.count { !it.success }
                if (index - failed >= performanceLimit) break
                val (stored, profile, _) = target
                _statusMessage.value = "Measuring real transfer ${index + 1}/" +
                    "${minOf(performanceTargets.size, performanceLimit + failed)} on ${stored.displayName}..."
                val result = try {
                    withContext(Dispatchers.IO) {
                        checkMeasurementNetwork(measurement)
                        performanceManager.measureRoutePerformance(
                            profile = profile,
                            datDir = getApplication<Application>().filesDir.absolutePath,
                            dpiCompatibilityEnabled = dpiCompatibilityEnabled.value
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    RoutePerformanceSummary(false, error = error.localizedMessage ?: error.javaClass.simpleName)
                }
                checkMeasurementNetwork(measurement)
                measuredPerformance[stored.id] = result
                measuredPerformanceAt[stored.id] = System.currentTimeMillis()
                effectivePerformance[stored.id] = result
            }
        }

        // If others answered over an open connection, a route without that result failed there. Its
        // earlier time would keep it at the top.
        val warmTested = measuredStored.any { it.third.warmMs != null }
        val updates = measuredStored.mapNotNull { (stored, profile, summary) ->
            val delayMs = summary.medianMs?.takeIf { summary.success && it in 1..9999 }
            val performance = measuredPerformance[stored.id]
            val preserveFreshAccurateHistory = summary.totalSamples < 3 && delayMs != null &&
                stored.lastDelaySampleCount >= 3 &&
                stored.lastDelaySuccessfulSamples * 2 >= stored.lastDelaySampleCount &&
                ProfileHealth.isDelayFresh(stored, networkKey = networkKey)
            if (preserveFreshAccurateHistory && performance == null) return@mapNotNull null
            ProfileDelayUpdate(
                id = stored.id,
                success = delayMs != null,
                delayMs = if (preserveFreshAccurateHistory) stored.lastDelayMs else delayMs,
                error = if (delayMs == null) summary.error ?: "Delay test failed" else summary.error,
                p95Ms = if (preserveFreshAccurateHistory) stored.lastDelayP95Ms else summary.p95Ms,
                jitterMs = if (preserveFreshAccurateHistory) stored.lastDelayJitterMs else summary.jitterMs,
                successfulSamples = if (preserveFreshAccurateHistory) {
                    stored.lastDelaySuccessfulSamples
                } else {
                    summary.successfulSamples
                },
                sampleCount = if (preserveFreshAccurateHistory) stored.lastDelaySampleCount else summary.totalSamples,
                downloadBps = performance?.downloadBps,
                uploadBps = performance?.uploadBps,
                throughputTestedAt = measuredPerformanceAt[stored.id],
                throughputError = performance?.error,
                delayTestedAt = if (preserveFreshAccurateHistory) stored.lastDelayTestedAt else delayMeasuredAt,
                networkKey = networkKey,
                edgeMs = edgeMs(profile, edgeDistances),
                warmMs = summary.warmMs ?: 0L.takeIf { warmTested && summary.success }
            )
        } + invalidProfiles.map { profile ->
            ProfileDelayUpdate(
                id = profile.id, success = false, delayMs = null, error = "Invalid config",
                delayTestedAt = delayMeasuredAt, networkKey = networkKey
            )
        }
        withContext(Dispatchers.IO) {
            checkMeasurementNetwork(measurement)
            repository.recordProfileDelays(updates)
        }

        val statuses = measuredStored.associate { (stored, _, summary) ->
            val delayMs = summary.medianMs?.takeIf { summary.success && it in 1..9999 }
            stored.id to ProfileDelayState(
                delayMs = delayMs, p95Ms = summary.p95Ms, jitterMs = summary.jitterMs,
                successfulSamples = summary.successfulSamples, sampleCount = summary.totalSamples,
                error = if (delayMs == null) summary.error ?: "Delay test failed" else null,
                testedAt = delayMeasuredAt, networkKey = networkKey
            )
        }
        _profileDelayStates.value = _profileDelayStates.value + statuses + invalidProfiles.associate {
            it.id to ProfileDelayState(error = "Invalid config", testedAt = delayMeasuredAt, networkKey = networkKey)
        }

        val addedCount = importedGenerated.count { it.id !in idsBeforeImport }
        val manualResult = "Checked ${parsedProfiles.size}/${storedProfiles.size} saved configs and " +
            "${generatedProfiles.size} new routes. ${summaries.count(::routeIsConfirmed)} passed repeated checks" +
            (if (addedCount > 0) "; added $addedCount" else "") +
            (if (invalidProfiles.isNotEmpty()) "; ${invalidProfiles.size} invalid kept" else "") +
            ". Sorted from best to worst. "
        if (manual && !autoRouteOptimizationEnabled.value) {
            _statusMessage.value = manualResult + "Selection unchanged."
            return
        }

        val chosen = automaticRouteChoice(
            measuredStored, selection.profileId, selectedTransport, effectivePerformance,
            System.currentTimeMillis(), networkKey, edgeDistances
        )
        if (chosen != null && chosen.id != selection.profileId) {
            val applied = withContext(Dispatchers.IO) {
                checkMeasurementNetwork(measurement)
                repository.selectMeasuredProfile(chosen, selection)
            }
            if (!applied) {
                _statusMessage.value = "Route or account changed during optimization. Kept your selection."
                return
            }
        }
        val selectedDelay = statuses[chosen?.id]?.delayMs
        if (manual) {
            _statusMessage.value = manualResult + when (chosen?.id) {
                null -> "Selection unchanged: no route passed all checks."
                selection.profileId -> "Kept ${chosen.displayName}."
                else -> "Selected ${chosen.displayName}."
            }
            return
        }
        _statusMessage.value = buildString {
            append("Route optimization verified ${successful.size}/${probes.size} configs")
            append(", consistency-confirmed ${summaries.count(::routeIsConfirmed)}/${probes.size}")
            if (addedCount > 0) append(", added $addedCount")
            if (measuredPerformance.isNotEmpty()) {
                append(", transfer-tested ${measuredPerformance.values.count { it.success }}/${measuredPerformance.size}")
            }
            if (chosen != null) {
                append(if (chosen.id == selection.profileId) ", kept " else ", selected ")
                append(chosen.displayName)
                selectedDelay?.let { append(" (${it} ms)") }
            } else if (measuredStored.none { routeIsConfirmed(it.third) }) {
                append(", selection unchanged: no route passed repeated checks")
            } else {
                append(", selection unchanged: no eligible route passed the transfer and transport checks")
            }
            append('.')
        }
    }

    /** Adds the time that a request takes once the VPN is connected to every route that works. */
    private suspend fun withWarmDelays(
        profiles: List<G2RayProfile>, summaries: List<XrayDelaySummary>, measurement: RouteMeasurementContext.Snapshot
    ): List<XrayDelaySummary> {
        val working = profiles.zip(summaries).filter { it.second.success }.map { it.first }
        if (working.isEmpty()) return summaries
        _statusMessage.value = "Comparing ${working.size} routes over open connections..."
        checkMeasurementNetwork(measurement)
        val warm = measureWarmDelays(working)
        checkMeasurementNetwork(measurement)
        return profiles.zip(summaries) { profile, summary -> summary.copy(warmMs = warm[WarmDelay.key(profile)]) }
    }

    private suspend fun measureRepeatedProfiles(
        profiles: List<G2RayProfile>, measurement: RouteMeasurementContext.Snapshot
    ): List<XrayDelaySummary> {
        if (profiles.isEmpty()) return emptyList()
        val manager = routeProbeManagerFactory(false)
        val datDir = getApplication<Application>().filesDir.absolutePath
        val dpi = dpiCompatibilityEnabled.value
        return buildList {
            for (chunk in profiles.chunked(5)) {
                _statusMessage.value = "Checking response consistency: $size/${profiles.size} routes..."
                val results = withContext(Dispatchers.IO) {
                    checkMeasurementNetwork(measurement)
                    manager.measureDelaySummaryBatch(chunk, datDir, dpiCompatibilityEnabled = dpi,
                        checkActive = { coroutineContext.ensureActive(); checkMeasurementNetwork(measurement) })
                }
                checkMeasurementNetwork(measurement)
                check(results.size == chunk.size) { "Incomplete route measurements" }
                addAll(results)
            }
        }
    }

    private suspend fun measureQuickProfiles(
        profiles: List<G2RayProfile>,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null,
        measurement: RouteMeasurementContext.Snapshot
    ): List<XrayDelaySummary> {
        if (profiles.isEmpty()) return emptyList()
        val manager = routeProbeManagerFactory(false)
        val datDir = getApplication<Application>().filesDir.absolutePath
        return buildList {
            var completed = 0
            profiles.chunked(5).forEach { chunk ->
                val batch = try {
                    withContext(Dispatchers.IO) {
                        manager.measureDelayQuickBatch(
                            profiles = chunk,
                            datDir = datDir,
                            dpiCompatibilityEnabled = dpiCompatibilityEnabled.value,
                            checkActive = { coroutineContext.ensureActive(); checkMeasurementNetwork(measurement) }
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A malformed/older AAR or a native invocation failure
                    // must fall through to the established one-profile path.
                    null
                }
                if (batch != null && batch.size == chunk.size) {
                    // Failed items are retried against independent endpoints
                    // inside the batch helper. Keeping those retries concurrent
                    // avoids a long per-config timeout tail.
                    addAll(batch)
                } else {
                    chunk.forEach { profile ->
                        val summary = try {
                            withContext(Dispatchers.IO) {
                                checkMeasurementNetwork(measurement)
                                manager.measureDelayQuick(
                                    profile = profile,
                                    datDir = datDir,
                                    dpiCompatibilityEnabled = dpiCompatibilityEnabled.value,
                                    checkActive = { coroutineContext.ensureActive(); checkMeasurementNetwork(measurement) }
                                )
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            failedDelaySummary(error.localizedMessage ?: error.javaClass.simpleName)
                        }
                        add(summary)
                    }
                }
                checkMeasurementNetwork(measurement)
                completed += chunk.size
                onProgress?.invoke(completed, profiles.size)
            }
        }
    }

    private fun requireMeasurementNetwork(): RouteMeasurementContext.Snapshot = measurementContext.capture()
        ?: throw IOException("Network is not ready for route measurements; retry shortly.")

    private fun checkMeasurementNetwork(expected: RouteMeasurementContext.Snapshot) {
        if (!measurementContext.isCurrent(expected)) {
            throw IOException("Physical network changed during the route test; refresh on the current network.")
        }
    }

    fun measureProfileDelay(profileId: String) {
        if (!requireStableCommandSettings()) return
        if (currentDelayProbeJob?.isActive == true || routeOptimizationJob?.isActive == true) {
            _statusMessage.value = "Wait for the current route test to finish."
            return
        }
        if (!optionalRouteTestsAllowed(VpnStateRepository.state.value.tunnelState)) {
            _profileDelayStates.value = _profileDelayStates.value + (
                profileId to ProfileDelayState(
                    error = "Stop VPN before running real-delay test.",
                    testedAt = System.currentTimeMillis()
                )
            )
            return
        }

        val stored = profiles.value.firstOrNull { it.id == profileId }
        if (stored == null) {
            _profileDelayStates.value = _profileDelayStates.value + (
                profileId to ProfileDelayState(error = "Profile not found", testedAt = System.currentTimeMillis())
            )
            return
        }

        if (_profileDelayStates.value[profileId]?.testing == true) {
            return
        }

        val measurement = measurementContext.capture()
        if (measurement == null) {
            _statusMessage.value = "Network is not ready for route measurements; retry shortly."
            return
        }
        val networkKey = measurement.networkKey

        _profileDelayStates.value = _profileDelayStates.value + (profileId to ProfileDelayState(testing = true))

        val delayJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var completed = false
            try {
                val summary = try {
                    withContext(Dispatchers.IO) {
                        checkMeasurementNetwork(measurement)
                        val profile = VlessUriParser.parse(stored.rawUri).getOrThrow()
                        routeProbeManagerFactory(false).measureDelaySummary(
                            profile = profile,
                            datDir = getApplication<Application>().filesDir.absolutePath,
                            dpiCompatibilityEnabled = dpiCompatibilityEnabled.value,
                            checkActive = { coroutineContext.ensureActive(); checkMeasurementNetwork(measurement) }
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failedDelaySummary(error.localizedMessage ?: error.javaClass.simpleName)
                }
                checkMeasurementNetwork(measurement)
                val cleanDelay = summary.medianMs?.takeIf { summary.success && it in 1..9999 }
                val error = if (cleanDelay != null) null else (summary.error ?: "Delay test failed")

                val persistenceError = try {
                    withContext(Dispatchers.IO) {
                        checkMeasurementNetwork(measurement)
                        repository.recordProfileDelay(
                            id = profileId,
                            success = cleanDelay != null,
                            delayMs = cleanDelay,
                            error = error,
                            p95Ms = summary.p95Ms,
                            jitterMs = summary.jitterMs,
                            successfulSamples = summary.successfulSamples,
                            sampleCount = summary.totalSamples,
                            networkKey = networkKey
                        )
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error
                }
                if (persistenceError != null) {
                    _statusMessage.value = persistenceError.localizedMessage ?: "Failed to save delay result."
                }

                _profileDelayStates.value = _profileDelayStates.value + (
                    profileId to ProfileDelayState(
                        testing = false,
                        delayMs = cleanDelay,
                        p95Ms = summary.p95Ms,
                        jitterMs = summary.jitterMs,
                        successfulSamples = summary.successfulSamples,
                        sampleCount = summary.totalSamples,
                        error = error,
                        testedAt = System.currentTimeMillis(),
                        networkKey = networkKey
                    )
                )
                completed = true
            } catch (error: IOException) {
                _statusMessage.value = error.localizedMessage ?: "Route measurement was interrupted."
            } finally {
                if (!completed) {
                    clearInterruptedDelayTests(
                        ids = listOf(profileId),
                        message = "Delay test interrupted; run it again when ready."
                    )
                }
            }
        }
        currentDelayProbeJob = delayJob
        delayJob.invokeOnCompletion { cause ->
            if (currentDelayProbeJob === delayJob) currentDelayProbeJob = null
            if (cause != null) {
                clearInterruptedDelayTests(
                    ids = listOf(profileId),
                    message = "Delay test interrupted; run it again when ready."
                )
            }
        }
        delayJob.start()
    }

    fun refreshActiveCodespaceDelays() {
        if (!requireStableCommandSettings()) return
        if (currentDelayProbeJob?.isActive == true || routeOptimizationJob?.isActive == true) {
            _statusMessage.value = "Wait for the current route test to finish."
            return
        }
        if (!optionalRouteTestsAllowed(VpnStateRepository.state.value.tunnelState)) {
            _statusMessage.value = "Stop VPN before refreshing real delays."
            return
        }
        // A WhileSubscribed UI cache can still describe the previous account.
        val candidates = rankedCodespaceProfiles(
            repository.profiles.value,
            repository.activeSelection.value.accountId,
            measurementContext.currentKey()
        )
        if (candidates.isEmpty()) {
            _statusMessage.value = "No configs are saved for this Codespace."
            return
        }
        val pending = candidates.filter { _profileDelayStates.value[it.id]?.testing != true }
        if (pending.isEmpty()) {
            _statusMessage.value = "A delay scan is already running for these configs."
            return
        }
        val measurement = measurementContext.capture()
        if (measurement == null) {
            _statusMessage.value = "Network is not ready for route measurements; retry shortly."
            return
        }
        val networkKey = measurement.networkKey
        pending.forEach { stored ->
            _profileDelayStates.value = _profileDelayStates.value + (stored.id to ProfileDelayState(testing = true))
        }

        val delayJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var completed = false
            var failureMessage: String? = null
            try {
                _statusMessage.value = "Pinging ${pending.size} configs..."
                val summariesById = linkedMapOf<String, XrayDelaySummary>()
                val validProfiles = mutableListOf<Pair<StoredG2RayProfile, G2RayProfile>>()

                pending.forEach { stored ->
                    runCatching { VlessUriParser.parse(stored.rawUri).getOrThrow() }
                        .onSuccess { profile -> validProfiles += stored to profile }
                        .onFailure { error ->
                            summariesById[stored.id] = failedDelaySummary(
                                error.localizedMessage ?: error.javaClass.simpleName
                            )
                        }
                }

                val validSummaries = measureQuickProfiles(
                    profiles = validProfiles.map { it.second },
                    measurement = measurement,
                    onProgress = { done, total ->
                        _statusMessage.value = "Pinging $done/$total configs..."
                    }
                )
                validProfiles.forEachIndexed { index, storedProfile ->
                    summariesById[storedProfile.first.id] = validSummaries.getOrNull(index)
                        ?: failedDelaySummary("No delay result was returned for this config")
                }

                // Never use a keyed lookup that can throw here. A partial native
                // response must become a visible per-config failure, not a
                // cancelled coroutine that leaves the button stuck.
                val results = pending.map { stored ->
                    stored to (summariesById[stored.id]
                        ?: failedDelaySummary("No delay result was returned for this config"))
                }

                val updates = results.map { (stored, summary) ->
                    val delay = summary.medianMs?.takeIf { summary.success && it in 1..9999 }
                    ProfileDelayUpdate(
                        id = stored.id,
                        success = delay != null,
                        delayMs = delay,
                        error = if (delay == null) summary.error ?: "Delay test failed" else null,
                        p95Ms = summary.p95Ms,
                        jitterMs = summary.jitterMs,
                        successfulSamples = summary.successfulSamples,
                        sampleCount = summary.totalSamples,
                        networkKey = networkKey
                    )
                }
                val persistenceError = try {
                    withContext(Dispatchers.IO) {
                        checkMeasurementNetwork(measurement)
                        repository.recordProfileDelays(updates)
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error
                }
                val persistenceFailures = if (persistenceError == null) 0 else results.size

                results.forEachIndexed { index, (stored, summary) ->
                    val delay = summary.medianMs?.takeIf { summary.success && it in 1..9999 }
                    val error = if (delay == null) summary.error ?: "Delay test failed" else null
                    _profileDelayStates.value = _profileDelayStates.value + (
                        stored.id to ProfileDelayState(
                            testing = false,
                            delayMs = delay,
                            p95Ms = summary.p95Ms,
                            jitterMs = summary.jitterMs,
                            successfulSamples = summary.successfulSamples,
                            sampleCount = summary.totalSamples,
                            error = error,
                            testedAt = System.currentTimeMillis(),
                            networkKey = networkKey
                        )
                    )
                    _statusMessage.value = "Checked ${index + 1}/${results.size} configs."
                }
                val successful = results.count { (_, summary) ->
                    summary.success && summary.medianMs?.let { it in 1..9999 } == true
                }
                _statusMessage.value = delayScanCompletionMessage(
                    total = results.size,
                    persistenceFailures = persistenceFailures,
                    successful = successful
                )
                completed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failureMessage = "Ping all failed: ${error.localizedMessage ?: error.javaClass.simpleName}"
                _statusMessage.value = failureMessage.orEmpty()
            } finally {
                if (!completed) {
                    clearInterruptedDelayTests(
                        ids = pending.map { it.id },
                        message = failureMessage ?: "Ping all was interrupted; try again.",
                    )
                }
            }
        }
        currentDelayProbeJob = delayJob
        delayJob.invokeOnCompletion { cause ->
            if (currentDelayProbeJob === delayJob) currentDelayProbeJob = null
            if (cause != null) {
                clearInterruptedDelayTests(
                    ids = pending.map { it.id },
                    message = "Delay scan interrupted; refresh the configs to try again."
                )
            }
            if (cause == null) viewModelScope.launch { autoOptimizeRoutesIfNeeded() }
        }
        delayJob.start()
    }

    private fun clearInterruptedDelayTests(ids: Collection<String>, message: String) {
        _profileDelayStates.value = clearInterruptedDelayStates(
            states = _profileDelayStates.value,
            ids = ids.toSet(),
            message = message,
            testedAt = System.currentTimeMillis()
        )
    }
}
