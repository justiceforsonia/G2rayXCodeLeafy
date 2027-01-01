package com.g2ray.client.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.g2ray.client.BuildConfig
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.model.AppConnectionState
import com.g2ray.client.model.ActiveVpnEngine
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.RouteState
import com.g2ray.client.model.StoredG2RayProfile
import com.g2ray.client.model.TunnelTrafficSource
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnEngineMode
import com.g2ray.client.model.VpnEngineSelector
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.network.CodespaceWakeCoordinator
import com.g2ray.client.network.CodespaceWakeOutcome
import com.g2ray.client.network.CodespaceWakeRequest
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceOutcome
import com.g2ray.client.network.GitHubNetwork
import com.g2ray.client.model.CodespaceWakeMode
import com.g2ray.client.network.GitHubStartProvenance
import com.g2ray.client.network.confirmsRunningSession
import com.g2ray.client.network.confirmsStoppedCodespace
import com.g2ray.client.network.MAX_WAKE_RETRY_DELAY_MS
import com.g2ray.client.network.RouteEndpoint
import com.g2ray.client.network.RouteMeasurementContext
import com.g2ray.client.network.WakeBackendSelector
import com.g2ray.client.network.WakeControlBackend
import com.g2ray.client.network.WakeRetryCooldown
import com.g2ray.client.network.WorkerNetwork
import com.g2ray.client.network.WorkerRouteCoordinator
import com.g2ray.client.network.awaitWakeRetryDelay
import com.g2ray.client.network.interruptibleDnsLookup
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.parser.CodespaceProfileIdentity
import com.g2ray.client.ui.ProfileHealth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.buffer
import okio.source
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.random.Random

internal class TunnelLifecycleGuard {
    private var generation = 0L

    @Synchronized
    fun begin(): Long {
        generation += 1
        return generation
    }

    @Synchronized
    fun invalidate(): Long {
        generation += 1
        return generation
    }

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation
}

internal enum class NetworkHandoffAction {
    Ignore,
    Defer,
    VerifyRoute,
    RecoverCore
}

internal enum class AppResumeAction {
    QueueRestart,
    KeepAlive,
    VerifyRoute,
    RecoverCore,
    RestartTunnel
}

internal enum class RouteReverifyReason {
    ActiveStall,
    IdleTraffic,
    DeviceWake
}

internal data class SessionProfileHealth(
    val consecutiveFailures: Int = 0,
    val lastAttemptSucceeded: Boolean = false,
    val lastSuccessLatencyMs: Long? = null,
    val observedAtMs: Long = 0L
)

internal data class ActiveStallWindow(
    val lastRxBytes: Long,
    val lastTxBytes: Long,
    val lastRxPackets: Long,
    val lastTxPackets: Long,
    val txBytesAtLastRxProgress: Long,
    val txPacketsAtLastRxProgress: Long,
    val lastRxProgressAtMs: Long,
    val firstUnansweredTxAtMs: Long? = null
)

class G2RayVpnService : VpnService() {

    private val tunKeeper by lazy { TunKeeper(this) }

    @Volatile
    private var vpnInterface: ParcelFileDescriptor? = null
        set(value) {
            field = value
            tunKeeper.hold(value, vpnInterfaceShape)
        }
    private var vpnInterfaceShape = ""
    private var vpnInterfaceIpv4Only: Boolean? = null
    private var vpnInterfaceFastDns: Boolean? = null
    private val lifecycleGuard = TunnelLifecycleGuard()
    @Volatile
    private var activeLifecycleToken = 0L
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleOperationMutex = Mutex()
    private var startJob: Job? = null
    @Volatile private var startupWake: Deferred<Boolean>? = null
    private var cleanupJob: Job? = null
    private var pendingStartAfterCleanup = false
    private var pendingStartIntent: Intent? = null
    private var pendingCleanupFinalState = TunnelState.Disconnected
    private var pendingCleanupFinalMessage = "Disconnected"
    private var pendingCleanupStopService = false
    private var pendingCleanupRetainInterface = false
    @Volatile
    private var destroyed = false
    @Volatile
    private var clearRememberedProfileAfterCleanup = false
    private var trafficJob: Job? = null
    private var healthJob: Job? = null
    private var routeRecoveryJob: Job? = null
    private var reconnectRetryJob: Job? = null
    @Volatile
    private var standbyHandoffJob: Job? = null
    private val standbyHandoffInProgress: Boolean get() = standbyHandoffJob?.isActive == true
    @Volatile
    private var standbyLastFailedAttemptMs = 0L
    @Volatile
    private var desiredConnected = false
    private var foregroundStarted = false
    @Volatile
    private var edgeRefreshJob: Job? = null
    private val edgeRefreshCooldown = EdgeRefreshCooldown()
    private var routeReverifyJob: Job? = null
    private var networkHandoffJob: Job? = null
    @Volatile
    private var failedHandoffGeneration: Long? = null
    /** Set while the phone's own line is known to be silent. */
    @Volatile
    private var lineSilence: LineSilence? = null
    private var networkMonitorRetryJob: Job? = null
    @Volatile
    private var routeRecoveryInProgress = false
    private var activeProfile: G2RayProfile? = null
    @Volatile
    private var activeAccountId: String? = null
    private var loadedStandbyPair: LoadedStandbyPair? = null
    // A diagnostic may fail over normally, but its temporary route must not become the user's default.
    @Volatile
    private var diagnosticLifecycleToken: Long? = null
    @Volatile
    private var activeStandbyName: String? = null
    @Volatile
    private var underlyingNetwork: Network? = null
    private var underlyingLinkSnapshot: UnderlyingLinkSnapshot? = null

    private data class UnderlyingLinkSnapshot(
        val interfaceName: String?,
        val addresses: Set<Pair<java.net.InetAddress, Int>>,
        val defaultRoutes: Set<RouteInfo>,
        val dnsServers: Set<java.net.InetAddress>
    ) {
        constructor(link: LinkProperties) : this(
            link.interfaceName,
            link.linkAddresses.map { it.address to it.prefixLength }.toSet(),
            link.routes.filter { it.isDefaultRoute }.toSet(),
            link.dnsServers.toSet()
        )
    }
    @Volatile
    private var waitingForUnderlyingNetwork = false
    private val underlyingNetworkGeneration = AtomicLong(0)
    private var underlyingNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var usesPlatformBestUnderlyingNetwork = false
    private val availableUnderlyingNetworks = mutableMapOf<Network, NetworkCapabilities>()
    private val lostUnderlyingNetworks = mutableSetOf<Network>()
    private val lastPromptRouteReverifyAtMs = RouteReverifyReason.entries.associateWith { AtomicLong(0L) }
    private val screenOffAtMs = AtomicLong(0L)
    private var idleTransitionReceiverRegistered = false
    private val idleTransitionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val nowMs = SystemClock.elapsedRealtime()
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> screenOffAtMs.set(nowMs)
                Intent.ACTION_SCREEN_ON -> {
                    val screenOffAt = screenOffAtMs.getAndSet(0L)
                    if (screenOffAt <= 0L) return
                    val state = VpnStateRepository.state.value
                    if (
                        shouldReverifyAfterDeviceWake(
                            tunnelState = state.tunnelState,
                            tunnelVerified = state.tunnelVerified,
                            screenIdleDurationMs = (nowMs - screenOffAt).coerceAtLeast(0L),
                            timeSinceLastReverifyMs = timeSinceLastPromptReverify(
                                RouteReverifyReason.DeviceWake,
                                nowMs
                            )
                        )
                    ) {
                        requestPromptRouteReverification(RouteReverifyReason.DeviceWake, nowMs)
                    }
                }
            }
        }
    }
    private val core = XrayCoreManager()
    /** Opens a connection outside the VPN. Nothing is sent: an accepted one proves that the line works. */
    private val gatewayAccepts: suspend (InetSocketAddress, (Closeable) -> Unit) -> Boolean = { gateway, opened ->
        withContext(Dispatchers.IO) {
            java.net.Socket().use { socket ->
                opened(socket)
                if (!SocketProtector.protectControlPlane(socket)) return@use false
                socket.connect(gateway, ENDPOINT_STEP_TIMEOUT_MS.toInt())
                true
            }
        }
    }
    private val fullVpnDataPathProbe: VpnDataPathProbe = OkHttpVpnDataPathProbe {
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = connectivity?.activeNetwork
        val isVpn = connectivity?.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (isVpn == true) vpnInterfaceIsAttached(connectivity?.getLinkProperties(network)?.interfaceName) else isVpn
    }
    private val secureStore by lazy { (application as G2RayApplication).secureStore }
    private val vpnPreferences by lazy { VpnEnginePreferences(secureStore) }
    private val accountRepository by lazy { (application as G2RayApplication).accountRepository }
    private val quotaEstimates by lazy { (application as G2RayApplication).quotaEstimates }
    private val workerCoordinator by lazy {
        WorkerRouteCoordinator(
            WorkerNetwork.createApiService(
                loggingEnabled = BuildConfig.DEBUG,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            )
        )
    }
    private val githubCoordinator by lazy {
        GitHubCodespaceCoordinator(
            GitHubNetwork.createApiService(
                loggingEnabled = BuildConfig.DEBUG,
                protectSocket = SocketProtector::protectControlPlane,
                dnsLookup = SocketProtector::lookupControlPlane
            )
        )
    }
    private val githubStopApiService by lazy {
        GitHubNetwork.createStopApiService(
            loggingEnabled = BuildConfig.DEBUG,
            protectSocket = SocketProtector::protectControlPlane,
            dnsLookup = SocketProtector::lookupControlPlane
        )
    }
    private val codespaceWakeCoordinator by lazy {
        CodespaceWakeCoordinator(workerCoordinator, githubCoordinator)
    }
    private val codespaceIdleWakeTimer = CodespaceIdleWakeTimer()
    private var requestedEngineMode = VpnEngineMode.Auto
    // The usual setting, so that the first interface does not have to be replaced at once.
    private var fastDnsEnabled = true
    private var cloudflareCodespaces = emptySet<String>()
    private var ipv4Only = false
    private var dpiCompatibilityEnabled = false
    private var seamlessFailoverEnabled = true
    private var routingPolicy = RoutingPolicy()
    private var localProxyPort: Int? = null
    private var activeEngine: ActiveVpnEngine? = null
    private var hevTunnelRunning = false
    private val sessionProfileHealth = mutableMapOf<String, SessionProfileHealth>()
    private val nativeTrafficSource = AndroidUidTrafficByteSource(readSignsOfLife = { core.signsOfLife() })

    companion object {
        const val NOTIFICATION_ID = 101
        const val CHANNEL_ID = "g2ray_vpn_channel"
        const val ACTION_START = "com.g2ray.client.vpn.START"
        const val ACTION_STOP = "com.g2ray.client.vpn.STOP"
        /** Sent by [TunKeeperService] after the process of a running VPN died, and by [AppUpdatedReceiver]. */
        const val ACTION_RESTORE = "com.g2ray.client.vpn.RESTORE"
        const val ACTION_REVERIFY = "com.g2ray.client.vpn.REVERIFY"
        const val ACTION_REFRESH_POLICY = "com.g2ray.client.vpn.REFRESH_POLICY"
        const val ACTION_APPLY_EXIT = "com.g2ray.client.vpn.APPLY_EXIT"
        const val EXTRA_RAW_PROFILE_URI = "com.g2ray.client.extra.RAW_PROFILE_URI"
        const val EXTRA_ACCOUNT_ID = "com.g2ray.client.extra.ACCOUNT_ID"
        const val EXTRA_SINGLE_EDGE = "com.g2ray.client.extra.SINGLE_EDGE"
        internal const val EXTRA_DIAGNOSTIC_SESSION = "com.g2ray.client.extra.DIAGNOSTIC_SESSION"
        const val EXTRA_VPN_ENGINE_MODE = "com.g2ray.client.extra.VPN_ENGINE_MODE"
        private const val PREF_LAST_RAW_PROFILE_URI = "last_raw_profile_uri"
        internal const val PREF_DESIRED_CONNECTED = "vpn_desired_connected"
        private const val PREF_LAST_ACCOUNT_ID = "last_account_id"
        private const val CORE_STATE_CHECK_INTERVAL_MS = 5_000L
        private const val ROUTE_HEALTH_CHECK_INTERVAL_MS = 30_000L
        private const val ROUTE_HEALTH_CONFIRM_RETRY_MS = 5_000L
        private const val ROUTE_HEALTH_FAILURES_BEFORE_RECOVERY = 3
        private const val ROUTE_HEALTH_PAYLOAD_GRACE_FAILURES = 6
        private const val NETWORK_HANDOFF_RECOVERY_DELAY_MS = 2_500L
        private const val TRANSITION_ROUTE_CONFIRM_DELAY_MS = 1_500L
        private const val IDLE_ACTIVITY_REVERIFY_THRESHOLD_MS = 60_000L
        private const val PASSIVE_ROUTE_REVERIFY_COOLDOWN_MS = 30_000L
        private const val ACTIVE_STALL_ROUTE_REVERIFY_COOLDOWN_MS = 10_000L
        private const val ACTIVE_STALL_MIN_TX_BYTES = 32L * 1024L
        private const val ACTIVE_STALL_INTERACTIVE_MIN_TX_BYTES = 2L * 1024L
        private const val ACTIVE_STALL_INTERACTIVE_MIN_TX_PACKETS = 4L
        private const val NATIVE_TRAFFIC_PROGRESS_GRACE_BYTES = 8L * 1024L
        private const val NATIVE_STALL_MIN_TX_BYTES = 64L * 1024L
        // A server that is being stopped still answers about one request in six. Only a
        // transfer that really moves may overrule failed route checks.
        private const val LIVE_TRANSFER_MIN_BYTES = 32L * 1024L
        private const val MAX_LIVE_ROUTE_PROFILES = 3
        private const val OPTIONAL_ENDPOINT_DNS_GRACE_MS = 500L
        private const val READY_PRIMARY_OPTIONAL_DNS_GRACE_MS = 50L
        // A ready backup may win the first lookup race, but the user-selected
        // endpoint gets a little longer to arrive before startup commits to a
        // different route. This bounds cold-start delay without waiting for
        // unrelated optional backups.
        private const val PRIMARY_ENDPOINT_DNS_GRACE_MS = 1_000L
        private const val FALLBACK_ENDPOINT_DNS_WAIT_MS = 10_000L
        // Chunked video commonly pauses its downlink for several seconds while
        // the local buffer drains. Ten seconds still catches a real request
        // stall promptly without probing healthy playback every chunk boundary.
        private const val ACTIVE_STALL_NO_RX_THRESHOLD_MS = 10_000L
        private const val ACTIVE_UPLOAD_GRACE_LIMIT_MS = 30_000L
        // Bytes per second. On a weak signal even a busy upload is slow.
        private const val ACTIVE_UPLOAD_MIN_BPS = 1_024L
        private const val PROVEN_DOWNLOAD_MAX_AGE_MS = 6 * 60 * 60 * 1000L
        // Confirm an active-stall failure before tearing down the live tunnel,
        // but keep local socket/core failures immediate.
        private const val ACTIVE_STALL_CONFIRM_DELAY_MS = 2_000L
        private const val MAX_LOCAL_ROUTE_RECOVERY_ATTEMPTS = 1
        private const val OBSERVER_STARTUP_WINDOW_MS = 5_000L
        private const val OBSERVER_CONFIRM_DELAY_MS = 750L
        private const val PRE_WAKE_ALTERNATIVE_ATTEMPTS = 1
        private const val MAX_BACKUP_ROUTE_CANDIDATES = 6
        private const val WORKER_ROUTE_RECOVERY_TIMEOUT_MS = 3 * 60 * 1000L
        private const val IDLE_PRIORITY_WAKE_TIMEOUT_MS = 45_000L
        private const val STANDBY_STATUS_TIMEOUT_MS = 2_500L
        private const val STANDBY_ATTACH_TIMEOUT_MS = 12_000L
        private const val IDLE_PRIORITY_ROUTE_CHECK_MS = 5_000L
        private const val STARTED_ENDPOINT_WAIT_MS = 15_000L
        private const val ENDPOINT_STEP_TIMEOUT_MS = 3_000L
        private const val DIRECT_ROUTE_SETTLE_TIMEOUT_MS = 2 * 60 * 1000L
        private const val DIRECT_ROUTE_PROBE_INTERVAL_MS = 3_000L
        private const val DIRECT_ROUTE_MIN_RETRY_MS = 750L
        // A line that works usually answers within this time. After it the phone may have no signal.
        private const val LINE_ANSWER_MS = 1_500L
        private const val SIGNAL_GAP_WAIT_MS = 60_000L
        // One small packet each time, far fewer than the core itself sends in an outage. Some saved
        // gateways may be gone for good, so several are asked within a second.
        private const val OUTAGE_LINE_CHECK_MS = 500L
        private const val OUTAGE_LINE_CHECKS_AT_ONCE = 6
        private const val LINE_CHECK_GATEWAYS = 12
        private const val MAX_SIGNAL_GAPS_PER_CHECK = 3
        private const val SILENT_LINE = "The internet connection is silent."
        private const val SESSION_PROFILE_HEALTH_MAX_AGE_MS = 15 * 60 * 1000L
        private const val LIVE_ROUTE_MEASUREMENT_MAX_AGE_MS = 6 * 60 * 60 * 1000L

        /**
         * The selected gateway and the saved ones, those of other networks first. One of them may be
         * down by itself. If all are silent, the phone's own line is, and no saved route can work.
         */
        internal fun lineCheckGateways(selected: G2RayProfile, saved: Sequence<G2RayProfile>): List<InetSocketAddress> {
            fun G2RayProfile.network() = address.split('.', ':').take(2)
            val all = (sequenceOf(selected) + saved).filter { SocketProtector.isNumericAddress(it.address) }
                .distinctBy { it.address }.toList()
            return all.sortedBy { one -> all.takeWhile { it !== one }.count { it.network() == one.network() } }
                .take(LINE_CHECK_GATEWAYS).map { InetSocketAddress(it.address, it.port) }
        }

        internal fun shouldRecoverImmediatelyForLocalSocksFailure(error: String?): Boolean {
            val value = error.orEmpty()
            return value.contains("ECONNREFUSED", ignoreCase = true) &&
                (value.contains("127.0.0.1") || value.contains("localhost", ignoreCase = true))
        }

        internal fun reconnectBackoffMs(attempt: Int): Long =
            minOf(60_000L, 5_000L * (1L shl attempt.coerceIn(0, 4)))

        internal fun reconnectDelayMs(attempt: Int, retryAfterMs: Long?): Long =
            maxOf(reconnectBackoffMs(attempt), retryAfterMs?.coerceIn(0L, MAX_WAKE_RETRY_DELAY_MS) ?: 0L)

        internal fun routeHealthFailureRequiresRecovery(failures: Int, payloadAdvancing: Boolean): Boolean =
            failures >= if (payloadAdvancing) ROUTE_HEALTH_PAYLOAD_GRACE_FAILURES else ROUTE_HEALTH_FAILURES_BEFORE_RECOVERY

        internal fun shouldPauseRouteHealthChecks(waitingForUnderlyingNetwork: Boolean): Boolean {
            return waitingForUnderlyingNetwork
        }

        internal fun packetEngineRuntimeStopped(
            engine: ActiveVpnEngine?,
            packetEngineExpected: Boolean,
            nativeRuntimeRunning: Boolean
        ): Boolean {
            return engine == ActiveVpnEngine.Hev &&
                packetEngineExpected &&
                !nativeRuntimeRunning
        }

        internal fun shouldConfirmTransitionRouteFailure(result: RunningRouteResult): Boolean {
            return !result.success && !shouldRecoverImmediatelyForLocalSocksFailure(result.error)
        }

        internal fun shouldConfirmNativeStartupPacketFailure(
            engine: ActiveVpnEngine,
            result: RunningRouteResult
        ): Boolean = engine == ActiveVpnEngine.XrayNative && !result.success && result.retryAllowed &&
            result.failureScope == RouteFailureScope.PacketEngine

        internal fun shouldConfirmActiveStallFailure(
            reason: RouteReverifyReason,
            result: RunningRouteResult
        ): Boolean {
            return reason == RouteReverifyReason.ActiveStall &&
                !result.success &&
                result.failureScope != RouteFailureScope.DialerBinding &&
                !shouldRecoverImmediatelyForLocalSocksFailure(result.error)
        }

        internal fun routeHealthCheckDelayMs(
            routeSuccess: Boolean,
            trafficIsAdvancing: Boolean,
            routeFailureCount: Int,
            idleRouteLoss: Boolean = false
        ): Long {
            return if (
                !routeSuccess &&
                (!trafficIsAdvancing || idleRouteLoss) &&
                routeFailureCount in 1 until ROUTE_HEALTH_FAILURES_BEFORE_RECOVERY
            ) {
                ROUTE_HEALTH_CONFIRM_RETRY_MS
            } else {
                ROUTE_HEALTH_CHECK_INTERVAL_MS
            }
        }

        internal fun networkHandoffAction(
            coroutineActive: Boolean,
            hasVpnInterface: Boolean,
            coreState: TunnelCoreState
        ): NetworkHandoffAction {
            if (!coroutineActive || !hasVpnInterface) return NetworkHandoffAction.Ignore
            return when (coreState) {
                TunnelCoreState.Starting -> NetworkHandoffAction.Defer
                TunnelCoreState.Connected -> NetworkHandoffAction.VerifyRoute
                else -> NetworkHandoffAction.RecoverCore
            }
        }

        internal fun shouldRetryAfterNetworkChange(
            recoveryNetworkGeneration: Long,
            currentNetworkGeneration: Long,
            waitingForUnderlyingNetwork: Boolean
        ): Boolean {
            return waitingForUnderlyingNetwork ||
                currentNetworkGeneration != recoveryNetworkGeneration
        }

        internal fun shouldStartRouteReverification(
            routeRecoveryInProgress: Boolean,
            routeRecoveryActive: Boolean,
            routeReverifyActive: Boolean,
            networkHandoffActive: Boolean,
            startActive: Boolean,
            cleanupActive: Boolean
        ): Boolean {
            return !routeRecoveryInProgress &&
                !routeRecoveryActive &&
                !routeReverifyActive &&
                !networkHandoffActive &&
                !startActive &&
                !cleanupActive
        }

        internal fun shouldReverifyAfterStartupNetworkChange(
            routeSuccess: Boolean,
            startupNetworkGeneration: Long,
            currentNetworkGeneration: Long
        ): Boolean {
            return routeSuccess && currentNetworkGeneration != startupNetworkGeneration
        }

        internal fun appResumeAction(
            coreState: TunnelCoreState,
            hasVpnInterface: Boolean,
            hasActiveProfile: Boolean,
            cleanupActive: Boolean
        ): AppResumeAction {
            if (cleanupActive) return AppResumeAction.QueueRestart
            if (coreState == TunnelCoreState.Stopping) return AppResumeAction.QueueRestart
            if (!hasVpnInterface) {
                return if (coreState == TunnelCoreState.Starting) {
                    AppResumeAction.KeepAlive
                } else {
                    AppResumeAction.RestartTunnel
                }
            }
            return when {
                coreState == TunnelCoreState.Connected -> AppResumeAction.VerifyRoute
                coreState == TunnelCoreState.Starting -> AppResumeAction.KeepAlive
                hasActiveProfile -> AppResumeAction.RecoverCore
                else -> AppResumeAction.RestartTunnel
            }
        }

        private fun alternativeProfileOrder(
            profiles: List<StoredG2RayProfile>,
            sessionHealth: Map<String, SessionProfileHealth>,
            networkKey: String?,
            nowMs: Long
        ): Comparator<StoredG2RayProfile> {
            // Without a recent result, older ones still tell a near gateway from one on another
            // continent. This is the order that the user sees in the list.
            val listed = ProfileHealth.sortForBrowsing(profiles, nowMs, networkKey)
                .withIndex().associate { (position, profile) -> profile.id to position }
            return compareBy<StoredG2RayProfile> {
                sessionHealth[it.rawUri]?.consecutiveFailures ?: 0
            }
                .thenBy {
                    sessionHealth[it.rawUri]?.lastAttemptSucceeded != true
                }
                .thenBy {
                    if (sessionHealth[it.rawUri]?.lastAttemptSucceeded == true) {
                        false
                    } else {
                        persistedRouteHistoryFresh(it, nowMs, networkKey) && it.lastDelayError != null
                    }
                }
                .thenBy {
                    if (sessionHealth[it.rawUri]?.lastAttemptSucceeded == true) {
                        0
                    } else {
                        if (persistedRouteHistoryFresh(it, nowMs, networkKey)) it.delayFailureCount else 0
                    }
                }
                .thenBy {
                    sessionHealth[it.rawUri]?.lastSuccessLatencyMs
                        ?: persistedRouteScore(it, networkKey, nowMs)
                }
                .thenBy { listed[it.id] }
        }

        internal fun selectAlternativeProfiles(
            profiles: List<StoredG2RayProfile>,
            accountId: String?,
            currentRawUri: String,
            maxCandidates: Int = 6,
            sessionHealth: Map<String, SessionProfileHealth> = emptyMap(),
            networkKey: String? = null,
            nowMs: Long = System.currentTimeMillis(),
            reserveAlternateTransport: Boolean = true
        ): List<StoredG2RayProfile> {
            if (accountId.isNullOrBlank() || maxCandidates <= 0) return emptyList()
            val candidates = profiles.filter { it.accountId == accountId && it.rawUri != currentRawUri }
            // A route whose last download just failed stays available, but only after all others.
            val (stalled, ranked) = candidates
                .sortedWith(alternativeProfileOrder(candidates, sessionHealth, networkKey, nowMs))
                .partition { it.hasRecentFailedDownload(nowMs, networkKey, DOWNLOAD_FAILURE_COOLDOWN_MS) }

            val selected = ArrayList<StoredG2RayProfile>(minOf(maxCandidates, candidates.size))
            val selectedIds = HashSet<String>()
            val seenRoutes = HashSet<String>()
            val currentTransport = VlessUriParser.parse(currentRawUri).getOrNull()?.transport
            val alternate = if (reserveAlternateTransport && maxCandidates > 1 && currentTransport != null) {
                ranked.firstOrNull {
                    VlessUriParser.parse(it.rawUri).getOrNull()?.transport?.let { transport ->
                        transport != currentTransport
                    } == true
                }
            } else null
            val primaryBudget = maxCandidates - if (alternate != null) 1 else 0
            for (profile in ranked) {
                if (profile === alternate) continue
                val routeKey = "${profile.address.lowercase()}:${profile.port}"
                if (seenRoutes.add(routeKey)) {
                    selected += profile
                    selectedIds += profile.id
                    if (selected.size >= primaryBudget) break
                }
            }
            if (alternate != null) {
                selected.add(minOf(1, selected.size), alternate)
                selectedIds += alternate.id
            }
            for (profile in ranked + stalled) {
                if (selected.size >= maxCandidates) break
                if (selectedIds.add(profile.id)) {
                    selected += profile
                    if (selected.size >= maxCandidates) break
                }
            }
            return selected
        }

        internal fun selectSeamlessRouteProfiles(
            selected: G2RayProfile,
            rankedCandidates: List<G2RayProfile>,
            maxProfiles: Int = MAX_LIVE_ROUTE_PROFILES
        ): List<G2RayProfile> {
            val boundedLimit = maxProfiles.coerceIn(1, MAX_LIVE_ROUTE_PROFILES)
            val selectedTemplate = VlessUriParser.transportTemplateKey(selected)
            val seenEndpoints = hashSetOf("${selected.address.lowercase()}:${selected.port}")
            return buildList(boundedLimit) {
                add(selected)
                rankedCandidates.forEach { candidate ->
                    if (size >= boundedLimit) return@forEach
                    if (VlessUriParser.transportTemplateKey(candidate) != selectedTemplate) return@forEach
                    val endpoint = "${candidate.address.lowercase()}:${candidate.port}"
                    if (seenEndpoints.add(endpoint)) add(candidate)
                }
            }
        }

        internal fun selectLiveRouteProfiles(
            selected: G2RayProfile,
            candidates: List<Pair<StoredG2RayProfile, G2RayProfile>>,
            sessionHealth: Map<String, SessionProfileHealth>,
            nowMs: Long,
            networkKey: String?,
            maxProfiles: Int = MAX_LIVE_ROUTE_PROFILES,
            peerControlAddress: String? = null
        ): List<G2RayProfile> {
            // A timed-out transfer may still pass the observer's small request.
            // Keep explicit selections and recovery candidates, but do not
            // distribute healthy traffic to this optional edge yet.
            val eligible = candidates.filterNot { (stored, _) ->
                stored.hasRecentFailedDownload(nowMs, networkKey, DOWNLOAD_FAILURE_COOLDOWN_MS)
            }
            val verifiedCandidates = eligible.mapNotNull { (stored, parsed) ->
                val observed = sessionHealth[stored.rawUri]
                val verified = observed?.lastAttemptSucceeded != false &&
                    (observed?.lastAttemptSucceeded == true ||
                        persistedRouteMeasurementFresh(stored, nowMs, networkKey = networkKey))
                parsed.takeIf { verified }
            }
            val verifiedUris = verifiedCandidates.mapTo(hashSetOf()) { it.rawUri }
            // The observer measures from the phone, which is the only vantage
            // point that can rank edge IPs for this client. Fill unused bounded
            // slots with eligible unmeasured IP or hostname profiles. Failures
            // from another network or expired history must not blacklist them.
            val exploratoryCandidates = eligible.asSequence()
                .filter { (stored, parsed) ->
                    parsed.rawUri !in verifiedUris &&
                        isExplorableLiveEndpoint(parsed.address) &&
                        sessionHealth[stored.rawUri]?.lastAttemptSucceeded != false &&
                        !(persistedRouteHistoryFresh(stored, nowMs, networkKey) &&
                            (stored.delayFailureCount > 0 || stored.lastDelayError != null))
                }
                .map { it.second }
                .toList()
            val ranked = verifiedCandidates + exploratoryCandidates
            // Reserve a race slot for the primary's dial IP only if the peer already owns
            // a compatible, eligible saved profile. Never transplant credentials or hosts.
            val pool = if (peerControlAddress == null) ranked else ranked
                .filter { VlessUriParser.isUsablePublicIpv4(it.address) && !it.allowInsecure }
                .sortedByDescending { it.address == peerControlAddress }
            return selectSeamlessRouteProfiles(selected, pool, maxProfiles)
        }

        internal fun isExplorableLiveEndpoint(address: String): Boolean {
            return VlessUriParser.isUsablePublicIpv4(address) ||
                (!VlessUriParser.isIpv4Literal(address) &&
                    !address.contains(':') &&
                    address.isNotBlank() &&
                    address.length <= 253)
        }

        internal fun resolveRuntimeProfiles(
            profiles: List<G2RayProfile>,
            maxProfiles: Int = MAX_LIVE_ROUTE_PROFILES,
            resolve: (String) -> List<String>
        ): List<G2RayProfile> {
            require(profiles.isNotEmpty()) { "A selected VPN profile is required" }
            val limit = maxProfiles.coerceIn(1, MAX_LIVE_ROUTE_PROFILES)
            val template = VlessUriParser.transportTemplateKey(profiles.first())
            var primaryError: Exception? = null
            val groups = profiles.take(MAX_LIVE_ROUTE_PROFILES).mapIndexedNotNull { index, profile ->
                if (index > 0 && VlessUriParser.transportTemplateKey(profile) != template) {
                    return@mapIndexedNotNull null
                }
                try {
                    val addresses = resolve(profile.address).filter(String::isNotBlank).distinct().take(limit)
                    if (addresses.isEmpty()) throw java.net.UnknownHostException("No usable address found for ${profile.address}")
                    addresses.map { profile.copy(address = it) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (index == 0) primaryError = error
                    null
                }
            }
            if (groups.isEmpty()) {
                throw primaryError ?: java.net.UnknownHostException("No compatible endpoint could be resolved")
            }
            // Keep the first answer from each verified route before filling
            // spare slots with DNS alternatives from the same hostname.
            val endpoints = hashSetOf<String>()
            return buildList(limit) {
                fun addEndpoint(profile: G2RayProfile) {
                    if (size < limit && endpoints.add("${profile.address.lowercase()}:${profile.port}")) {
                        add(profile)
                    }
                }
                groups.forEach { addEndpoint(it.first()) }
                groups.forEach { group -> group.drop(1).forEach { addEndpoint(it) } }
            }
        }

        internal suspend fun resolveRuntimeProfilesForStartup(
            profiles: List<G2RayProfile>,
            maxProfiles: Int = MAX_LIVE_ROUTE_PROFILES,
            optionalGraceMs: Long = OPTIONAL_ENDPOINT_DNS_GRACE_MS,
            primaryGraceMs: Long = PRIMARY_ENDPOINT_DNS_GRACE_MS,
            fallbackWaitMs: Long = FALLBACK_ENDPOINT_DNS_WAIT_MS,
            resolve: suspend (String) -> List<String>
        ): List<G2RayProfile> = withContext(Dispatchers.IO) { supervisorScope {
            val startedAtNs = System.nanoTime()
            require(profiles.isNotEmpty()) { "A selected VPN profile is required" }
            require(maxProfiles > 0) { "At least one runtime profile is required" }
            require(optionalGraceMs > 0 && primaryGraceMs > 0 && fallbackWaitMs > 0)
            val template = VlessUriParser.transportTemplateKey(profiles.first())
            val profileBudget = maxProfiles.coerceAtMost(MAX_LIVE_ROUTE_PROFILES)
            val eligible = profiles.take(profileBudget).filterIndexed { index, profile ->
                index == 0 || VlessUriParser.transportTemplateKey(profile) == template
            }
            val tasks = eligible.map { it.address }.distinct().associateWith { address ->
                async {
                    try {
                        Result.success(resolve(address))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
            }
            val completed = Channel<Unit>(Channel.UNLIMITED)
            tasks.values.forEach { task -> task.invokeOnCompletion { completed.trySend(Unit) } }
            var readyCandidateFound = false
            try {
                withTimeoutOrNull(fallbackWaitMs) {
                    while (true) {
                        val finished = tasks.values.filter { it.isCompleted }
                        val usable = finished.any { task ->
                            task.await().getOrNull()?.any(String::isNotBlank) == true
                        }
                        if (usable) {
                            readyCandidateFound = true
                            break
                        }
                        if (finished.size == tasks.size) break
                        completed.receive()
                    }
                }
                if (readyCandidateFound) {
                    // Do not let a fast backup permanently displace the
                    // selected profile just because its DNS answer was a few
                    // hundred milliseconds slower.
                    withTimeoutOrNull(primaryGraceMs) {
                        tasks.getValue(eligible.first().address).await()
                    }
                    val primaryTask = tasks.getValue(eligible.first().address)
                    val primaryReady = primaryTask.isCompleted &&
                        primaryTask.await().getOrNull()?.any(String::isNotBlank) == true
                    val optionalBudget = if (primaryReady) {
                        minOf(optionalGraceMs, READY_PRIMARY_OPTIONAL_DNS_GRACE_MS)
                    } else optionalGraceMs
                    withTimeoutOrNull(optionalBudget) { tasks.values.awaitAll() }
                }
            } finally {
                completed.close()
            }
            tasks.values.filterNot { it.isCompleted }.forEach { it.cancel() }
            val results = tasks.mapValues { (_, task) ->
                if (task.isCancelled) {
                    Result.failure<List<String>>(java.net.UnknownHostException("Endpoint lookup timed out"))
                } else {
                    task.await()
                }
            }
            val resolved = resolveRuntimeProfiles(eligible, maxProfiles) { address ->
                results.getValue(address).getOrThrow()
            }
            if (BuildConfig.DEBUG) {
                val primaryAddresses = results.getValue(eligible.first().address).getOrNull().orEmpty()
                Log.i("G2RayVpnService", "startup_dns requested=${eligible.size} included=${resolved.size} " +
                    "selected_endpoint_included=${resolved.any { it.address in primaryAddresses }} " +
                    "elapsed_ms=${(System.nanoTime() - startedAtNs) / 1_000_000L}")
            }
            resolved
        } }

        internal fun persistedRouteScore(profile: StoredG2RayProfile, networkKey: String? = null, nowMs: Long = System.currentTimeMillis()): Long {
            if (!persistedRouteHistoryFresh(profile, nowMs, networkKey)) return Long.MAX_VALUE
            val median = profile.lastDelayMs?.takeIf { it in 1..9_999 } ?: return Long.MAX_VALUE
            return ProfileHealth.responseCost(median, profile.lastDelayP95Ms, profile.lastDelayJitterMs,
                profile.lastDelaySuccessfulSamples, profile.lastDelaySampleCount, profile.lastEdgeMs, profile.lastWarmMs)
        }

        internal fun persistedRouteMeasurementFresh(
            profile: StoredG2RayProfile,
            nowMs: Long,
            maxAgeMs: Long = LIVE_ROUTE_MEASUREMENT_MAX_AGE_MS,
            networkKey: String? = null
        ): Boolean {
            return persistedRouteHistoryFresh(profile, nowMs, networkKey, maxAgeMs) &&
                profile.lastDelaySuccessfulSamples >= 2 &&
                profile.lastDelaySuccessfulSamples == profile.lastDelaySampleCount &&
                profile.lastDelayMs?.let { it in 1..9_999 } == true &&
                profile.lastDelayError == null &&
                profile.delayFailureCount == 0
        }

        private fun persistedRouteHistoryFresh(
            profile: StoredG2RayProfile, nowMs: Long, networkKey: String?,
            maxAgeMs: Long = LIVE_ROUTE_MEASUREMENT_MAX_AGE_MS
        ): Boolean {
            val testedAt = profile.lastDelayTestedAt ?: return false
            return RouteMeasurementContext.matches(profile.lastDelayNetworkKey, networkKey) &&
                nowMs - testedAt in 0..maxAgeMs.coerceAtLeast(0L)
        }

        internal fun updatedSessionProfileHealth(
            previous: SessionProfileHealth?,
            success: Boolean,
            latencyMs: Long?,
            observedAtMs: Long
        ): SessionProfileHealth {
            return if (success) {
                SessionProfileHealth(
                    consecutiveFailures = 0,
                    lastAttemptSucceeded = true,
                    lastSuccessLatencyMs = latencyMs?.coerceAtLeast(0L),
                    observedAtMs = observedAtMs
                )
            } else {
                SessionProfileHealth(
                    consecutiveFailures = (previous?.consecutiveFailures ?: 0)
                        .let { if (it == Int.MAX_VALUE) it else it + 1 },
                    lastAttemptSucceeded = false,
                    lastSuccessLatencyMs = null,
                    observedAtMs = observedAtMs
                )
            }
        }

        internal fun freshSessionProfileHealth(
            observations: Map<String, SessionProfileHealth>,
            nowMs: Long,
            maxAgeMs: Long = SESSION_PROFILE_HEALTH_MAX_AGE_MS
        ): Map<String, SessionProfileHealth> {
            val boundedMaxAgeMs = maxAgeMs.coerceAtLeast(0L)
            return observations.filterValues { observation ->
                val ageMs = (nowMs - observation.observedAtMs).coerceAtLeast(0L)
                ageMs <= boundedMaxAgeMs
            }
        }

        internal fun shouldQueueStartRequest(cleanupActive: Boolean): Boolean = cleanupActive

        internal fun classifyVpnRouteHealth(
            fullPath: RunningRouteResult,
            xrayRoute: RunningRouteResult,
            dialerFailure: String? = null
        ): RunningRouteResult {
            if (fullPath.success) {
                return fullPath.copy(failureScope = RouteFailureScope.None)
            }
            if (xrayRoute.success) {
                return fullPath.copy(
                    error = "${fullPath.error ?: "Full VPN data path failed"}; Xray/Codespaces route is reachable",
                    failureScope = RouteFailureScope.PacketEngine
                )
            }
            if (!dialerFailure.isNullOrBlank()) {
                return RunningRouteResult(
                    success = false,
                    error = dialerFailure,
                    latencyMs = xrayRoute.latencyMs ?: fullPath.latencyMs,
                    failureScope = RouteFailureScope.DialerBinding
                )
            }
            return RunningRouteResult(
                success = false,
                error = buildString {
                    append(fullPath.error ?: "Full VPN data path failed")
                    append("; Xray route: ")
                    append(xrayRoute.error ?: "unreachable")
                },
                latencyMs = xrayRoute.latencyMs ?: fullPath.latencyMs,
                failureScope = RouteFailureScope.XrayRoute
            )
        }

        internal fun measuredResponseTrafficAdvanced(
            engine: ActiveVpnEngine?,
            previousTraffic: TrafficBytes?,
            currentTraffic: TrafficBytes?
        ): Boolean {
            if (previousTraffic == null || currentTraffic == null) return false
            return when (engine) {
                ActiveVpnEngine.Hev -> previousTraffic.rxTcpPayloadBytes != null &&
                    currentTraffic.rxTcpPayloadBytes != null &&
                    currentTraffic.rxTcpPayloadBytes > previousTraffic.rxTcpPayloadBytes
                ActiveVpnEngine.XrayNative -> {
                    val before = previousTraffic.rxTcpPayloadBytes
                    val now = currentTraffic.rxTcpPayloadBytes
                    // The app's total bytes include handshakes and the gateway's error replies,
                    // which a dead server causes in plenty. Use them only without a better counter.
                    if (before != null && now != null) now - before >= LIVE_TRANSFER_MIN_BYTES
                    else currentTraffic.rxBytes - previousTraffic.rxBytes >= NATIVE_TRAFFIC_PROGRESS_GRACE_BYTES
                }
                null -> false
            }
        }

        internal fun shouldSuppressRouteRecoveryAfterFailedReverification(
            route: RunningRouteResult,
            engine: ActiveVpnEngine?,
            previousTraffic: TrafficBytes?,
            currentTraffic: TrafficBytes?
        ): Boolean {
            // Only a counter of real answers can corroborate a path. The app's
            // total bytes also include protected Worker/GitHub traffic.
            return previousTraffic?.rxTcpPayloadBytes != null && currentTraffic?.rxTcpPayloadBytes != null &&
                shouldAllowRouteActivityGrace(route, engine, previousTraffic, currentTraffic)
        }

        internal fun shouldAllowRouteActivityGrace(
            route: RunningRouteResult,
            engine: ActiveVpnEngine?,
            previousTraffic: TrafficBytes?,
            currentTraffic: TrafficBytes?
        ): Boolean {
            return !route.success &&
                route.failureScope != RouteFailureScope.DialerBinding &&
                route.failureScope != RouteFailureScope.PacketEngine &&
                !shouldRecoverImmediatelyForLocalSocksFailure(route.error) &&
                measuredResponseTrafficAdvanced(engine, previousTraffic, currentTraffic)
        }

        internal fun shouldReverifyAfterIdleTraffic(
            engine: ActiveVpnEngine?,
            idleDurationMs: Long,
            rxBps: Long,
            txBps: Long,
            timeSinceLastReverifyMs: Long
        ): Boolean {
            return (engine == ActiveVpnEngine.Hev || engine == ActiveVpnEngine.XrayNative) &&
                idleDurationMs >= IDLE_ACTIVITY_REVERIFY_THRESHOLD_MS &&
                (rxBps > 0L || txBps > 0L) &&
                timeSinceLastReverifyMs >= PASSIVE_ROUTE_REVERIFY_COOLDOWN_MS
        }

        internal fun shouldProbeSuspectedActiveStall(
            engine: ActiveVpnEngine?,
            txBytesSinceLastRx: Long,
            txPacketsSinceLastRx: Long,
            timeSinceLastRxMs: Long,
            timeSinceLastReverifyMs: Long,
            exactResponses: Boolean = false
        ): Boolean {
            val bulkRequestStalled = txBytesSinceLastRx >= ACTIVE_STALL_MIN_TX_BYTES
            val interactiveRequestStalled =
                txBytesSinceLastRx >= ACTIVE_STALL_INTERACTIVE_MIN_TX_BYTES &&
                    txPacketsSinceLastRx >= ACTIVE_STALL_INTERACTIVE_MIN_TX_PACKETS
            val nativeRequestStalled =
                engine == ActiveVpnEngine.XrayNative &&
                    txBytesSinceLastRx >= if (exactResponses) ACTIVE_STALL_INTERACTIVE_MIN_TX_BYTES
                    else NATIVE_STALL_MIN_TX_BYTES
            return (engine == ActiveVpnEngine.Hev && (bulkRequestStalled || interactiveRequestStalled) ||
                nativeRequestStalled) &&
                timeSinceLastRxMs >= ACTIVE_STALL_NO_RX_THRESHOLD_MS &&
                timeSinceLastReverifyMs >= ACTIVE_STALL_ROUTE_REVERIFY_COOLDOWN_MS
        }

        internal fun trafficWindow(
            engine: ActiveVpnEngine,
            previous: ActiveStallWindow?,
            speed: TrafficSpeed,
            nowMs: Long
        ): ActiveStallWindow? {
            if (!speed.sampleValid) return null
            val rx = when (engine) {
                ActiveVpnEngine.Hev -> speed.rxTcpPayloadBytes ?: return null
                ActiveVpnEngine.XrayNative -> speed.rxTcpPayloadBytes ?: speed.totalRxBytes
            }
            // ACKs and error replies are not application responses. Only real
            // answers of the server reset the unanswered window.
            return if (previous == null) {
                ActiveStallWindow(rx, speed.totalTxBytes, 0L, speed.txPackets,
                    speed.totalTxBytes, speed.txPackets, nowMs)
            } else {
                advanceActiveStallWindow(previous, rx, speed.totalTxBytes, 0L, speed.txPackets, nowMs)
            }
        }

        internal fun shouldProbeTrafficWindow(
            engine: ActiveVpnEngine,
            window: ActiveStallWindow,
            speed: TrafficSpeed,
            nowMs: Long,
            timeSinceLastReverifyMs: Long
        ): Boolean {
            val started = window.firstUnansweredTxAtMs ?: return false
            val unansweredMs = (nowMs - started).coerceAtLeast(0L)
            // HEV may receive only acknowledgements until the POST is complete.
            // Raw packet activity can briefly defer a probe, never prove health.
            if (engine == ActiveVpnEngine.Hev && speed.rxBps > 0L &&
                speed.txBps >= ACTIVE_UPLOAD_MIN_BPS && unansweredMs < ACTIVE_UPLOAD_GRACE_LIMIT_MS
            ) return false
            return shouldProbeSuspectedActiveStall(
                engine,
                window.lastTxBytes - window.txBytesAtLastRxProgress,
                window.lastTxPackets - window.txPacketsAtLastRxProgress,
                unansweredMs,
                timeSinceLastReverifyMs,
                exactResponses = speed.rxTcpPayloadBytes != null
            )
        }

        internal fun advanceActiveStallWindow(
            current: ActiveStallWindow,
            rxBytes: Long,
            txBytes: Long,
            rxPackets: Long,
            txPackets: Long,
            nowMs: Long
        ): ActiveStallWindow {
            val boundedRx = rxBytes.coerceAtLeast(0L)
            val boundedTx = txBytes.coerceAtLeast(0L)
            val boundedRxPackets = rxPackets.coerceAtLeast(0L)
            val boundedTxPackets = txPackets.coerceAtLeast(0L)
            val countersRestarted = boundedRx < current.lastRxBytes ||
                boundedTx < current.lastTxBytes ||
                boundedRxPackets < current.lastRxPackets ||
                boundedTxPackets < current.lastTxPackets
            val responseAdvanced = boundedRx > current.lastRxBytes ||
                boundedRxPackets > current.lastRxPackets
            return if (countersRestarted || responseAdvanced) {
                ActiveStallWindow(
                    lastRxBytes = boundedRx,
                    lastTxBytes = boundedTx,
                    lastRxPackets = boundedRxPackets,
                    lastTxPackets = boundedTxPackets,
                    txBytesAtLastRxProgress = boundedTx,
                    txPacketsAtLastRxProgress = boundedTxPackets,
                    lastRxProgressAtMs = nowMs
                )
            } else {
                current.copy(
                    lastRxBytes = boundedRx,
                    lastTxBytes = boundedTx,
                    lastRxPackets = boundedRxPackets,
                    lastTxPackets = boundedTxPackets,
                    // Quiet time before the first request is not a response delay.
                    firstUnansweredTxAtMs = current.firstUnansweredTxAtMs
                        ?: nowMs.takeIf { boundedTx > current.lastTxBytes }
                )
            }
        }

        internal fun shouldReverifyAfterDeviceWake(
            tunnelState: TunnelState,
            tunnelVerified: Boolean,
            screenIdleDurationMs: Long,
            timeSinceLastReverifyMs: Long
        ): Boolean {
            return tunnelState == TunnelState.Connected &&
                tunnelVerified &&
                screenIdleDurationMs >= IDLE_ACTIVITY_REVERIFY_THRESHOLD_MS &&
                timeSinceLastReverifyMs >= PASSIVE_ROUTE_REVERIFY_COOLDOWN_MS
        }

        internal fun underlyingNetworkPreferenceScore(
            hasInternet: Boolean,
            isNotVpn: Boolean,
            isValidated: Boolean,
            isNotMetered: Boolean,
            transportScore: Int
        ): Int {
            if (!hasInternet || !isNotVpn) {
                return Int.MIN_VALUE
            }
            return (if (isValidated) 1_000 else 0) +
                (if (isNotMetered) 100 else 0) +
                transportScore
        }

        internal fun shouldUsePlatformBestUnderlyingNetwork(sdkInt: Int): Boolean {
            return sdkInt >= Build.VERSION_CODES.S
        }

        internal fun <K, V> mergeUnderlyingNetworkCandidates(
            callbackObserved: Map<K, V>,
            callbackLost: Set<K>,
            snapshot: Map<K, V>
        ): Map<K, V> {
            return LinkedHashMap<K, V>(callbackObserved).apply {
                snapshot.forEach { (network, capabilities) ->
                    if (network !in callbackLost) {
                        putIfAbsent(network, capabilities)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        SocketProtector.vpnService = this
        SocketProtector.updateUnderlyingNetwork(null)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        registerIdleTransitionMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        refreshSystemProtectionState()
        return when (intent?.action) {
            ACTION_START, VpnService.SERVICE_INTERFACE -> {
                desiredConnected = true
                startTunnel(intent)
                START_STICKY
            }
            ACTION_STOP -> {
                if (VpnStateRepository.state.value.alwaysOnVpn == true) {
                    // Always-on lifecycle belongs to Android. Closing TUN here
                    // would conflict with that policy and discard its profile.
                    desiredConnected = true
                    if (vpnInterface == null) {
                        startTunnel(Intent(VpnService.SERVICE_INTERFACE))
                    } else {
                        createNotificationChannel()
                        updateNotification("Always-on VPN is managed in Android VPN settings")
                    }
                    START_STICKY
                } else {
                    stopTunnel()
                    START_NOT_STICKY
                }
            }
            ACTION_REVERIFY -> {
                when (
                    appResumeAction(
                        coreState = core.state.value,
                        hasVpnInterface = vpnInterface != null,
                        hasActiveProfile = activeProfile != null,
                        cleanupActive = cleanupJob?.isActive == true
                    )
                ) {
                    AppResumeAction.KeepAlive -> Unit
                    AppResumeAction.QueueRestart -> restartTunnelAfterAppResume()
                    AppResumeAction.VerifyRoute -> requestRouteReverification(RouteReverifyReason.DeviceWake)
                    AppResumeAction.RecoverCore -> scheduleRouteRecovery(
                        core.lastError.value ?: "VPN core stopped while the app was in the background"
                    )
                    AppResumeAction.RestartTunnel -> restartTunnelAfterAppResume()
                }
                START_STICKY
            }
            ACTION_REFRESH_POLICY -> START_STICKY
            ACTION_APPLY_EXIT -> {
                // The interface stays, so nothing can pass by the VPN while its engine restarts.
                if (vpnInterface != null) restartTunnel("Changing the exit address...")
                START_STICKY
            }
            null, ACTION_RESTORE -> {
                desiredConnected = true
                startTunnel(null)
                START_STICKY
            }
            else -> START_NOT_STICKY
        }
    }

    private fun requestRouteReverification(
        reason: RouteReverifyReason = RouteReverifyReason.DeviceWake
    ): Boolean {
        val token = activeLifecycleToken
        val tun = vpnInterface ?: return false
        if (standbyHandoffInProgress || !isTunnelCurrent(token, tun) || waitingForUnderlyingNetwork) return false

        lateinit var job: Job
        synchronized(this) {
            if (
                !shouldStartRouteReverification(
                    routeRecoveryInProgress = routeRecoveryInProgress,
                    routeRecoveryActive = routeRecoveryJob?.isActive == true || reconnectRetryJob?.isActive == true,
                    routeReverifyActive = routeReverifyJob?.isActive == true,
                    networkHandoffActive = networkHandoffJob?.isActive == true,
                    startActive = startJob?.isActive == true,
                    cleanupActive = cleanupJob?.isActive == true
                )
            ) {
                return false
            }
            job = scope.launch(start = CoroutineStart.LAZY) {
                lifecycleOperationMutex.withLock {
                    if (
                        !isTunnelCurrent(token, tun) ||
                        waitingForUnderlyingNetwork ||
                        routeRecoveryInProgress ||
                        routeRecoveryJob?.isActive == true ||
                        networkHandoffJob?.isActive == true
                    ) {
                        return@withLock
                    }

                    val verificationNetworkGeneration = underlyingNetworkGeneration.get()
                    fun verificationIsCurrent(): Boolean = isTunnelCurrent(token, tun) &&
                        !waitingForUnderlyingNetwork &&
                        verificationNetworkGeneration == underlyingNetworkGeneration.get()
                    val trafficBeforeProbe = currentMeasuredTrafficSnapshot()
                    var route = verifyRouteAfterTransition()
                    var trafficAfterProbe = currentMeasuredTrafficSnapshot()
                    if (
                        !verificationIsCurrent() ||
                        routeRecoveryInProgress ||
                        routeRecoveryJob?.isActive == true
                    ) {
                        return@withLock
                    }

                    // A video/CDN request can legitimately pause between
                    // chunks. If the first quorum probe fails, give the path
                    // a brief grace period and confirm with fresh sockets
                    // before scheduling a disruptive tunnel recovery.
                    if (shouldConfirmActiveStallFailure(reason, route)) {
                        delay(ACTIVE_STALL_CONFIRM_DELAY_MS)
                        if (
                            !verificationIsCurrent() ||
                            routeRecoveryInProgress ||
                            routeRecoveryJob?.isActive == true
                        ) {
                            return@withLock
                        }
                        route = diagnoseVpnRoute(resetConnections = true)
                        trafficAfterProbe = currentMeasuredTrafficSnapshot()
                    }
                    if (!verificationIsCurrent()) return@withLock

                    val liveResponsesResumed = shouldSuppressRouteRecoveryAfterFailedReverification(
                        route = route,
                        engine = activeEngine,
                        previousTraffic = trafficBeforeProbe,
                        currentTraffic = trafficAfterProbe
                    )
                    if (route.success || liveResponsesResumed) {
                        withContext(Dispatchers.Main) {
                            if (
                                verificationIsCurrent() &&
                                !routeRecoveryInProgress &&
                                routeRecoveryJob?.isActive != true
                            ) {
                                markTunnelVerified(
                                    if (route.success) {
                                        "VPN route reverified"
                                    } else {
                                        "VPN route verified by live traffic"
                                    },
                                    verificationNetworkGeneration
                                )
                            }
                        }
                    } else {
                        scheduleRouteRecovery(
                            route.error ?: "VPN route stopped responding after app resume",
                            failureScope = route.failureScope
                        )
                    }
                }
            }
            routeReverifyJob = job
        }
        job.invokeOnCompletion {
            synchronized(this) {
                if (routeReverifyJob === job) {
                    routeReverifyJob = null
                }
            }
        }
        job.start()
        return true
    }

    private fun timeSinceLastPromptReverify(reason: RouteReverifyReason, nowMs: Long): Long {
        val lastMs = lastPromptRouteReverifyAtMs.getValue(reason).get()
        return if (lastMs <= 0L) Long.MAX_VALUE else (nowMs - lastMs).coerceAtLeast(0L)
    }

    private fun requestPromptRouteReverification(reason: RouteReverifyReason, nowMs: Long) {
        val timestamp = lastPromptRouteReverifyAtMs.getValue(reason)
        val cooldownMs = when (reason) {
            RouteReverifyReason.ActiveStall -> ACTIVE_STALL_ROUTE_REVERIFY_COOLDOWN_MS
            RouteReverifyReason.IdleTraffic,
            RouteReverifyReason.DeviceWake -> PASSIVE_ROUTE_REVERIFY_COOLDOWN_MS
        }
        while (true) {
            val lastMs = timestamp.get()
            val elapsedMs = if (lastMs <= 0L) {
                Long.MAX_VALUE
            } else {
                (nowMs - lastMs).coerceAtLeast(0L)
            }
            if (elapsedMs < cooldownMs) {
                return
            }
            if (timestamp.compareAndSet(lastMs, nowMs)) {
                if (!requestRouteReverification(reason)) {
                    timestamp.compareAndSet(nowMs, lastMs)
                }
                return
            }
        }
    }

    private suspend fun verifyRouteAfterTransition(): RunningRouteResult {
        currentCoroutineContext().ensureActive()
        val networkGeneration = underlyingNetworkGeneration.get()
        fun networkIsCurrent(): Boolean = !waitingForUnderlyingNetwork &&
            networkGeneration == underlyingNetworkGeneration.get()
        val obsolete = RunningRouteResult(
            false, "Physical network changed during route verification",
            failureScope = RouteFailureScope.DialerBinding
        )
        if (!networkIsCurrent()) return obsolete
        var route = diagnoseVpnRoute(resetConnections = true)
        currentCoroutineContext().ensureActive()
        var confirmations = 1
        var gaps = 0
        while (confirmations > 0 && networkIsCurrent() && shouldConfirmTransitionRouteFailure(route)) {
            confirmations--
            if (gaps < MAX_SIGNAL_GAPS_PER_CHECK && route.failureScope == RouteFailureScope.XrayRoute && waitOutSignalGap()) {
                // The checks so far say nothing, and after a gap the core needs some seconds.
                gaps++
                confirmations = 1
            } else if (lineSilence != null) break
            else delay(TRANSITION_ROUTE_CONFIRM_DELAY_MS)
            if (!networkIsCurrent()) return obsolete
            route = diagnoseVpnRoute(resetConnections = true)
            currentCoroutineContext().ensureActive()
        }
        return if (networkIsCurrent()) routeOnCurrentNetwork(route, networkGeneration) else obsolete
    }

    private fun routeNetworkIsCurrent(generation: Long): Boolean =
        !waitingForUnderlyingNetwork && generation == underlyingNetworkGeneration.get()

    private fun routeOnCurrentNetwork(route: RunningRouteResult, generation: Long): RunningRouteResult =
        if (!routeNetworkIsCurrent(generation)) {
            RunningRouteResult(false, "Physical network changed during route verification",
                failureScope = RouteFailureScope.DialerBinding)
        } else if (route.success) {
            route.copy(verifiedNetworkGeneration = generation)
        } else route

    private suspend fun diagnoseVpnRoute(resetConnections: Boolean): RunningRouteResult {
        currentCoroutineContext().ensureActive()
        val generation = underlyingNetworkGeneration.get()
        if (!routeNetworkIsCurrent(generation)) return routeOnCurrentNetwork(RunningRouteResult(false), generation)
        if (resetConnections) {
            fullVpnDataPathProbe.reset()
        }
        var fullPath = fullVpnDataPathProbe.probe()
        currentCoroutineContext().ensureActive()
        if (!routeNetworkIsCurrent(generation)) return routeOnCurrentNetwork(fullPath, generation)
        val xrayRoute = if (fullPath.success) {
            RunningRouteResult(success = true, latencyMs = fullPath.latencyMs)
        } else {
            if (resetConnections) {
                core.resetRouteProbeConnections()
            }
            core.verifyRunningRoute()
        }
        currentCoroutineContext().ensureActive()
        if (!fullPath.success && xrayRoute.success && routeNetworkIsCurrent(generation)) {
            // The line may have come back between the two checks. Android's packet path is
            // broken only if it fails while the route works.
            fullVpnDataPathProbe.reset()
            fullPath = fullVpnDataPathProbe.probe()
            currentCoroutineContext().ensureActive()
        }
        return routeOnCurrentNetwork(classifyVpnRouteHealth(
            fullPath = fullPath,
            xrayRoute = xrayRoute,
            dialerFailure = SocketProtector.consumeDialerFailure()
        ), generation)
    }

    private fun restartTunnelAfterAppResume() = restartTunnel("Restoring VPN after app resume...")

    private fun restartTunnel(message: String) {
        if (destroyed || !desiredConnected) return
        if (cleanupJob?.isActive == true) {
            pendingStartAfterCleanup = true
            pendingStartIntent = null
            return
        }
        if (
            vpnInterface == null &&
            core.state.value != TunnelCoreState.Connected &&
            core.state.value != TunnelCoreState.Starting &&
            core.state.value != TunnelCoreState.Stopping
        ) {
            startTunnel(null)
            return
        }
        pendingStartAfterCleanup = true
        pendingStartIntent = null
        cleanupTunnel(
            finalState = TunnelState.Starting,
            finalMessage = message,
            publishStopping = false,
            stopService = false,
            retainInterface = true
        )
    }

    private fun startTunnel(intent: Intent?) {
        if (destroyed) return
        val alreadyForeground = foregroundStarted
        if (!alreadyForeground) {
            // Deliver foreground promotion even when a pending cleanup queues this start.
            createNotificationChannel()
            startForegroundCompat(buildNotification("Starting VPN"))
            foregroundStarted = true
        }
        if (shouldQueueStartRequest(cleanupJob?.isActive == true)) {
            pendingStartAfterCleanup = true
            pendingStartIntent = intent?.let(::Intent)
            publishState(
                TunnelState.Starting,
                "Finishing previous VPN cleanup, then reconnecting...",
                tunnelVerified = false
            )
            return
        }
        if (startJob?.isActive == true) {
            return
        }
        if (handleExistingTunnelStart(intent)) {
            return
        }

        val requestedRawProfile = intent?.getStringExtra(EXTRA_RAW_PROFILE_URI)
        val requestedAccountId = intent?.getStringExtra(EXTRA_ACCOUNT_ID)
        val requestedMode = intent?.getStringExtra(EXTRA_VPN_ENGINE_MODE)
            ?.let(VpnEngineMode::fromStorage)

        if (alreadyForeground) updateNotification("Starting VPN")
        publishState(TunnelState.Starting, "Starting full-device VPN and verifying its route...")
        val lifecycleToken = lifecycleGuard.begin()
        activeLifecycleToken = lifecycleToken
        diagnosticLifecycleToken = lifecycleToken.takeIf {
            BuildConfig.DEBUG && intent?.action == ACTION_START && requestedRawProfile != null &&
                intent.getBooleanExtra(EXTRA_DIAGNOSTIC_SESSION, false)
        }

        startJob = scope.launch {
            lifecycleOperationMutex.withLock {
                try {
                    val systemStart = intent?.action == VpnService.SERVICE_INTERFACE ||
                        (intent == null && systemAlwaysOnEnabled() == true)
                    if (intent == null && secureStore
                            .getString(PREF_DESIRED_CONNECTED, "true") == "false" && !systemStart
                    ) {
                        withContext(Dispatchers.Main) { stopTunnel() }
                        return@withLock
                    }
                    // Hold capture before native ownership or wake waits; a failed
                    // connection must not select a direct exit. Only the settings that
                    // shape the interface come first: a second interface right after the
                    // first takes a busy Android up to a second to attach, and what apps
                    // look up meanwhile is lost for five seconds.
                    if (vpnInterface == null) {
                        routingPolicy = RoutingPolicy()
                        runCatching {
                            ipv4Only = vpnPreferences.isIpv4OnlyEnabled()
                            fastDnsEnabled = vpnPreferences.isFastDnsEnabled()
                            routingPolicy = vpnPreferences.getRoutingPolicy()
                        }
                    }
                    val captureExclusions = routingPolicy.excludedPackages
                    // A start without an intent may follow the death of our process; see TunKeeper.
                    val left = if (vpnInterface == null && intent == null) tunKeeper.takeBack(tunShape()) else null
                    var tun = vpnInterface ?: left?.let { useTunInterface(lifecycleToken, it, tunShape()) }
                        ?: installTunInterface(lifecycleToken)
                    registerUnderlyingNetworkMonitor()
                    val captureWasIpv4Only = vpnInterfaceIpv4Only ?: ipv4Only
                    if (intent != null) secureStore.putString(PREF_DESIRED_CONNECTED, "true")
                    requestedEngineMode = requestedMode ?: vpnPreferences.getMode()
                    fastDnsEnabled = vpnPreferences.isFastDnsEnabled()
                    ipv4Only = vpnPreferences.isIpv4OnlyEnabled()
                    dpiCompatibilityEnabled = vpnPreferences.isDpiCompatibilityEnabled()
                    cloudflareCodespaces = if (vpnPreferences.getExitRoute() == ExitRoute.Cloudflare)
                        vpnPreferences.getCloudflareReady() else emptySet()
                    // A controlled diagnostic compares one edge, never a pool of sibling profiles.
                    val singleEdge = diagnosticLifecycleToken == lifecycleToken &&
                        intent?.getBooleanExtra(EXTRA_SINGLE_EDGE, false) == true
                    seamlessFailoverEnabled = !singleEdge && vpnPreferences.isSeamlessFailoverEnabled()
                    routingPolicy = vpnPreferences.getRoutingPolicy()
                    localProxyPort = vpnPreferences.getLocalProxyPort().takeIf { vpnPreferences.isLocalProxyEnabled() }
                    if (captureWasIpv4Only != ipv4Only || vpnInterfaceFastDns != fastDnsEnabled ||
                        captureExclusions != routingPolicy.excludedPackages) {
                        tun = installTunInterface(lifecycleToken)
                    }
                    // Stop clears the old session cache, not saved profiles.
                    // Android must still be able to start the current selection
                    // when always-on is enabled later or after a reboot.
                    val systemProfile = if (systemStart) selectedProfileForSystemStart() else null
                    val rawProfile = requestedRawProfile ?: systemProfile?.rawUri ?: restoreLastRawProfile()
                        ?: throw IllegalStateException(
                            "No valid active VLESS profile. Import and select a profile first."
                        )
                    activeAccountId = requestedAccountId ?: systemProfile?.accountId ?: restoreLastAccountId()
                    activeStandbyName = null
                    val profile = VlessUriParser.parse(rawProfile).getOrElse {
                        throw IllegalStateException(
                            "No valid active VLESS profile. Import and select a profile first.",
                            it
                        )
                    }
                    if (!lifecycleGuard.isCurrent(lifecycleToken)) {
                        return@withLock
                    }
                    profileBindingFailure(profile, activeAccountId)?.let {
                        throw IllegalStateException(it)
                    }
                    if (diagnosticLifecycleToken != lifecycleToken) rememberLastProfileContext(rawProfile, activeAccountId)

                    if (!lifecycleGuard.isCurrent(lifecycleToken)) {
                        return@withLock
                    }
                    activeProfile = profile
                    if (!awaitUnderlyingNetwork(lifecycleToken, tun)) {
                        return@withLock
                    }
                    if (!isTunnelCurrent(lifecycleToken, tun)) {
                        return@withLock
                    }

                    val startupNetworkGeneration = underlyingNetworkGeneration.get()
                    startupWake?.cancel()
                    startupWake = startStoppedCodespaceEarly(profile, lifecycleToken)
                    var route = startBestEngineAndVerify(profile, tun, lifecycleToken)
                    if (!isTunnelCurrent(lifecycleToken, tun)) {
                        return@withLock
                    }
                    if (
                        shouldReverifyAfterStartupNetworkChange(
                            routeSuccess = route.success,
                            startupNetworkGeneration = startupNetworkGeneration,
                            currentNetworkGeneration = underlyingNetworkGeneration.get()
                        )
                    ) {
                        route = verifyRouteAfterTransition()
                    }
                    if (!route.success && route.retryAllowed) {
                        markTunnelUnverified("${route.error ?: "Tunnel route check failed"} Recovering...")
                        route = recoverRouteWithWorker(
                            profile,
                            tun,
                            lifecycleToken,
                            route.error ?: "Tunnel route check failed",
                            route.failureScope,
                            startupRecovery = true
                        )
                    }

                    withContext(Dispatchers.Main) {
                        if (!isTunnelCurrent(lifecycleToken, tun)) {
                            return@withContext
                        }
                        if (route.success) {
                            markTunnelVerified("VPN connected and route verified", route.verifiedNetworkGeneration)
                        } else {
                            if (route.retryAllowed) {
                                schedulePersistentReconnect(route.error ?: core.lastError.value ?: "Tunnel route check failed", route.retryAfterMs)
                            } else failClosed(route.error ?: "VPN needs configuration changes")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (lifecycleGuard.isCurrent(lifecycleToken)) {
                        withContext(Dispatchers.Main) {
                            if (lifecycleGuard.isCurrent(lifecycleToken)) {
                                if (e is IOException && vpnInterface != null && activeProfile != null) {
                                    schedulePersistentReconnect(e.localizedMessage ?: "Network unavailable")
                                } else failClosed(e.localizedMessage ?: e.javaClass.simpleName)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleExistingTunnelStart(intent: Intent?): Boolean {
        val coreState = core.state.value
        if (vpnInterface != null && activeProfile == null &&
            coreState in setOf(TunnelCoreState.Disconnected, TunnelCoreState.Error)
        ) return false
        val hasExistingRuntime = vpnInterface != null ||
            coreState == TunnelCoreState.Connected ||
            coreState == TunnelCoreState.Starting ||
            coreState == TunnelCoreState.Stopping
        if (!hasExistingRuntime) return false

        when (
            appResumeAction(
                coreState = coreState,
                hasVpnInterface = vpnInterface != null,
                hasActiveProfile = activeProfile != null,
                cleanupActive = cleanupJob?.isActive == true
            )
        ) {
            AppResumeAction.KeepAlive -> {
                publishState(
                    TunnelState.Starting,
                    "VPN startup is already in progress...",
                    tunnelVerified = false
                )
            }

            AppResumeAction.VerifyRoute -> {
                val verified = VpnStateRepository.state.value.tunnelVerified
                if (verified) {
                    publishState(
                        TunnelState.Connected,
                        "VPN already running",
                        tunnelVerified = true
                    )
                } else {
                    markTunnelUnverified("VPN route is still being verified...")
                    requestRouteReverification(RouteReverifyReason.DeviceWake)
                }
            }

            AppResumeAction.RecoverCore -> {
                markTunnelUnverified("VPN core stopped. Recovering now...")
                scheduleRouteRecovery(
                    core.lastError.value ?: "VPN core stopped while the tunnel interface remained active"
                )
            }

            AppResumeAction.QueueRestart,
            AppResumeAction.RestartTunnel -> {
                pendingStartAfterCleanup = true
                pendingStartIntent = intent?.let(::Intent)
                cleanupTunnel(
                    finalState = TunnelState.Starting,
                    finalMessage = "Repairing incomplete VPN state...",
                    publishStopping = false,
                    stopService = false,
                    retainInterface = true
                )
            }
        }
        return true
    }

    private fun establishTunInterface(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("G2Ray")
            .setMtu(XrayConfigBuilder.VPN_TUN_MTU)
            .addAddress(TUN_IPV4_ADDRESS, 15)
            .addRoute("0.0.0.0", 0)
            .setBlocking(false)
        XrayConfigBuilder.tunDnsServers(fastDnsEnabled).forEach { builder.addDnsServer(it) }

        if (!ipv4Only) {
            builder
                .addAddress("fc00::1", 64)
                .addRoute("::", 0)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMetered(false) }
        }
        // A new interface forgets what was set for the one before it.
        underlyingNetwork?.let { builder.setUnderlyingNetworks(arrayOf(it)) }
        routingPolicy.excludedPackages.filter { it != packageName }.forEach { excluded ->
            try { builder.addDisallowedApplication(excluded) }
            catch (_: android.content.pm.PackageManager.NameNotFoundException) { /* App was uninstalled. */ }
        }
        return builder.establish()
    }

    /** Everything [establishTunInterface] depends on. */
    private fun tunShape(): String =
        "$ipv4Only|$fastDnsEnabled|${routingPolicy.excludedPackages.sorted().joinToString(",")}"

    private fun installTunInterface(lifecycleToken: Long): ParcelFileDescriptor {
        val shape = tunShape()
        val tun = establishTunInterface()
            ?: throw IllegalStateException("Android refused to create the VPN interface")
        return useTunInterface(lifecycleToken, tun, shape)
    }

    private fun useTunInterface(lifecycleToken: Long, tun: ParcelFileDescriptor, shape: String): ParcelFileDescriptor {
        synchronized(this) {
            if (destroyed || !lifecycleGuard.isCurrent(lifecycleToken)) {
                tun.close()
                throw CancellationException("VPN stopped while establishing its interface")
            }
            val old = vpnInterface
            vpnInterfaceShape = shape
            vpnInterface = tun
            vpnInterfaceIpv4Only = ipv4Only
            vpnInterfaceFastDns = fastDnsEnabled
            runCatching { old?.close() }
        }
        return tun
    }

    private fun stopTunnel() {
        activeAccountId?.takeIf { VpnStateRepository.state.value.tunnelVerified }?.let {
            VpnStateRepository.lastVerifiedSession = it to System.currentTimeMillis()
        }
        desiredConnected = false
        pendingStartAfterCleanup = false
        pendingStartIntent = null
        cleanupTunnel(
            finalState = TunnelState.Disconnected,
            finalMessage = "Disconnected",
            publishStopping = true,
            stopService = true,
            clearRememberedProfile = true
        )
    }

    private fun failClosed(message: String) {
        if (vpnInterface == null && desiredConnected && !destroyed && cleanupJob?.isActive != true) {
            runCatching { installTunInterface(activeLifecycleToken) }
        }
        val retainingInterface = vpnInterface != null && !destroyed
        updateNotification(if (retainingInterface) "VPN error: internet blocked" else "VPN failed: no capture interface")
        cleanupTunnel(
            finalState = if (retainingInterface) TunnelState.Blocked else TunnelState.Error,
            finalMessage = if (retainingInterface) {
                "$message Traffic from apps covered by this VPN remains blocked. Retry after correcting the settings, or disconnect explicitly."
            } else {
                "$message No capture interface is available; enable Android's Block connections without VPN."
            },
            publishStopping = false,
            stopService = !retainingInterface,
            retainInterface = retainingInterface
        )
    }

    @Synchronized
    private fun cleanupTunnel(
        finalState: TunnelState,
        finalMessage: String,
        publishStopping: Boolean,
        stopService: Boolean,
        clearRememberedProfile: Boolean = false,
        retainInterface: Boolean = false
    ) {
        pendingCleanupFinalState = finalState
        pendingCleanupFinalMessage = finalMessage
        pendingCleanupStopService = pendingCleanupStopService || stopService
        pendingCleanupRetainInterface = retainInterface && vpnInterface != null &&
            !pendingCleanupStopService && !destroyed
        clearRememberedProfileAfterCleanup =
            clearRememberedProfileAfterCleanup || clearRememberedProfile

        if (cleanupJob?.isActive == true) {
            return
        }

        synchronized(this) {
            activeLifecycleToken = lifecycleGuard.invalidate()
            codespaceIdleWakeTimer.clear()
            failedHandoffGeneration = null
        }
        startJob?.cancel()
        startJob = null
        startupWake?.cancel()
        startupWake = null
        trafficJob?.cancel()
        trafficJob = null
        healthJob?.cancel()
        healthJob = null
        routeRecoveryJob?.cancel()
        routeRecoveryJob = null
        reconnectRetryJob?.cancel()
        reconnectRetryJob = null
        cancelEdgeRefresh()
        standbyHandoffJob?.cancel()
        standbyHandoffJob = null
        standbyLastFailedAttemptMs = 0L
        // Cancellation may happen before recovery enters its try/finally block.
        routeRecoveryInProgress = false
        routeReverifyJob?.cancel()
        routeReverifyJob = null
        networkHandoffJob?.cancel()
        networkHandoffJob = null
        // A retained guard still needs protected physical-network access for
        // manual wake. Only the packet/core runtime is stopped in that case.
        if (!pendingCleanupRetainInterface) unregisterUnderlyingNetworkMonitor()
        synchronized(sessionProfileHealth) {
            sessionProfileHealth.clear()
        }
        val tunToClose = vpnInterface
        if (!pendingCleanupRetainInterface) vpnInterface = null
        activeProfile = null
        loadedStandbyPair = null
        activeStandbyName = null

        if (publishStopping) {
            publishState(TunnelState.Stopping, "Stopping VPN...")
        } else if (pendingCleanupRetainInterface) {
            publishState(finalState, finalMessage, tunnelVerified = false)
        }

        cleanupJob = scope.launch {
            lifecycleOperationMutex.withLock {
                if (!desiredConnected) {
                    runCatching { secureStore.putString(PREF_DESIRED_CONNECTED, "false") }
                }
                runCatching { fullVpnDataPathProbe.reset() }
                runCatching { stopActivePacketEngine() }
                runCatching { core.stop() }
                synchronized(this@G2RayVpnService) {
                    if (!pendingCleanupRetainInterface) {
                        if (vpnInterface === tunToClose) vpnInterface = null
                        runCatching { tunToClose?.close() }
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (clearRememberedProfileAfterCleanup) {
                    withContext(Dispatchers.IO) {
                        clearLastRawProfile()
                        clearRememberedProfileAfterCleanup = false
                    }
                }
                synchronized(this@G2RayVpnService) {
                    // Stop or destruction may arrive after the IO close decision.
                    if (!pendingCleanupRetainInterface) {
                        unregisterUnderlyingNetworkMonitor()
                        val lateTun = vpnInterface
                        vpnInterface = null
                        vpnInterfaceIpv4Only = null
                        vpnInterfaceFastDns = null
                        runCatching { lateTun?.close() }
                    }
                    val stateAfterCleanup = pendingCleanupFinalState
                    val messageAfterCleanup = pendingCleanupFinalMessage
                    val shouldStopService = pendingCleanupStopService
                    pendingCleanupStopService = false
                    if (canPublishServiceState()) {
                        if (!pendingCleanupRetainInterface) {
                            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
                        } else {
                            updateNotification(messageAfterCleanup)
                        }
                        publishState(stateAfterCleanup, messageAfterCleanup)
                    }
                    val restartAfterCleanup = pendingStartAfterCleanup && desiredConnected && !destroyed
                    val restartIntent = pendingStartIntent
                    pendingStartAfterCleanup = false
                    pendingStartIntent = null
                    cleanupJob = null
                    if (restartAfterCleanup) {
                        startTunnel(restartIntent)
                    } else if (shouldStopService) {
                        // A bound VPN service can outlive stopSelf(). Release
                        // foreground ownership so the next start promotes it.
                        if (foregroundStarted) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            foregroundStarted = false
                        }
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun publishState(
        tunnelState: TunnelState,
        message: String,
        tunnelVerified: Boolean = tunnelState == TunnelState.Connected
    ) {
        if (!canPublishServiceState()) return
        refreshSystemProtectionState()
        val resetSpeed = tunnelState != TunnelState.Connected || !tunnelVerified
        val routeState = when {
            tunnelState == TunnelState.Error || tunnelState == TunnelState.Blocked -> RouteState.Error
            tunnelState == TunnelState.Connected && tunnelVerified -> RouteState.Ready
            tunnelState == TunnelState.Disconnected || tunnelState == TunnelState.Disabled -> RouteState.Unknown
            else -> RouteState.Settling
        }
        val hasMeasuredTunnelTraffic = tunnelState == TunnelState.Connected && tunnelVerified && when (activeEngine) {
            ActiveVpnEngine.Hev -> hevTunnelRunning
            ActiveVpnEngine.XrayNative -> nativeTrafficSource.snapshot() != null
            null -> false
        }
        VpnStateRepository.state.update { previous ->
            previous.copy(
                routeState = routeState,
                tunnelState = tunnelState,
                message = message,
                routeReady = tunnelState == TunnelState.Connected && tunnelVerified,
                activeAccountId = if (tunnelState == TunnelState.Connected) activeAccountId else previous.activeAccountId,
                usingStandby = tunnelState == TunnelState.Connected && activeStandbyName != null,
                tunnelVerified = tunnelVerified,
                downloadBps = if (resetSpeed || !hasMeasuredTunnelTraffic) 0 else previous.downloadBps,
                uploadBps = if (resetSpeed || !hasMeasuredTunnelTraffic) 0 else previous.uploadBps,
                totalRxBytes = if (resetSpeed || !hasMeasuredTunnelTraffic) 0 else previous.totalRxBytes,
                totalTxBytes = if (resetSpeed || !hasMeasuredTunnelTraffic) 0 else previous.totalTxBytes,
                activeVpnEngine = when (tunnelState) {
                    TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error, TunnelState.Blocked -> null
                    else -> activeEngine
                },
                tunnelTrafficSource = when {
                    !hasMeasuredTunnelTraffic -> TunnelTrafficSource.Unavailable
                    activeEngine == ActiveVpnEngine.Hev -> TunnelTrafficSource.HevTun
                    activeEngine == ActiveVpnEngine.XrayNative -> TunnelTrafficSource.NativeUid
                    else -> TunnelTrafficSource.Unavailable
                }
            )
        }
    }

    private fun isTunnelCurrent(token: Long, tun: ParcelFileDescriptor): Boolean {
        return lifecycleGuard.isCurrent(token) &&
            cleanupJob?.isActive != true &&
            vpnInterface === tun
    }

    private fun publishSpeed(speed: TrafficSpeed) {
        VpnStateRepository.state.updateTunnelTraffic(speed)
    }

    private fun startTrafficUpdates() {
        val engine = activeEngine ?: return
        if (trafficJob?.isActive == true || (engine == ActiveVpnEngine.Hev && !hevTunnelRunning)) return
        // Use one snapshot per tick for both the UI and stall detection. Native
        // UID counters are only hints; they include protected control traffic.
        val native = engine == ActiveVpnEngine.XrayNative
        val sampler = TrafficSpeedSampler(if (native) nativeTrafficSource else HevTunnelByteSource())
        trafficJob = scope.launch {
            var notificationTick = 0
            var lastTrafficAtMs = SystemClock.elapsedRealtime()
            var window = trafficWindow(engine, null, sampler.sample(), lastTrafficAtMs)
            while (isActive && core.state.value == TunnelCoreState.Connected) {
                delay(1_000L)
                if (engine != activeEngine) return@launch
                val speed = sampler.sample()
                val nowMs = SystemClock.elapsedRealtime()
                val previous = window
                window = trafficWindow(engine, previous, speed, nowMs)
                if (!speed.sampleValid) {
                    // An unavailable snapshot cannot establish a stall or a zero speed.
                    lastTrafficAtMs = nowMs
                    continue
                }
                if (
                    shouldReverifyAfterIdleTraffic(
                        engine = engine,
                        idleDurationMs = (nowMs - lastTrafficAtMs).coerceAtLeast(0L),
                        rxBps = speed.rxBps,
                        txBps = speed.txBps,
                        timeSinceLastReverifyMs = timeSinceLastPromptReverify(
                            RouteReverifyReason.IdleTraffic, nowMs
                        )
                    )
                ) {
                    requestPromptRouteReverification(RouteReverifyReason.IdleTraffic, nowMs)
                }
                if (
                    window != null && !waitingForUnderlyingNetwork && shouldProbeTrafficWindow(
                        engine, window, speed, nowMs,
                        timeSinceLastPromptReverify(RouteReverifyReason.ActiveStall, nowMs)
                    )
                ) {
                    requestPromptRouteReverification(RouteReverifyReason.ActiveStall, nowMs)
                }
                if (speed.rxBps > 0L || speed.txBps > 0L) lastTrafficAtMs = nowMs
                withContext(Dispatchers.Main) {
                    notificationTick++
                    if (notificationTick >= 4) {
                        notificationTick = 0
                        updateNotification(SpeedFormatter.formatNotification(speed, approximate = native))
                    }
                    publishSpeed(speed)
                }
            }
        }
    }

    private fun startCoreHealthMonitor() {
        if (healthJob?.isActive == true) {
            return
        }
        healthJob = scope.launch {
            var routeFailureCount = 0
            var nextRouteHealthCheckAt = SystemClock.elapsedRealtime() + ROUTE_HEALTH_CHECK_INTERVAL_MS
            var previousMeasuredTraffic = currentMeasuredTrafficSnapshot()
            while (isActive && (core.state.value == TunnelCoreState.Connected || standbyHandoffInProgress)) {
                delay(CORE_STATE_CHECK_INTERVAL_MS)
                // Only a core swap needs exclusive access. Keep checking the live
                // route while either provider request or shutdown polling is pending.
                if (standbyHandoffInProgress && core.state.value != TunnelCoreState.Connected) continue
                if (!isActive || routeRecoveryInProgress || core.state.value != TunnelCoreState.Connected) {
                    break
                }
                // Startup, handoff and prompt re-verification share these probe
                // clients. Skip this poll while they own them instead of
                // cancelling one another's requests or queuing stale checks.
                if (!lifecycleOperationMutex.tryLock()) {
                    continue
                }
                try {
                    if (shouldPauseRouteHealthChecks(waitingForUnderlyingNetwork)) {
                        routeFailureCount = 0
                        previousMeasuredTraffic = currentMeasuredTrafficSnapshot()
                        nextRouteHealthCheckAt = SystemClock.elapsedRealtime() + ROUTE_HEALTH_CHECK_INTERVAL_MS
                        continue
                    }
                    if (
                        packetEngineRuntimeStopped(
                            engine = activeEngine,
                            packetEngineExpected = hevTunnelRunning,
                            nativeRuntimeRunning = HevTunController.isRunning()
                        )
                    ) {
                        scheduleRouteRecovery(
                            reason = "HEV packet engine stopped unexpectedly",
                            failureScope = RouteFailureScope.PacketEngine
                        )
                        break
                    }
                    if (!core.refreshRunningState()) {
                        scheduleRouteRecovery(core.lastError.value ?: "Xray stopped unexpectedly")
                        break
                    }
                    val dialerFailure = SocketProtector.consumeDialerFailure()
                    if (!dialerFailure.isNullOrBlank()) {
                        scheduleRouteRecovery(
                            dialerFailure,
                            failureScope = RouteFailureScope.DialerBinding
                        )
                        break
                    }

                    if (routeFailureCount == 0 && !waitingForUnderlyingNetwork) {
                        maybeLaunchStandbyBackupHandoff()
                    }
                    val now = SystemClock.elapsedRealtime()
                    val checkAtEstimate = codespaceIdleWakeTimer.claimDueRouteProbe(now)
                    if (checkAtEstimate || now >= nextRouteHealthCheckAt) {
                        val networkGeneration = underlyingNetworkGeneration.get()
                        val route = diagnoseVpnRoute(resetConnections = false)
                        if (!isActive || routeRecoveryInProgress || core.state.value != TunnelCoreState.Connected) {
                            break
                        }
                        val currentMeasuredTraffic = currentMeasuredTrafficSnapshot()
                        val trafficIsAdvancing = shouldAllowRouteActivityGrace(
                            route, activeEngine, previousMeasuredTraffic, currentMeasuredTraffic
                        )
                        previousMeasuredTraffic = currentMeasuredTraffic
                        if (
                            shouldPauseRouteHealthChecks(waitingForUnderlyingNetwork) ||
                            networkGeneration != underlyingNetworkGeneration.get()
                        ) {
                            routeFailureCount = 0
                            nextRouteHealthCheckAt =
                                SystemClock.elapsedRealtime() + ROUTE_HEALTH_CHECK_INTERVAL_MS
                            continue
                        }
                        var idleRouteLoss = false
                        if (route.success) {
                            routeFailureCount = 0
                            // A signal gap can end while a standby is being prepared, which has to finish first.
                            if (!VpnStateRepository.state.value.tunnelVerified) requestRouteReverification()
                            if (codespaceIdleWakeTimer.needsRefresh(SystemClock.elapsedRealtime())) {
                                observeCodespaceIdleTime()
                            }
                        } else if (route.failureScope == RouteFailureScope.XrayRoute && waitOutSignalGap()) {
                            routeFailureCount = 0
                            requestRouteReverification()
                        } else {
                            routeFailureCount++
                            val recoverNormally = shouldRecoverImmediatelyForLocalSocksFailure(route.error) ||
                                routeHealthFailureRequiresRecovery(routeFailureCount, trafficIsAdvancing)
                            idleRouteLoss = route.failureScope == RouteFailureScope.XrayRoute &&
                                codespaceIdleWakeTimer.isNear(SystemClock.elapsedRealtime())
                            // In this window the provider can corroborate a failed route even
                            // if local byte counters are still moving. A status read alone
                            // never restarts a healthy server or changes the tunnel state.
                            val stoppedNearIdle = !recoverNormally && idleRouteLoss &&
                                confirmIdleShutdown(networkGeneration)
                            if (!routeNetworkIsCurrent(networkGeneration)) {
                                routeFailureCount = 0
                                nextRouteHealthCheckAt = SystemClock.elapsedRealtime() + ROUTE_HEALTH_CHECK_INTERVAL_MS
                                continue
                            }
                            if (recoverNormally || stoppedNearIdle) {
                                scheduleRouteRecovery(
                                    route.error ?: "Tunnel route stopped responding",
                                    failureScope = route.failureScope
                                )
                                break
                            } else {
                                // Confirm a possible stale probe socket before recovery.
                                core.resetRouteProbeConnections()
                                fullVpnDataPathProbe.reset()
                            }
                        }
                        nextRouteHealthCheckAt = SystemClock.elapsedRealtime() +
                            routeHealthCheckDelayMs(
                                routeSuccess = route.success,
                                trafficIsAdvancing = trafficIsAdvancing,
                                routeFailureCount = routeFailureCount,
                                idleRouteLoss = idleRouteLoss
                            )
                    }
                } finally {
                    lifecycleOperationMutex.unlock()
                }
            }
        }
    }

    private fun currentMeasuredTrafficSnapshot(): TrafficBytes? {
        val state = VpnStateRepository.state.value
        if (activeEngine == ActiveVpnEngine.XrayNative) return nativeTrafficSource.snapshot()
        if (activeEngine != ActiveVpnEngine.Hev || state.tunnelTrafficSource != TunnelTrafficSource.HevTun) return null
        // Keep both sides of a comparison in HEV's absolute counter domain.
        // UI totals are baseline-relative, so mixing them after one transient
        // native read failure could look like traffic advanced when it did not.
        return HevTunnelByteSource().snapshot()
    }

    private fun registerIdleTransitionMonitor() {
        if (idleTransitionReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(
                    idleTransitionReceiver,
                    filter,
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(idleTransitionReceiver, filter)
            }
        }.onSuccess {
            idleTransitionReceiverRegistered = true
            if (getSystemService(PowerManager::class.java)?.isInteractive == false) {
                screenOffAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
            }
        }
    }

    private fun unregisterIdleTransitionMonitor() {
        if (!idleTransitionReceiverRegistered) return
        idleTransitionReceiverRegistered = false
        runCatching { unregisterReceiver(idleTransitionReceiver) }
        screenOffAtMs.set(0L)
    }

    @Synchronized
    private fun markTunnelVerified(message: String, expectedNetworkGeneration: Long?): Boolean {
        if (vpnInterface == null || cleanupJob?.isActive == true) return false
        if (core.state.value != TunnelCoreState.Connected || expectedNetworkGeneration == null ||
            !routeNetworkIsCurrent(expectedNetworkGeneration)
        ) {
            // Startup and recovery can wait in the main queue across a handoff.
            // Recheck the current route after their mutex is released, without
            // accepting the old result or blindly restarting a healthy core.
            if (!waitingForUnderlyingNetwork && networkHandoffJob?.isActive != true) {
                queueNetworkVerification(wasWaiting = true)
            }
            return false
        }
        failedHandoffGeneration = null
        lineSilence = null
        reconnectRetryJob?.cancel()
        reconnectRetryJob = null
        val standby = activeStandbyName
        publishState(
            TunnelState.Connected,
            if (standby == null) message else "VPN connected through standby: $standby",
            tunnelVerified = true
        )
        updateNotification(
            if (standby != null) {
                "VPN connected through standby: $standby"
            } else if (activeEngine == ActiveVpnEngine.Hev) {
                "VPN connected (HEV route verified)"
            } else {
                "VPN connected (native route verified)"
            }
        )
        startTrafficUpdates()
        startCoreHealthMonitor()
        observeCodespaceIdleTime()
        scheduleEdgeRefresh(expectedNetworkGeneration)
        return true
    }

    private fun cancelEdgeRefresh() {
        edgeRefreshJob?.cancel()
        edgeRefreshJob = null
    }

    internal fun hasVerifiedPrimary(accountId: String): Boolean {
        val token = activeLifecycleToken
        val tun = vpnInterface ?: return false
        val state = VpnStateRepository.state.value
        return desiredConnected && !destroyed && !waitingForUnderlyingNetwork && isTunnelCurrent(token, tun) &&
            diagnosticLifecycleToken != token && activeAccountId == accountId && activeStandbyName == null &&
            !standbyHandoffInProgress && !routeRecoveryInProgress && state.tunnelState == TunnelState.Connected &&
            state.tunnelVerified && !state.usingStandby
    }

    private fun scheduleEdgeRefresh(generation: Long) {
        val token = activeLifecycleToken
        val tun = vpnInterface ?: return
        val profile = activeProfile ?: return
        if (diagnosticLifecycleToken == token || activeStandbyName != null || standbyHandoffInProgress ||
            edgeRefreshJob?.isActive == true || !TunnelEdgeRefresh.allowed(routingPolicy)
        ) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            fun current() = owner?.isActive == true && edgeRefreshJob === owner &&
                desiredConnected && !destroyed && isTunnelCurrent(token, tun) &&
                routeNetworkIsCurrent(generation) && activeProfile == profile &&
                activeStandbyName == null && !standbyHandoffInProgress && !routeRecoveryInProgress &&
                core.state.value == TunnelCoreState.Connected && VpnStateRepository.state.value.tunnelVerified
            try {
                // Let startup traffic and recovery finish first. No timer, polling or periodic worker.
                delay(2_000)
                if (!current() || !vpnPreferences.isAutoRouteOptimizationEnabled()) return@launch
                val endpoint = RouteEndpoint.from(profile) ?: return@launch
                if (vpnPreferences.edgeHints(listOf(endpoint)).isNotEmpty()) return@launch
                if (!current() || !edgeRefreshCooldown.claim(endpoint, generation, SystemClock.elapsedRealtime())) return@launch
                val ips = TunnelEdgeRefresh.discover(
                    getSystemService(ConnectivityManager::class.java), endpoint, ::current
                )
                if (current() && ips.isNotEmpty()) vpnPreferences.rememberEdgeHints(endpoint, ips)
                if (BuildConfig.DEBUG && current()) Log.i("G2RayVpnService", "edge_refresh count=${ips.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) Log.w("G2RayVpnService", "edge_refresh failed=${error.javaClass.simpleName}")
            }
        }
        edgeRefreshJob = job
        job.start()
    }

    private fun markTunnelUnverified(message: String) {
        cancelEdgeRefresh()
        trafficJob?.cancel()
        trafficJob = null
        publishState(TunnelState.Starting, message, tunnelVerified = false)
        updateNotification(message)
    }

    private data class RouteBinding(val accountId: String, val includeSiblings: Boolean)

    private data class LineSilence(
        val lifecycleToken: Long, val networkGeneration: Long, val sinceMs: Long, val repairTried: Boolean = false
    )

    private fun standbyForCore(profile: G2RayProfile, lifecycleToken: Long): CodespaceStandby? {
        if (diagnosticLifecycleToken == lifecycleToken || activeStandbyName != null) return null
        val peerId = vpnPreferences.getStandbyAccountId() ?: return null
        val wake = activeWakeRecoveryConfig() ?: return null
        val target = idleWakeTarget(profile, lifecycleToken, wake) ?: return null
        if (accountRepository.activeSelection.value.accountId != target.accountId ||
            accountRepository.enabledApiKey(peerId, ApiKeyKind.GITHUB_TOKEN) == null
        ) return null
        // Do not add a network lookup or a circular DNS dependency at startup.
        // Hostname peers still use the regular resolve-and-restart path.
        return selectCodespaceStandby(
            target.accountId, target.codespaceName, profile, peerId,
            accountRepository.accounts.value, accountRepository.profiles.value
        )?.takeIf { SocketProtector.isNumericAddress(it.profile.address) }
    }

    /**
     * Starts the requested packet engine and proves the full-device data path.
     * Auto prefers native Xray TUN for the lower-overhead data path, then lets
     * it fall back once to HEV only when the packet engine itself failed to
     * become healthy. A shared upstream route failure is handled by normal
     * route recovery instead of wasting time on an engine swap.
     */
    private suspend fun startBestEngineAndVerify(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        preferredEngine: ActiveVpnEngine? = null,
        binding: RouteBinding? = null
    ): RunningRouteResult {
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed before engine startup")
        }
        val hevAvailable = HevTunController.isAvailable()
        val selectedEngine = preferredEngine ?: VpnEngineSelector.resolve(
            requestedEngineMode,
            hevAvailable
        )
        val firstResult = startEngineAndVerify(profile, tun, selectedEngine, lifecycleToken, binding)
        val alternateEngine = VpnEngineSelector.fallbackEngine(
            mode = requestedEngineMode,
            active = selectedEngine,
            hevAvailable = hevAvailable,
            activePacketEngineReady = hevTunnelRunning
        )
        if (
            firstResult.success ||
            !firstResult.retryAllowed ||
            firstResult.failureScope == RouteFailureScope.DialerBinding ||
            firstResult.failureScope == RouteFailureScope.EndpointResolution ||
            firstResult.failureScope !in setOf(RouteFailureScope.PacketEngine, RouteFailureScope.Unknown) ||
            alternateEngine == null
        ) {
            return firstResult
        }

        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed before engine fallback")
        }
        stopActivePacketEngine()
        runCatching { core.stop() }
        delay(250)
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed during engine fallback")
        }
        return startEngineAndVerify(profile, tun, alternateEngine, lifecycleToken, binding)
    }

    private suspend fun startEngineAndVerify(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        engine: ActiveVpnEngine,
        lifecycleToken: Long,
        binding: RouteBinding? = null
    ): RunningRouteResult {
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed before engine startup")
        }
        profileBindingFailure(profile, binding?.accountId ?: activeAccountId)?.let {
            return RunningRouteResult(false, it, retryAllowed = false,
                failureScope = RouteFailureScope.Configuration)
        }
        activeEngine = engine
        hevTunnelRunning = false
        val resolutionStartedAt = SystemClock.elapsedRealtime()
        val resolutionNetworkGeneration = underlyingNetworkGeneration.get()
        val runtimeProfiles = try {
            resolveRuntimeProfilesForStartup(
                when {
                    binding == null -> liveRouteProfilesFor(profile)
                    binding.includeSiblings -> liveRouteProfilesFor(profile, binding.accountId)
                    else -> listOf(profile)
                },
                maxProfiles = if (seamlessFailoverEnabled) MAX_LIVE_ROUTE_PROFILES else 1
            ) { address ->
                interruptibleDnsLookup {
                    SocketProtector.resolveTunnelEndpoints(
                        address,
                        maxCandidates = if (seamlessFailoverEnabled) MAX_LIVE_ROUTE_PROFILES else 1,
                        includeIpv6Alternative = !ipv4Only
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            logStartupPhase("endpoint_resolution", engine, resolutionStartedAt, false)
            if (!isTunnelCurrent(lifecycleToken, tun)) {
                return RunningRouteResult(false, "VPN lifecycle changed during endpoint resolution")
            }
            // Return a normal route failure so recovery can reach saved IP
            // profiles even when none qualified as verified live standbys.
            return RunningRouteResult(
                false, "Endpoint resolution failed: ${error.localizedMessage ?: error.javaClass.simpleName}",
                failureScope = if (waitingForUnderlyingNetwork || resolutionNetworkGeneration != underlyingNetworkGeneration.get()) {
                    RouteFailureScope.DialerBinding
                } else RouteFailureScope.EndpointResolution
            )
        }
        currentCoroutineContext().ensureActive()
        logStartupPhase("endpoint_resolution", engine, resolutionStartedAt, true)
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed during endpoint resolution")
        }
        if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
            return RunningRouteResult(
                false, "Physical network changed during endpoint resolution",
                failureScope = RouteFailureScope.DialerBinding
            )
        }
        val runtimeProfile = runtimeProfiles.first()
        val datDir = RoutingGeoData.prepare(this, routingPolicy)
        SocketProtector.clearDialerFailure()
        val coreStartedAt = SystemClock.elapsedRealtime()
        loadedStandbyPair = null
        val primaryId = activeAccountId
        val peer = if (primaryId != null && binding == null) {
            runCatching { standbyForCore(profile, lifecycleToken) }.getOrNull()
        } else null
        val peerAlternatives = if (peer != null && seamlessFailoverEnabled) {
            runCatching {
                val candidates = liveRouteProfilesFor(peer.profile, peer.accountId, runtimeProfile.address)
                XrayConfigBuilder.standbyRoutes(peer.profile, candidates).drop(1)
            }.getOrDefault(emptyList())
        } else emptyList()
        fun G2RayProfile.withExit() = CloudflareExit.markIfReady(this, cloudflareCodespaces)
        suspend fun launchCore(standby: G2RayProfile?) = core.start(
            profile = runtimeProfile.withExit(),
            tunFd = tun.fd,
            datDir = datDir,
            protectSocket = SocketProtector::protectAndBindDialer,
            protectListenerSocket = SocketProtector::protect,
            engine = engine,
            fakeDnsEnabled = fastDnsEnabled,
            ipv4Only = ipv4Only,
            dpiCompatibilityEnabled = dpiCompatibilityEnabled,
            fallbackProfiles = runtimeProfiles.drop(1).map { it.withExit() },
            standbyProfile = standby?.withExit(),
            standbyAlternatives = if (standby == null) emptyList() else peerAlternatives.map { it.withExit() },
            routingPolicy = routingPolicy,
            localProxyPort = localProxyPort
        )
        launchCore(peer?.profile)
        if (peer != null && primaryId != null) {
            if (core.state.value == TunnelCoreState.Connected) {
                loadedStandbyPair = LoadedStandbyPair(primaryId, profile, peer, peerAlternatives)
            } else if (isTunnelCurrent(lifecycleToken, tun) && routeNetworkIsCurrent(resolutionNetworkGeneration)) {
                // An optional peer must never make a valid primary unusable.
                currentCoroutineContext().ensureActive()
                launchCore(null)
            }
        }
        VpnStateRepository.localProxyPort.value = core.activeLocalProxyPort
        logStartupPhase("core_start", engine, coreStartedAt, core.state.value == TunnelCoreState.Connected)
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed while Xray was starting")
        }
        currentCoroutineContext().ensureActive()
        if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
            return routeOnCurrentNetwork(RunningRouteResult(false), resolutionNetworkGeneration)
        }
        if (core.state.value != TunnelCoreState.Connected) {
            return core.startupFailureResult()
        }

        if (engine == ActiveVpnEngine.Hev) {
            val attachStartedAt = SystemClock.elapsedRealtime()
            val socksPort = core.activeSocksPort()
                ?: return RunningRouteResult(false, "HEV SOCKS listener was not initialized")
            try {
                HevTunController.start(
                    filesDir = filesDir,
                    tunFd = tun.fd,
                    socksPort = socksPort,
                    mtu = XrayConfigBuilder.VPN_TUN_MTU,
                    ipv4Only = ipv4Only
                )
                hevTunnelRunning = true
                // Give the native forwarding loop a moment to attach before the
                // control-plane probe decides whether Auto should fall back.
                delay(250)
                if (!isTunnelCurrent(lifecycleToken, tun)) {
                    return RunningRouteResult(false, "VPN lifecycle changed while HEV was starting")
                }
                if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
                    return routeOnCurrentNetwork(RunningRouteResult(false), resolutionNetworkGeneration)
                }
                if (HevTunController.statsOrNull() == null) {
                    stopActivePacketEngine()
                    return RunningRouteResult(false, "HEV TUN started but did not expose a healthy native statistics channel")
                }
                logStartupPhase("packet_attach", engine, attachStartedAt, true)
            } catch (e: CancellationException) {
                stopActivePacketEngine()
                throw e
            } catch (e: Exception) {
                stopActivePacketEngine()
                return RunningRouteResult(
                    false,
                    "HEV TUN could not start: ${e.localizedMessage ?: e.javaClass.simpleName}"
                )
            }
        }

        val probeResetStartedAt = SystemClock.elapsedRealtime()
        fullVpnDataPathProbe.reset()
        logStartupPhase("probe_reset", engine, probeResetStartedAt, true)
        val fullPathStartedAt = SystemClock.elapsedRealtime()
        var fullPath = fullVpnDataPathProbe.probe()
        currentCoroutineContext().ensureActive()
        if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
            return routeOnCurrentNetwork(fullPath, resolutionNetworkGeneration)
        }
        if (!fullPath.success && engine == ActiveVpnEngine.Hev) {
            delay(400)
            if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
                return routeOnCurrentNetwork(fullPath, resolutionNetworkGeneration)
            }
            fullVpnDataPathProbe.reset()
            fullPath = fullVpnDataPathProbe.probe()
        }
        currentCoroutineContext().ensureActive()
        if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
            return routeOnCurrentNetwork(fullPath, resolutionNetworkGeneration)
        }
        logStartupPhase("full_path", engine, fullPathStartedAt, fullPath.success)
        if (fullPath.success) return routeOnCurrentNetwork(fullPath, resolutionNetworkGeneration)
        // A successful TUN proof already includes SOCKS/core/remote transport.
        // Probe SOCKS separately only to diagnose a failed full-device path.
        val socksDiagnosisStartedAt = SystemClock.elapsedRealtime()
        val xrayRoute = core.verifyRunningRoute()
        currentCoroutineContext().ensureActive()
        if (!routeNetworkIsCurrent(resolutionNetworkGeneration)) {
            return routeOnCurrentNetwork(xrayRoute, resolutionNetworkGeneration)
        }
        logStartupPhase("socks_diagnosis", engine, socksDiagnosisStartedAt, xrayRoute.success)
        var diagnosed = classifyVpnRouteHealth(
            fullPath = fullPath,
            xrayRoute = xrayRoute,
            dialerFailure = SocketProtector.consumeDialerFailure()
        )
        // Until the first asynchronous leastPing result, both TUN and SOCKS
        // can hit the same refused fallback. Restarting loses that in-flight
        // measurement. Give a multi-edge core one fresh proof, never a pass.
        val observerRetry = runtimeProfiles.size > 1 && diagnosed.failureScope == RouteFailureScope.XrayRoute &&
            fullPath.retryAllowed && xrayRoute.retryAllowed &&
            !shouldRecoverImmediatelyForLocalSocksFailure(xrayRoute.error) &&
            SystemClock.elapsedRealtime() - fullPathStartedAt < OBSERVER_STARTUP_WINDOW_MS - OBSERVER_CONFIRM_DELAY_MS
        if (
            (observerRetry || shouldConfirmNativeStartupPacketFailure(engine, diagnosed)) &&
            isTunnelCurrent(lifecycleToken, tun) && core.state.value == TunnelCoreState.Connected &&
            routeNetworkIsCurrent(resolutionNetworkGeneration)
        ) {
            val confirmationStartedAt = SystemClock.elapsedRealtime()
            if (observerRetry) delay(OBSERVER_CONFIRM_DELAY_MS)
            fullVpnDataPathProbe.reset()
            currentCoroutineContext().ensureActive()
            if (!isTunnelCurrent(lifecycleToken, tun) || !routeNetworkIsCurrent(resolutionNetworkGeneration)) {
                return RunningRouteResult(false, "VPN lifecycle or physical network changed during startup confirmation",
                    failureScope = RouteFailureScope.DialerBinding)
            }
            val confirmed = if (observerRetry) {
                val remaining = OBSERVER_STARTUP_WINDOW_MS - (SystemClock.elapsedRealtime() - fullPathStartedAt)
                withTimeoutOrNull(minOf(remaining, 2_500L)) { fullVpnDataPathProbe.probe() }
            } else fullVpnDataPathProbe.probe()
            logStartupPhase(if (observerRetry) "startup_observer_confirm" else "startup_packet_confirm",
                engine, confirmationStartedAt, confirmed?.success == true)
            currentCoroutineContext().ensureActive()
            if (!isTunnelCurrent(lifecycleToken, tun) || !routeNetworkIsCurrent(resolutionNetworkGeneration)) {
                return RunningRouteResult(false, "VPN lifecycle or physical network changed during startup confirmation",
                    failureScope = RouteFailureScope.DialerBinding)
            }
            if (confirmed != null) {
                diagnosed = classifyVpnRouteHealth(confirmed, xrayRoute, SocketProtector.consumeDialerFailure())
            }
        }
        if (!diagnosed.success && diagnosed.failureScope == RouteFailureScope.PacketEngine && engine == ActiveVpnEngine.Hev) {
            stopActivePacketEngine()
        }
        return routeOnCurrentNetwork(diagnosed, resolutionNetworkGeneration)
    }

    private fun logStartupPhase(phase: String, engine: ActiveVpnEngine?, startedAt: Long, success: Boolean) {
        if (BuildConfig.DEBUG) {
            Log.i("G2RayVpnService", "startup_phase=$phase engine=$engine " +
                "elapsed_ms=${(SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)} success=$success")
        }
    }

    private fun liveRouteProfilesFor(selected: G2RayProfile): List<G2RayProfile> =
        liveRouteProfilesFor(selected, activeAccountId ?: accountRepository.activeSelection.value.accountId)

    private fun liveRouteProfilesFor(
        selected: G2RayProfile, accountId: String?, peerControlAddress: String? = null
    ): List<G2RayProfile> {
        if (!seamlessFailoverEnabled) return listOf(selected)
        val sessionHealth = sessionProfileHealthSnapshot()
        val nowMs = System.currentTimeMillis()
        val networkKey = (application as G2RayApplication).routeMeasurementContext.keyFor(underlyingNetwork)
        // Recovery can change transport, but the live pool cannot. Do not let
        // older templates on the same IPs consume slots before eligibility checks.
        val template = VlessUriParser.transportTemplateKey(selected)
        val compatible = parsedProfilesForAccount(accountId)
            .filter { (stored, parsed) ->
                stored.rawUri != selected.rawUri && VlessUriParser.transportTemplateKey(parsed) == template
            }
            .toList()
        val order = alternativeProfileOrder(compatible.map { it.first }, sessionHealth, networkKey, nowMs)
        val parsedCandidates = compatible
            // Prefer a backup whose download worked here; a fast small reply proves less.
            .sortedWith(
                compareByDescending<Pair<StoredG2RayProfile, G2RayProfile>> { (stored, _) ->
                    stored.hasProvenDownload(nowMs, networkKey, PROVEN_DOWNLOAD_MAX_AGE_MS)
                }.thenBy(order) { it.first }
            )
        return selectLiveRouteProfiles(
            selected,
            parsedCandidates,
            sessionHealth,
            nowMs,
            networkKey,
            maxProfiles = MAX_LIVE_ROUTE_PROFILES,
            peerControlAddress = peerControlAddress
        )
    }

    private fun stopActivePacketEngine() {
        if (hevTunnelRunning) {
            HevTunController.stop()
        }
        hevTunnelRunning = false
    }

    private data class WakeRecoveryConfig(
        val request: CodespaceWakeRequest,
        val workerApiKeyId: String?,
        val githubApiKeyId: String?,
        val accountId: String,
        val accountEnabled: Boolean
    )

    private fun activeWakeRecoveryConfig(accountId: String? = activeAccountId): WakeRecoveryConfig? {
        val selection = accountRepository.activeSelection.value
        val account = accountRepository.accounts.value.firstOrNull { it.id == (accountId ?: selection.accountId) }
            ?: return null
        val workerKey = accountRepository.apiKeys.value.firstOrNull {
            it.id == selection.apiKeyId && it.accountId == account.id && it.enabled &&
                it.kind == ApiKeyKind.WORKER_WAKE_SECRET
        } ?: accountRepository.enabledApiKey(account.id, ApiKeyKind.WORKER_WAKE_SECRET)
        val githubKey = accountRepository.enabledApiKey(account.id, ApiKeyKind.GITHUB_TOKEN)
        val controlPlane = accountRepository.workerControlPlane.value
        val workerBaseUrls = controlPlane?.workerBaseUrls()?.takeIf { it.isNotEmpty() }
            ?: account.workerBaseUrls()
        val secret = controlPlane?.encryptedWakeSecret?.takeIf { it.isNotBlank() }
            ?: workerKey?.encryptedValue
        val request = CodespaceWakeRequest(
            mode = account.wakeMode,
            githubCodespaceName = account.codespaceName.orEmpty(),
            workerCodespaceId = account.workerCodespaceId ?: account.codespaceName,
            workerBaseUrls = workerBaseUrls,
            workerSecret = secret,
            githubToken = githubKey?.encryptedValue
        )
        if (
            WakeBackendSelector.order(
                mode = request.mode,
                workerConfigured = request.workerConfigured,
                githubDirectConfigured = request.githubDirectConfigured
            ).isEmpty()
        ) {
            return null
        }
        return WakeRecoveryConfig(
            request = request,
            workerApiKeyId = workerKey?.id,
            githubApiKeyId = githubKey?.id,
            accountId = account.id,
            accountEnabled = account.enabled
        )
    }

    private fun idleWakeTarget(
        profile: G2RayProfile,
        lifecycleToken: Long,
        wake: WakeRecoveryConfig
    ): IdleWakeTarget? {
        val request = wake.request
        val codespaceName = request.githubCodespaceName.trim()
        if (wake.accountId != activeAccountId || !wake.accountEnabled ||
            !CodespaceProfileIdentity.matches(profile, codespaceName) ||
            WakeBackendSelector.order(request.mode, request.workerConfigured, request.githubDirectConfigured)
                .firstOrNull() != WakeControlBackend.GITHUB_DIRECT
        ) return null
        return IdleWakeTarget(lifecycleToken, wake.accountId, codespaceName)
    }

    private fun observeCodespaceIdleTime() {
        if (standbyHandoffInProgress) return
        val tun = vpnInterface ?: return
        val profile = activeProfile ?: return
        val wake = if (activeAccountId != null && CodespaceProfileIdentity.hasKnownOrigin(profile)) {
            activeWakeRecoveryConfig()
        } else null
        val target = wake?.let { idleWakeTarget(profile, activeLifecycleToken, it) }
        val githubToken = wake?.request?.githubToken
        if (target == null || githubToken == null) {
            codespaceIdleWakeTimer.clear()
            return
        }
        if (!codespaceIdleWakeTimer.canObserve(target, SystemClock.elapsedRealtime())) return

        scope.launch {
            if (!isTunnelCurrent(target.lifecycleToken, tun) || waitingForUnderlyingNetwork) return@launch
            if (!codespaceIdleWakeTimer.beginObservation(target, SystemClock.elapsedRealtime())) return@launch
            val status = githubCoordinator.readIdleStatus(target.codespaceName, githubToken)
            synchronized(this@G2RayVpnService) {
                // Lifecycle and account bind this metadata; LTE/Wi-Fi handoffs do not invalidate it.
                if (isTunnelCurrent(target.lifecycleToken, tun)) {
                    val currentWake = activeWakeRecoveryConfig() ?: return@synchronized
                    val currentProfile = activeProfile ?: return@synchronized
                    if (idleWakeTarget(currentProfile, target.lifecycleToken, currentWake) == target) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if (status != null) codespaceIdleWakeTimer.observe(target, status, System.currentTimeMillis(), nowMs)
                        if (BuildConfig.DEBUG) {
                            val remaining = codespaceIdleWakeTimer.confirmedRemainingMs(target, nowMs)
                            Log.i("G2RayVpnService", "idle_read received=${status != null} remaining_ms=$remaining")
                        }
                    }
                }
            }
        }
    }

    private suspend fun stopCodespaceViaGitHub(token: String, codespaceName: String): Boolean {
        val normalizedToken = token.trim()
        val normalizedName = codespaceName.trim()
        if (normalizedToken.isEmpty() || normalizedName.isEmpty()) return false
        return try {
            val response = githubStopApiService.stopCodespace(normalizedName, "Bearer $normalizedToken")
            if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_stop http=${response.code()}")
            response.errorBody()?.close()
            response.isSuccessful && response.body()?.name == normalizedName
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_stop error=${error.javaClass.simpleName}")
            false
        }
    }

    private fun maybeLaunchStandbyBackupHandoff() {
        if (standbyHandoffInProgress || routeRecoveryInProgress || waitingForUnderlyingNetwork || !desiredConnected) return
        val nowMs = SystemClock.elapsedRealtime()
        // The ordinary health tick also runs for standalone profiles. Do not
        // read account credentials unless this session has an idle estimate.
        if (activeAccountId == null || !codespaceIdleWakeTimer.isNear(nowMs)) return
        if (standbyLastFailedAttemptMs > 0L && nowMs - standbyLastFailedAttemptMs < 45_000L) return
        val tun = vpnInterface ?: return
        val currentProfile = activeProfile ?: return
        val lifecycleToken = activeLifecycleToken
        if (diagnosticLifecycleToken == lifecycleToken || !isTunnelCurrent(lifecycleToken, tun)) return
        val initialGeneration = underlyingNetworkGeneration.get()
        val currentWake = activeWakeRecoveryConfig() ?: return
        val target = idleWakeTarget(currentProfile, lifecycleToken, currentWake) ?: return
        val currentCodespace = target.codespaceName
        val currentToken = currentWake.request.githubToken?.takeIf { it.isNotBlank() } ?: return
        if (!codespaceIdleWakeTimer.isInStandbyPrewarmWindow(target, nowMs)) return

        val runningOnStandby = activeStandbyName != null
        val configuredStandbyId = runCatching { vpnPreferences.getStandbyAccountId() }.getOrNull() ?: return
        val savedPrimaryId = accountRepository.activeSelection.value.accountId
        val peerAccountId = StandbyBackupHandoff.resolvePeerAccountId(
            currentAccountId = target.accountId,
            activeStandbyName = activeStandbyName,
            configuredStandbyAccountId = configuredStandbyId,
            savedPrimaryAccountId = savedPrimaryId
        ) ?: return
        // An unavailable keystore is not evidence of unused quota. Skip only
        // the optional handoff; the active health monitor must keep running.
        fun blockedOrUnreadable(accountId: String): Boolean = try {
            quotaEstimates.isConfirmedBlocked(accountId)
        } catch (_: Exception) {
            true
        }
        val candidate = StandbyBackupHandoff.selectCandidate(
            primaryAccountId = target.accountId,
            primaryCodespaceName = currentCodespace,
            primaryProfile = currentProfile,
            standbyAccountId = peerAccountId,
            accounts = accountRepository.accounts.value,
            profiles = accountRepository.profiles.value,
            apiKeys = accountRepository.apiKeys.value,
            isQuotaBlocked = ::blockedOrUnreadable
        ) ?: return

        val job = scope.launch(start = CoroutineStart.LAZY) {
            var refreshIdleTimerAfterHandoff = false
            var needsRecoveryAfterRollbackFailure = false
            val owner = currentCoroutineContext()[Job]
            val peerStartProvenance = java.util.concurrent.atomic.AtomicReference(GitHubStartProvenance.NO_START_SENT)
            var peerSession: String? = null

            fun peerStillConfigured(): Boolean {
                val latestStandbyId = runCatching { vpnPreferences.getStandbyAccountId() }.getOrNull()
                if (latestStandbyId != configuredStandbyId) return false
                val latestSavedPrimaryId = accountRepository.activeSelection.value.accountId
                if (latestSavedPrimaryId != savedPrimaryId || activeWakeRecoveryConfig(target.accountId) != currentWake) return false
                return StandbyBackupHandoff.selectCandidate(
                    primaryAccountId = target.accountId,
                    primaryCodespaceName = currentCodespace,
                    primaryProfile = currentProfile,
                    standbyAccountId = peerAccountId,
                    accounts = accountRepository.accounts.value,
                    profiles = accountRepository.profiles.value,
                    apiKeys = accountRepository.apiKeys.value,
                    isQuotaBlocked = ::blockedOrUnreadable
                ) == candidate
            }

            fun currentOperation() = owner?.isActive == true && standbyHandoffJob === owner &&
                desiredConnected && !destroyed && !routeRecoveryInProgress && isTunnelCurrent(lifecycleToken, tun) &&
                routeNetworkIsCurrent(initialGeneration) && peerStillConfigured()

            fun canStopInactiveOrigin(accountId: String, profile: G2RayProfile): Boolean =
                currentOperation() && activeAccountId == accountId && activeProfile == profile &&
                    core.state.value == TunnelCoreState.Connected && VpnStateRepository.state.value.tunnelVerified

            suspend fun primaryStillIdle(): Boolean {
                val status = githubCoordinator.readIdleStatus(currentCodespace, currentToken)
                return currentOperation() && codespaceIdleWakeTimer.confirmsIdleWindow(
                    target, status, System.currentTimeMillis(), SystemClock.elapsedRealtime()
                )
            }

            fun publishHandoffStatus(phase: StandbyBackupPhase, message: String) {
                if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_phase=$phase returning=$runningOnStandby")
                if (message.isNotBlank() && !needsRecoveryAfterRollbackFailure && currentOperation()) {
                    updateNotification(message)
                    VpnStateRepository.state.update { it.copy(message = message) }
                }
            }

            fun rememberBillingDenial(accountId: String, outcome: GitHubCodespaceOutcome) {
                if (outcome !is GitHubCodespaceOutcome.Failed || outcome.httpCode != 402 || !currentOperation()) return
                // The rejected workspace is not the one currently carrying traffic.
                // Persist the same per-account block as a manual wake, never a 403 or a timeout.
                standbyLastFailedAttemptMs = SystemClock.elapsedRealtime()
                publishHandoffStatus(StandbyBackupPhase.IDLE, "GitHub billing blocked the switch. Keeping the current route.")
                runCatching { quotaEstimates.recordConfirmedBlock(accountId) }
            }

            suspend fun preparePeerCodespace(peer: StandbyBackupCandidate): BackupPreparationOutcome {
                if (!currentOperation() || (!runningOnStandby && !primaryStillIdle())) {
                    return BackupPreparationOutcome.NotStarted
                }
                peerStartProvenance.set(GitHubStartProvenance.NO_START_SENT)
                val preparationStarted = SystemClock.elapsedRealtime()
                val outcome = githubCoordinator.ensureAvailable(
                    codespaceName = peer.codespaceName,
                    token = peer.githubToken,
                    maxWaitMs = 90_000L,
                    requireExactIdentity = true,
                    onStartProvenance = { peerStartProvenance.set(it) }
                )
                rememberBillingDenial(peer.accountId, outcome)
                val startConfirmed = outcome.startProvenance == GitHubStartProvenance.START_SENT_ACKNOWLEDGED
                peerSession = (outcome as? GitHubCodespaceOutcome.Ready)?.response?.last_used_at
                val startAmbiguous = outcome.startProvenance == GitHubStartProvenance.START_OUTCOME_AMBIGUOUS
                if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_start=${outcome.startProvenance}")
                if (!currentOperation()) {
                    return BackupPreparationOutcome.Cancelled(startConfirmedByHandoff = startConfirmed)
                }
                return when (outcome) {
                    is GitHubCodespaceOutcome.Ready -> {
                        val origin = if (startConfirmed) {
                            BackupOrigin.STARTED_BY_HANDOFF
                        } else {
                            BackupOrigin.PRE_EXISTING
                        }
                        fun hasTimeForReset() = runningOnStandby || StandbyBackupHandoff.canCoverReset(
                            peer, outcome.response, System.currentTimeMillis(), origin,
                            SystemClock.elapsedRealtime() - preparationStarted
                        )
                        // Skip the probe if already expiring, then recheck after the wait.
                        val eligible = hasTimeForReset()
                        val endpointReady = eligible && waitUntilCodespaceEndpointReady(
                            peer.profile, maxWaitMs = 35_000L, pollIntervalMs = 1_000L
                        )
                        if (!currentOperation()) {
                            BackupPreparationOutcome.Cancelled(startConfirmedByHandoff = startConfirmed)
                        } else if (!eligible || !hasTimeForReset()) {
                            // Ownership is unchanged: never stop a peer that was already up.
                            BackupPreparationOutcome.StartedButEndpointUnavailable(
                                detail = "Insufficient confirmed standby time for a primary reset",
                                origin = origin
                            )
                        } else if (endpointReady) {
                            BackupPreparationOutcome.Ready(origin = origin)
                        } else {
                            BackupPreparationOutcome.StartedButEndpointUnavailable(
                                detail = "Peer Codespace woke, but Xray endpoint did not become ready",
                                origin = origin
                            )
                        }
                    }
                    is GitHubCodespaceOutcome.Failed -> when {
                        startConfirmed -> BackupPreparationOutcome.StartedButEndpointUnavailable(
                            detail = outcome.message,
                            origin = BackupOrigin.STARTED_BY_HANDOFF
                        )
                        startAmbiguous -> BackupPreparationOutcome.FailedWithUnknownStartOutcome(outcome.message)
                        else -> BackupPreparationOutcome.NotStarted
                    }
                    is GitHubCodespaceOutcome.TimedOut -> when {
                        startConfirmed -> BackupPreparationOutcome.StartedButEndpointUnavailable(
                            detail = outcome.message,
                            origin = BackupOrigin.STARTED_BY_HANDOFF
                        )
                        startAmbiguous -> BackupPreparationOutcome.FailedWithUnknownStartOutcome(outcome.message)
                        else -> BackupPreparationOutcome.NotStarted
                    }
                }
            }

            var drainPending = false
            suspend fun drainPrevious() {
                if (!drainPending) return
                drainPending = false
                val waited = StandbyBackupHandoff.drainRetiringRoute(
                    bytes = { runCatching { core.retiringRouteBytes() }.getOrNull() },
                    current = ::currentOperation, now = SystemClock::elapsedRealtime, pause = { delay(it) }
                )
                if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_drain elapsed_ms=$waited")
            }

            suspend fun stopPeerCodespace(peer: StandbyBackupCandidate): Boolean {
                // Never let late cleanup from an old job stop a current or newly selected route.
                if (peerStartProvenance.get() != GitHubStartProvenance.START_SENT_ACKNOWLEDGED ||
                    !canStopInactiveOrigin(target.accountId, currentProfile)
                ) return false
                // A user may have opened or restarted the standby while the
                // primary was down. Never stop a newer or unverifiable session.
                val session = peerSession?.takeIf { it.isNotBlank() } ?: return false
                drainPrevious()
                if (!canStopInactiveOrigin(target.accountId, currentProfile)) return false
                val status = githubCoordinator.readIdleStatus(peer.codespaceName, peer.githubToken)
                if (!status.confirmsRunningSession(peer.codespaceName, session) ||
                    !canStopInactiveOrigin(target.accountId, currentProfile)
                ) return false
                return StandbyBackupShutdownCoordinator.stopAndConfirm(
                    expectedCodespaceName = peer.codespaceName,
                    callbacks = BackupStopCallbacks(
                        stopBackup = {
                            canStopInactiveOrigin(target.accountId, currentProfile) &&
                                stopCodespaceViaGitHub(peer.githubToken, peer.codespaceName)
                        },
                        readStatus = { githubCoordinator.readIdleStatus(peer.codespaceName, peer.githubToken) },
                        nowMs = { SystemClock.elapsedRealtime() },
                        delayMs = { delay(it) }
                    )
                )
            }

            suspend fun swapActiveRoute(
                targetAccountId: String,
                targetProfile: G2RayProfile,
                targetStandbyName: String?,
                useLiveSiblingRoutes: Boolean,
                successMsg: String
            ): Boolean = lifecycleOperationMutex.withLock {
                if (!currentOperation()) return@withLock false
                val previousAccountId = activeAccountId ?: return@withLock false
                val previousProfile = activeProfile ?: return@withLock false
                val previousStandbyName = activeStandbyName
                val binding = RouteBinding(targetAccountId, useLiveSiblingRoutes)
                val swapStartedAt = SystemClock.elapsedRealtime()
                val pair = loadedStandbyPair
                val direction = pair?.direction(
                    previousAccountId, previousProfile, targetAccountId, targetProfile
                )
                if (direction != null) {
                    // Warm while normal traffic and the previous verified state
                    // are intact. A TLS handshake alone cannot authorize a stop.
                    // Probe before directing any user traffic to a cold standby. A single
                    // endpoint gets the same proof as a pool; give cold routes one retry.
                    var sampled = false
                    if (direction) {
                        for (attempt in 1..2) {
                            sampled = pair.selectEdge(
                                runCatching { core.pickStandbyEdge() }.getOrNull(), accountRepository.profiles.value
                            )
                            currentCoroutineContext().ensureActive()
                            if (!currentOperation()) return@withLock false
                            if (sampled) break
                            if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_sample incomplete attempt=$attempt")
                        }
                        // No deliberate shutdown of a working primary based only on TLS.
                        // Reactive recovery remains available if the primary actually goes down.
                        if (!sampled && !runningOnStandby) return@withLock false
                    }
                    val warmed = sampled || runCatching { core.warmPairedRoute(direction) }.getOrDefault(false)
                    if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_warm backup=$direction success=$warmed " +
                        "sampled=$sampled edge=${pair.standbyEdge}")
                    currentCoroutineContext().ensureActive()
                    if (!currentOperation()) return@withLock false
                }
                markTunnelUnverified("Checking the replacement VPN route...")
                needsRecoveryAfterRollbackFailure = true
                val cutoverAt = SystemClock.elapsedRealtime()
                val switched = direction != null && runCatching {
                    core.selectPairedRoute(direction, pair.standbyEdge)
                }.getOrDefault(false)
                if (BuildConfig.DEBUG) Log.i("G2RayVpnService", "standby_cutover in_place=$switched " +
                    "backup=$direction elapsed_ms=${SystemClock.elapsedRealtime() - cutoverAt}")
                var reverted = false
                try {
                    val result = if (switched) {
                        // Never prove the new route with an old pooled connection.
                        core.resetRouteProbeConnections()
                        diagnoseVpnRoute(resetConnections = true)
                    } else {
                        restartRouteOnce(targetProfile, tun, lifecycleToken, binding)
                    }
                    currentCoroutineContext().ensureActive()
                    synchronized(this@G2RayVpnService) {
                        if (currentOperation() && result.success && result.verifiedNetworkGeneration == initialGeneration &&
                            activeAccountId == previousAccountId && activeProfile == previousProfile
                        ) {
                            activeAccountId = targetAccountId
                            activeProfile = targetProfile
                            activeStandbyName = targetStandbyName
                            if (markTunnelVerified(successMsg, initialGeneration)) {
                                drainPending = switched
                                needsRecoveryAfterRollbackFailure = false
                                if (BuildConfig.DEBUG) {
                                    val elapsed = SystemClock.elapsedRealtime() - swapStartedAt
                                    Log.i("G2RayVpnService", "standby_swap verified=true backup=${targetStandbyName != null} elapsed_ms=$elapsed")
                                }
                                return@withLock true
                            }
                            activeAccountId = previousAccountId
                            activeProfile = previousProfile
                            activeStandbyName = previousStandbyName
                        }
                    }
                } finally {
                    // A cancelled probe must not leave the native selector pointing
                    // at a different account than the one recovery will verify.
                    if (switched && needsRecoveryAfterRollbackFailure) {
                        reverted = runCatching { core.selectPairedRoute(!direction, pair.standbyEdge) }.getOrDefault(false)
                    }
                }

                // A failed probe cannot authorize stopping either workspace. Restore
                // the previous route and require a fresh proof on the current network.
                if (isTunnelCurrent(lifecycleToken, tun) && desiredConnected && !waitingForUnderlyingNetwork) {
                    val rollback = if (reverted) {
                        core.resetRouteProbeConnections()
                        diagnoseVpnRoute(resetConnections = true)
                    } else restartRouteOnce(
                        previousProfile, tun, lifecycleToken,
                        RouteBinding(previousAccountId, includeSiblings = previousStandbyName == null)
                    )
                    currentCoroutineContext().ensureActive()
                    synchronized(this@G2RayVpnService) {
                        if (isTunnelCurrent(lifecycleToken, tun) && rollback.success &&
                            markTunnelVerified("Previous VPN route restored", rollback.verifiedNetworkGeneration)
                        ) needsRecoveryAfterRollbackFailure = false
                    }
                }
                false
            }

            try {
                if (runningOnStandby) {
                    val returnedToPrimary = StandbyBackupHandoff.executeReturnToPrimary(
                        targetPrimary = candidate,
                        callbacks = StandbyReturnToPrimaryCallbacks(
                            onStatus = ::publishHandoffStatus,
                            preparePrimary = { preparePeerCodespace(it) },
                            hotSwapToPrimary = { targetPrimary, successMsg ->
                                swapActiveRoute(
                                    targetAccountId = targetPrimary.accountId,
                                    targetProfile = targetPrimary.profile,
                                    targetStandbyName = null,
                                    useLiveSiblingRoutes = true,
                                    successMsg = successMsg
                                )
                            },
                            stopPrimaryCodespace = { stopPeerCodespace(it) },
                            isStillDesired = { currentOperation() },
                            wasPrimaryStartConfirmed = {
                                peerStartProvenance.get() == GitHubStartProvenance.START_SENT_ACKNOWLEDGED
                            }
                        )
                    )
                    if (!currentOperation()) return@launch
                    if (returnedToPrimary) {
                        standbyLastFailedAttemptMs = 0L
                        codespaceIdleWakeTimer.clear()
                        refreshIdleTimerAfterHandoff = true
                    } else {
                        standbyLastFailedAttemptMs = SystemClock.elapsedRealtime()
                    }
                } else {
                    val restored = StandbyBackupHandoff.execute(
                        primaryProfile = currentProfile,
                        backup = candidate,
                        callbacks = StandbyHandoffCallbacks(
                            onStatus = ::publishHandoffStatus,
                            prepareBackup = { preparePeerCodespace(it) },
                            hotSwapToBackup = { backup, successMsg ->
                                swapActiveRoute(
                                    targetAccountId = backup.accountId,
                                    targetProfile = backup.profile,
                                    targetStandbyName = backup.displayName,
                                    useLiveSiblingRoutes = false,
                                    successMsg = successMsg
                                )
                            },
                            hotSwapToPrimary = { targetProfile, successMsg ->
                                swapActiveRoute(
                                    targetAccountId = target.accountId,
                                    targetProfile = targetProfile,
                                    targetStandbyName = null,
                                    useLiveSiblingRoutes = true,
                                    successMsg = successMsg
                                )
                            },
                            resetPrimary = reset@{
                                drainPrevious()
                                if (!currentOperation() || !primaryStillIdle()) return@reset PrimaryResetOutcome.Cancelled()
                                PrimaryCodespaceResetCoordinator.resetPrimary(
                                    expectedCodespaceName = currentCodespace,
                                    callbacks = PrimaryResetCallbacks(
                                        stopPrimary = {
                                            canStopInactiveOrigin(candidate.accountId, candidate.profile) &&
                                                stopCodespaceViaGitHub(currentToken, currentCodespace)
                                        },
                                        readStatus = { githubCoordinator.readIdleStatus(currentCodespace, currentToken) },
                                        wakePrimary = { wakeBudgetMs ->
                                            githubCoordinator.ensureAvailable(
                                                codespaceName = currentCodespace,
                                                token = currentToken,
                                                maxWaitMs = wakeBudgetMs,
                                                requireExactIdentity = true
                                            ).also { rememberBillingDenial(target.accountId, it) }
                                        },
                                        waitEndpointReady = { endpointBudgetMs ->
                                            waitUntilCodespaceEndpointReady(
                                                currentProfile, maxWaitMs = endpointBudgetMs, pollIntervalMs = 1_000L
                                            )
                                        },
                                        isStillCurrent = {
                                            canStopInactiveOrigin(candidate.accountId, candidate.profile)
                                        },
                                        nowMs = { SystemClock.elapsedRealtime() },
                                        delayMs = { delay(it) }
                                    )
                                )
                            },
                            onPrimaryResetConfirmed = { response ->
                                synchronized(this@G2RayVpnService) {
                                    if (currentOperation()) codespaceIdleWakeTimer.resetForFreshCycle(
                                        target, response, System.currentTimeMillis(), SystemClock.elapsedRealtime()
                                    )
                                    if (BuildConfig.DEBUG) {
                                        val remaining = codespaceIdleWakeTimer.confirmedRemainingMs(target, SystemClock.elapsedRealtime())
                                        Log.i("G2RayVpnService", "standby_reset remaining_ms=$remaining")
                                    }
                                }
                            },
                            stopBackupCodespace = { stopPeerCodespace(it) },
                            isStillDesired = { currentOperation() },
                            wasBackupStartConfirmed = {
                                peerStartProvenance.get() == GitHubStartProvenance.START_SENT_ACKNOWLEDGED
                            }
                        )
                    )
                    if (!currentOperation()) return@launch
                    if (restored) {
                        standbyLastFailedAttemptMs = 0L
                    } else if (activeProfile == candidate.profile && isTunnelCurrent(lifecycleToken, tun) && !needsRecoveryAfterRollbackFailure) {
                        codespaceIdleWakeTimer.clear()
                        refreshIdleTimerAfterHandoff = true
                    } else {
                        standbyLastFailedAttemptMs = SystemClock.elapsedRealtime()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) Log.w("G2RayVpnService", "standby_error=${error.javaClass.simpleName}")
                if (isTunnelCurrent(lifecycleToken, tun)) standbyLastFailedAttemptMs = SystemClock.elapsedRealtime()
            } finally {
                synchronized(this@G2RayVpnService) {
                    // Cleanup of an old session must not clear a replacement job.
                    if (standbyHandoffJob === owner) {
                        standbyHandoffJob = null
                        if (desiredConnected && !destroyed && isTunnelCurrent(lifecycleToken, tun)) {
                            if (needsRecoveryAfterRollbackFailure && !waitingForUnderlyingNetwork) {
                                scheduleRouteRecovery("Standby did not verify; recovering the tunnel")
                            } else if (refreshIdleTimerAfterHandoff || activeAccountId != target.accountId) {
                                observeCodespaceIdleTime()
                            }
                        }
                    }
                }
            }
        }
        synchronized(this) {
            if (!isTunnelCurrent(lifecycleToken, tun) || standbyHandoffInProgress || routeRecoveryInProgress ||
                !routeNetworkIsCurrent(initialGeneration)
            ) {
                job.cancel()
                return
            }
            cancelEdgeRefresh()
            standbyHandoffJob = job
            job.start()
        }
    }

    private suspend fun waitUntilCodespaceEndpointReady(
        profile: G2RayProfile,
        maxWaitMs: Long = 35_000L,
        pollIntervalMs: Long = 1_500L
    ): Boolean = withContext(Dispatchers.IO) {
        val host = profile.sni?.takeIf { it.isNotBlank() } ?: profile.address
        val probeRequest = StandbyBackupHandoff.buildEndpointReadinessRequest(profile)
            .toByteArray(Charsets.US_ASCII)
        askUntilYes(maxWaitMs, pollIntervalMs, keepAsking = { desiredConnected && !destroyed }) { opened ->
            val addrs = withTimeoutOrNull(ENDPOINT_STEP_TIMEOUT_MS) {
                interruptibleDnsLookup { SocketProtector.lookupControlPlane(profile.address) }
            } ?: emptyList()
            val addr = addrs.filterIsInstance<java.net.Inet4Address>().firstOrNull()
                ?: addrs.firstOrNull() ?: return@askUntilYes false
            val stepMs = ENDPOINT_STEP_TIMEOUT_MS.toInt()
            java.net.Socket().use { raw ->
                opened(raw)
                if (!SocketProtector.protectControlPlane(raw)) return@use false
                raw.connect(java.net.InetSocketAddress(addr, profile.port), stepMs)
                raw.soTimeout = stepMs
                ((javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                    .createSocket(raw, host, profile.port, true) as javax.net.ssl.SSLSocket).use tls@{ ssl ->
                    ssl.soTimeout = stepMs
                    ssl.startHandshake()
                    if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                        return@tls false
                    }
                    val out = ssl.outputStream
                    out.write(probeRequest)
                    out.flush()
                    val line = ssl.inputStream.source().buffer().readUtf8LineStrict(1024L)
                    StandbyBackupHandoff.acceptsStatusLine(profile.transport, line)
                }
            }
        }
    }

    private suspend fun confirmIdleShutdown(networkGeneration: Long): Boolean {
        val tun = vpnInterface ?: return false
        val profile = activeProfile ?: return false
        val wake = activeWakeRecoveryConfig() ?: return false
        val target = idleWakeTarget(profile, activeLifecycleToken, wake) ?: return false
        val githubToken = wake.request.githubToken ?: return false
        val startedAt = SystemClock.elapsedRealtime()
        if (!codespaceIdleWakeTimer.beginFailureStatusCheck(target, startedAt)) return false
        val status = githubCoordinator.readIdleStatus(target.codespaceName, githubToken)
        currentCoroutineContext().ensureActive()
        val current = routeNetworkIsCurrent(networkGeneration) && isTunnelCurrent(target.lifecycleToken, tun) &&
            activeWakeRecoveryConfig()?.let { idleWakeTarget(profile, target.lifecycleToken, it) } == target
        val now = SystemClock.elapsedRealtime()
        val confirmed = current && codespaceIdleWakeTimer.confirmsShutdown(target, status, now)
        // A transition can corroborate a failed route for standby, but is not proof
        // of shutdown. Recovery rechecks identity and provider state before switching.
        val checkStandby = current && !confirmed && codespaceIdleWakeTimer.isNear(now) &&
            status.allowsRunningStandby(target.codespaceName) && activeStandbyName == null &&
            runCatching { vpnPreferences.getStandbyAccountId() }.getOrNull()?.let { it != target.accountId } == true
        if (BuildConfig.DEBUG && current) {
            Log.i("G2RayVpnService", "idle_shutdown_confirmed=$confirmed elapsed_ms=" +
                "${SystemClock.elapsedRealtime() - startedAt}")
        }
        return confirmed || checkStandby
    }

    private suspend fun requestRecoveryWake(
        wake: WakeRecoveryConfig,
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        maxWaitMs: Long,
        retryCooldown: WakeRetryCooldown,
        prioritizeIdleWake: Boolean = false
    ): CodespaceWakeOutcome {
        val outcome = codespaceWakeCoordinator.ensureReady(
            request = wake.request,
            maxWaitMs = maxWaitMs,
            prioritizeIdleWake = prioritizeIdleWake
        ) { progress ->
            retryCooldown.record(progress.retryAfterMs)
            markTunnelUnverified(progress.message)
        }
        if (outcome is CodespaceWakeOutcome.Ready && isTunnelCurrent(lifecycleToken, tun)) {
            activeAccountId?.let { id ->
                runCatching { quotaEstimates.clearConfirmedBlock(id) }
            }
            val keyId = when (outcome.backend) {
                WakeControlBackend.WORKER -> wake.workerApiKeyId
                WakeControlBackend.GITHUB_DIRECT -> wake.githubApiKeyId
            }
            keyId?.let { runCatching { accountRepository.updateApiKeyLastUsed(it) } }
            val target = idleWakeTarget(profile, lifecycleToken, wake)
            synchronized(this) {
                if (target != null && outcome.githubResponse != null && isTunnelCurrent(lifecycleToken, tun)) {
                    codespaceIdleWakeTimer.observeAfterWake(
                        target, outcome.githubResponse, System.currentTimeMillis(), SystemClock.elapsedRealtime()
                    )
                }
            }
        }
        return outcome
    }

    private suspend fun restartRouteOnce(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        binding: RouteBinding? = null
    ): RunningRouteResult {
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed during route recovery")
        }
        runCatching { stopActivePacketEngine() }
        runCatching { core.stop() }
        delay(250)
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed during route recovery")
        }
        val generation = underlyingNetworkGeneration.get()
        val route = startBestEngineAndVerify(profile, tun, lifecycleToken, binding = binding)
        synchronized(this) {
            if (isTunnelCurrent(lifecycleToken, tun) && routeNetworkIsCurrent(generation)) {
                recordSessionProfileHealth(profile.rawUri, route)
            }
        }
        return route
    }

    private suspend fun restartHevDataPathOnce(
        tun: ParcelFileDescriptor,
        lifecycleToken: Long
    ): RunningRouteResult {
        val generation = underlyingNetworkGeneration.get()
        if (
            activeEngine != ActiveVpnEngine.Hev ||
            !isTunnelCurrent(lifecycleToken, tun) ||
            core.state.value != TunnelCoreState.Connected
        ) {
            return RunningRouteResult(
                false,
                "HEV-only repair is not available for the current tunnel",
                failureScope = RouteFailureScope.PacketEngine
            )
        }
        val socksPort = core.activeSocksPort() ?: return RunningRouteResult(
            false,
            "HEV-only repair could not access Xray's local SOCKS listener",
            failureScope = RouteFailureScope.PacketEngine
        )

        stopActivePacketEngine()
        delay(150)
        if (!isTunnelCurrent(lifecycleToken, tun)) {
            return RunningRouteResult(false, "VPN lifecycle changed during HEV repair")
        }
        return try {
            HevTunController.start(
                filesDir = filesDir,
                tunFd = tun.fd,
                socksPort = socksPort,
                mtu = XrayConfigBuilder.VPN_TUN_MTU,
                ipv4Only = ipv4Only
            )
            hevTunnelRunning = true
            delay(250)
            if (!isTunnelCurrent(lifecycleToken, tun)) {
                return RunningRouteResult(false, "VPN lifecycle changed while HEV was restarting")
            }
            if (HevTunController.statsOrNull() == null) {
                stopActivePacketEngine()
                return RunningRouteResult(
                    false,
                    "HEV restarted but its native statistics channel is unavailable",
                    failureScope = RouteFailureScope.PacketEngine
                )
            }
            fullVpnDataPathProbe.reset()
            val fullPath = fullVpnDataPathProbe.probe()
            currentCoroutineContext().ensureActive()
            if (!routeNetworkIsCurrent(generation)) return routeOnCurrentNetwork(fullPath, generation)
            val diagnosed = classifyVpnRouteHealth(
                fullPath = fullPath,
                xrayRoute = RunningRouteResult(success = true),
                dialerFailure = SocketProtector.consumeDialerFailure()
            )
            if (!diagnosed.success) {
                stopActivePacketEngine()
                diagnosed
            } else {
                routeOnCurrentNetwork(diagnosed, generation)
            }
        } catch (error: CancellationException) {
            stopActivePacketEngine()
            throw error
        } catch (error: Exception) {
            stopActivePacketEngine()
            RunningRouteResult(
                false,
                "HEV-only repair failed: ${error.localizedMessage ?: error.javaClass.simpleName}",
                failureScope = RouteFailureScope.PacketEngine
            )
        }
    }

    private fun recordSessionProfileHealth(rawUri: String, route: RunningRouteResult) {
        val key = rawUri.trim()
        if (key.isEmpty()) return
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(sessionProfileHealth) {
            val fresh = freshSessionProfileHealth(sessionProfileHealth, nowMs)
            sessionProfileHealth.clear()
            sessionProfileHealth.putAll(fresh)
            sessionProfileHealth[key] = updatedSessionProfileHealth(
                previous = sessionProfileHealth[key],
                success = route.success,
                latencyMs = route.latencyMs,
                observedAtMs = nowMs
            )
        }
    }

    private fun sessionProfileHealthSnapshot(): Map<String, SessionProfileHealth> {
        val nowMs = SystemClock.elapsedRealtime()
        return synchronized(sessionProfileHealth) {
            val fresh = freshSessionProfileHealth(sessionProfileHealth, nowMs)
            sessionProfileHealth.clear()
            sessionProfileHealth.putAll(fresh)
            fresh
        }
    }

    private suspend fun tryAlternativeStoredProfiles(
        currentProfile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        maxCandidates: Int = 6
    ): RunningRouteResult? {
        val attemptLimit = maxCandidates.coerceIn(0, MAX_BACKUP_ROUTE_CANDIDATES)
        if (attemptLimit == 0) return null
        val accountId = activeAccountId ?: accountRepository.activeSelection.value.accountId
        val candidates = selectAlternativeProfiles(
            profiles = profileCandidatesForAccount(accountId),
            accountId = accountId,
            currentRawUri = currentProfile.rawUri,
            maxCandidates = MAX_BACKUP_ROUTE_CANDIDATES,
            sessionHealth = sessionProfileHealthSnapshot(),
            networkKey = (application as G2RayApplication).routeMeasurementContext.keyFor(underlyingNetwork),
            reserveAlternateTransport = attemptLimit > 1
        )

        var lastFailure: RunningRouteResult? = null
        var routeAttempts = 0
        for (stored in candidates) {
            if (routeAttempts >= attemptLimit) break
            if (!isTunnelCurrent(lifecycleToken, tun)) {
                return RunningRouteResult(false, "VPN lifecycle changed while selecting a backup route")
            }
            val parsed = VlessUriParser.parse(stored.rawUri).getOrNull() ?: continue
            markTunnelUnverified("Trying backup route ${stored.displayName}...")
            val route = restartRouteOnce(parsed, tun, lifecycleToken)
            // A malformed backup must not overwrite the original route's
            // retry policy or prevent trying the next compatible profile.
            if (!route.retryAllowed) continue
            if (route.failureScope == RouteFailureScope.DialerBinding) return route
            if (route.failureScope == RouteFailureScope.EndpointResolution) {
                // No core or remote route was attempted. Scan only the bounded
                // candidate list without spending the pre-wake traffic budget.
                lastFailure = route
                continue
            }
            routeAttempts++
            if (route.success) {
                if (!isTunnelCurrent(lifecycleToken, tun)) {
                    return RunningRouteResult(false, "VPN lifecycle changed while verifying a backup route")
                }
                activeProfile = parsed
                if (activeStandbyName == null && diagnosticLifecycleToken != lifecycleToken) {
                    rememberLastProfileContext(stored.rawUri, accountId)
                    runCatching { accountRepository.selectProfile(stored.id) }
                    // Chosen in a hurry: compare all routes again as soon as the VPN is off.
                    runCatching { vpnPreferences.setLastRouteOptimizationAttemptAt(stored.accountId, 0L) }
                }
                return route
            }
            lastFailure = route
        }
        return lastFailure
    }

    private suspend fun startupWakeWasSent(): Boolean = try {
        startupWake?.await() == true
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        false
    }

    /**
     * A stopped Codespace needs about ten seconds to start. Asking GitHub beside the first route
     * test, not after it failed, saves the time of that test. A running one is only looked up once.
     */
    private fun startStoppedCodespaceEarly(profile: G2RayProfile, lifecycleToken: Long): Deferred<Boolean>? {
        if (diagnosticLifecycleToken == lifecycleToken) return null
        val wake = activeWakeRecoveryConfig() ?: return null
        val name = wake.request.githubCodespaceName.trim()
        val token = wake.request.githubToken?.takeIf { it.isNotBlank() } ?: return null
        if (!wake.accountEnabled || wake.accountId != activeAccountId || wake.request.mode == CodespaceWakeMode.WORKER ||
            !CodespaceProfileIdentity.matches(profile, name)) return null
        return scope.async(Dispatchers.IO) {
            var sent = false
            val startedAt = SystemClock.elapsedRealtime()
            try {
                coroutineScope {
                    // Read at the same time as the primary: each round trip to GitHub delays the start.
                    val standbyRuns = async { standbyIsRunning(profile, name) }
                    // One status read and, only for a stopped Codespace, one start request.
                    githubCoordinator.ensureAvailable(name, token, maxAttempts = 1, requireExactIdentity = true,
                        mayStart = {
                            // A running standby takes over sooner than a start.
                            (!standbyRuns.await()).also { logStartupPhase("early_start_request", activeEngine, startedAt, it) }
                        },
                        onStartProvenance = { sent = it != GitHubStartProvenance.NO_START_SENT })
                    standbyRuns.cancel()
                }
                logStartupPhase("early_start_answer", activeEngine, startedAt, sent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The regular recovery reports what is wrong.
            }
            sent
        }
    }

    /** One status read, and none without a usable standby. Any doubt counts as not running. */
    private suspend fun standbyIsRunning(profile: G2RayProfile, primaryName: String): Boolean {
        val standbyId = runCatching { vpnPreferences.getStandbyAccountId() }.getOrNull() ?: return false
        val standby = selectCodespaceStandby(
            activeAccountId ?: return false, primaryName, profile, standbyId,
            accountRepository.accounts.value, accountRepository.profiles.value
        ) ?: return false
        val token = accountRepository.enabledApiKey(standby.accountId, ApiKeyKind.GITHUB_TOKEN)
            ?.encryptedValue?.takeIf { it.isNotBlank() } ?: return false
        val status = githubCoordinator.readIdleStatus(standby.codespaceName, token) ?: return false
        return status.name == standby.codespaceName && status.pending_operation != true &&
            status.state?.lowercase() in setOf("available", "running")
    }

    private suspend fun waitForDirectRouteAfterStart(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        initialError: String
    ): RunningRouteResult {
        val startedAt = SystemClock.elapsedRealtime()
        var attempt = 0
        var lastError = initialError
        while (
            isTunnelCurrent(lifecycleToken, tun) &&
            SystemClock.elapsedRealtime() - startedAt < DIRECT_ROUTE_SETTLE_TIMEOUT_MS
        ) {
            if (!awaitUnderlyingNetwork(lifecycleToken, tun)) {
                return RunningRouteResult(false, "VPN lifecycle changed while waiting for an underlying network")
            }
            attempt++
            markTunnelUnverified("Codespace is available; verifying the selected route (attempt $attempt)...")
            val route = if (attempt == 1 || attempt % 5 == 0) {
                restartRouteOnce(profile, tun, lifecycleToken)
            } else {
                diagnoseVpnRoute(resetConnections = true)
            }
            if (route.success || !route.retryAllowed) return route
            lastError = route.error ?: lastError
            // Resume as soon as the forwarded port answers instead of sleeping
            // through it. The minimum pause bounds retries when it already does.
            delay(DIRECT_ROUTE_MIN_RETRY_MS)
            waitUntilCodespaceEndpointReady(
                profile, maxWaitMs = DIRECT_ROUTE_PROBE_INTERVAL_MS - DIRECT_ROUTE_MIN_RETRY_MS,
                pollIntervalMs = 500L
            )
        }
        return RunningRouteResult(
            false,
            "$lastError The Codespace became available, but the selected route did not become usable within ${DIRECT_ROUTE_SETTLE_TIMEOUT_MS / 1000}s."
        )
    }

    private suspend fun recoverRouteWithWorker(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        initialError: String,
        initialFailureScope: RouteFailureScope = RouteFailureScope.Unknown,
        startupRecovery: Boolean = false
    ): RunningRouteResult {
        val deadlineMs = SystemClock.elapsedRealtime() + WORKER_ROUTE_RECOVERY_TIMEOUT_MS
        val retryCooldown = WakeRetryCooldown(SystemClock::elapsedRealtime)
        return withTimeoutOrNull(WORKER_ROUTE_RECOVERY_TIMEOUT_MS) {
            recoverRouteWithinDeadline(
                profile, tun, lifecycleToken, initialError, initialFailureScope, retryCooldown, deadlineMs, startupRecovery
            )
        } ?: RunningRouteResult(
            false, "Tunnel recovery deadline reached; automatic retry remains enabled",
            retryAfterMs = retryCooldown.remainingMs()
        )
    }

    private suspend fun recoverRouteWithinDeadline(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        initialError: String,
        initialFailureScope: RouteFailureScope,
        retryCooldown: WakeRetryCooldown,
        deadlineMs: Long,
        startupRecovery: Boolean
    ): RunningRouteResult {
        var recoveryError = initialError
        var checkStartupOrigin = startupRecovery
        while (isTunnelCurrent(lifecycleToken, tun)) {
            if (!awaitUnderlyingNetwork(lifecycleToken, tun)) {
                break
            }
            val recoveryNetworkGeneration = underlyingNetworkGeneration.get()
            val recovered = recoverRouteWithWorkerAttempt(
                // Standby may have committed just before a link-generation
                // change invalidated its probe. Recheck the runtime account.
                profile = activeProfile ?: profile,
                tun = tun,
                lifecycleToken = lifecycleToken,
                initialError = recoveryError,
                initialFailureScope = initialFailureScope,
                retryCooldown = retryCooldown,
                deadlineMs = deadlineMs,
                checkStartupOrigin = checkStartupOrigin
            )
            checkStartupOrigin = false
            val route = if (recovered.success) routeOnCurrentNetwork(
                recovered, recovered.verifiedNetworkGeneration ?: recoveryNetworkGeneration
            ) else recovered
            if (route.success || !route.retryAllowed || route.retryAfterMs != null) return route
            if (
                !shouldRetryAfterNetworkChange(
                    recoveryNetworkGeneration = recoveryNetworkGeneration,
                    currentNetworkGeneration = underlyingNetworkGeneration.get(),
                    waitingForUnderlyingNetwork = waitingForUnderlyingNetwork
                )
            ) {
                return route
            }
            recoveryError = route.error ?: recoveryError
        }
        return RunningRouteResult(false, "VPN lifecycle changed while waiting for an underlying network")
    }

    private suspend fun tryStandbyAfterShutdown(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        deadlineMs: Long
    ): RunningRouteResult? {
        if (standbyHandoffInProgress || activeStandbyName != null || !isTunnelCurrent(lifecycleToken, tun) || waitingForUnderlyingNetwork) return null
        fun configuredStandbyId() = runCatching { vpnPreferences.getStandbyAccountId() }.getOrNull()
        val standbyId = configuredStandbyId() ?: return null
        val wake = activeWakeRecoveryConfig() ?: return null
        val target = idleWakeTarget(profile, lifecycleToken, wake) ?: return null
        val token = wake.request.githubToken ?: return null
        fun candidate() = selectCodespaceStandby(
            target.accountId, target.codespaceName, profile, standbyId,
            accountRepository.accounts.value, accountRepository.profiles.value
        )
        val backup = candidate() ?: return null
        val generation = underlyingNetworkGeneration.get()
        // Both the status request and the full-path verification suspend.
        // Do not accept an old result after an account, config or opt-in changed.
        fun stillCurrent(): Boolean =
            isTunnelCurrent(lifecycleToken, tun) && activeProfile == profile &&
                activeWakeRecoveryConfig() == wake && configuredStandbyId() == standbyId &&
                candidate() == backup && routeNetworkIsCurrent(generation)

        val statusBudget = minOf(STANDBY_STATUS_TIMEOUT_MS, deadlineMs - SystemClock.elapsedRealtime())
        if (statusBudget <= 0L) return null
        val status = withTimeoutOrNull(statusBudget) { githubCoordinator.readIdleStatus(target.codespaceName, token) }
        currentCoroutineContext().ensureActive()
        val canAttach = status.allowsRunningStandby(target.codespaceName)
        if (BuildConfig.DEBUG && diagnosticLifecycleToken == lifecycleToken) {
            Log.i("G2RayVpnService", "standby_probe eligible=$canAttach status_received=${status != null}")
        }
        if (!canAttach || !stillCurrent()) return null

        val attachBudget = minOf(STANDBY_ATTACH_TIMEOUT_MS, deadlineMs - SystemClock.elapsedRealtime())
        if (attachBudget <= 0L) return null
        markTunnelUnverified("Primary Codespace is stopping or stopped. Checking the standby route...")
        var committed = false
        try {
            val route = withTimeoutOrNull(attachBudget) {
                restartRouteOnce(backup.profile, tun, lifecycleToken, RouteBinding(backup.accountId, includeSiblings = false))
            }
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                if (route?.success == true && route.verifiedNetworkGeneration == generation && stillCurrent()) {
                    activeAccountId = backup.accountId
                    activeProfile = backup.profile
                    activeStandbyName = backup.displayName
                    codespaceIdleWakeTimer.clear()
                    committed = true
                    return route
                }
            }
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) Log.w("G2RayVpnService", "standby_attach_error=${error.javaClass.simpleName}")
            return null
        } finally {
            // Never let the primary wake path mistake a locally running, unverified standby for the primary.
            if (!committed && isTunnelCurrent(lifecycleToken, tun)) {
                withContext(NonCancellable) {
                    if (isTunnelCurrent(lifecycleToken, tun)) {
                        runCatching { stopActivePacketEngine() }
                        runCatching { core.stop() }
                    }
                }
            }
        }
    }

    private fun lineCheckGateways(): List<InetSocketAddress> = activeProfile?.let { profile ->
        lineCheckGateways(profile, parsedProfilesForAccount(activeAccountId).map { it.second }).takeIf { it.size > 1 }
    }.orEmpty()

    /** Whether any gateway accepts a connection within [budgetMs]. */
    private suspend fun lineAnswers(
        gateways: List<InetSocketAddress>, budgetMs: Long, overlapMs: Long, atOnce: Int = gateways.size,
        keepAsking: () -> Boolean = { true }
    ): Boolean {
        val next = AtomicInteger()
        return askUntilYes(budgetMs, pauseMs = 1_000L, overlapMs, atOnce, keepAsking) { opened ->
            gatewayAccepts(gateways[next.getAndIncrement() % gateways.size], opened)
        }
    }

    private fun currentLineSilence(): LineSilence? = lineSilence?.takeIf {
        it.lifecycleToken == activeLifecycleToken && it.networkGeneration == underlyingNetworkGeneration.get()
    }

    /**
     * In a signal gap nothing answers, which looks like a dead server. A repair cannot help then
     * and breaks every open connection, while the running core continues them as soon as the
     * signal is back. Waits for that. Returns true if the line was silent and answers again, so
     * route checks from before say nothing.
     */
    private suspend fun waitOutSignalGap(): Boolean {
        val lifecycleToken = activeLifecycleToken
        val tun = vpnInterface ?: return false
        val generation = underlyingNetworkGeneration.get()
        fun coreIsUsable() = isTunnelCurrent(lifecycleToken, tun) && routeNetworkIsCurrent(generation) &&
            core.state.value == TunnelCoreState.Connected
        val gateways = lineCheckGateways()
        if (gateways.isEmpty() || !coreIsUsable()) return false
        val startedAt = SystemClock.elapsedRealtime()
        val before = currentLineSilence()
        lineSilence = before
        val answered = coroutineScope {
            val notice = launch {
                delay(LINE_ANSWER_MS)
                if (before == null) lineSilence = LineSilence(lifecycleToken, generation, startedAt)
                markTunnelUnverified("$SILENT_LINE Open connections continue as soon as it is back...")
            }
            // One wait for each outage.
            val waitMs = SIGNAL_GAP_WAIT_MS - (startedAt - (before?.sinceMs ?: startedAt))
            lineAnswers(
                gateways, maxOf(waitMs, ENDPOINT_STEP_TIMEOUT_MS), overlapMs = if (before == null) 300L else 100L,
                keepAsking = ::coreIsUsable
            ).also { notice.cancel() }
        }
        if (lineSilence == null) return false // it answered at once, so the server or the way to it is at fault
        logStartupPhase("signal_gap", activeEngine, startedAt, answered)
        if (answered) lineSilence = null
        return answered && coreIsUsable()
    }

    /** After a repair that did not help. If no gateway answers at all, only the return of the line can help. */
    private suspend fun lineIsSilent(): Boolean {
        val gateways = lineCheckGateways()
        if (gateways.isEmpty()) return false
        val startedAt = SystemClock.elapsedRealtime()
        val silence = currentLineSilence()
            ?: LineSilence(activeLifecycleToken, underlyingNetworkGeneration.get(), startedAt)
        val answered = lineAnswers(gateways, ENDPOINT_STEP_TIMEOUT_MS, overlapMs = 100L)
        lineSilence = if (answered) null else silence.copy(repairTried = true)
        logStartupPhase("line_check", activeEngine, startedAt, answered)
        return !answered
    }

    private suspend fun recoverRouteWithWorkerAttempt(
        profile: G2RayProfile,
        tun: ParcelFileDescriptor,
        lifecycleToken: Long,
        initialError: String,
        initialFailureScope: RouteFailureScope,
        retryCooldown: WakeRetryCooldown,
        deadlineMs: Long,
        checkStartupOrigin: Boolean = false
    ): RunningRouteResult {
        var lastError = initialError
        var failureScope = initialFailureScope
        if (!checkStartupOrigin && failureScope in setOf(RouteFailureScope.XrayRoute, RouteFailureScope.Unknown)) {
            if (waitOutSignalGap()) {
                val route = verifyRouteAfterTransition()
                if (route.success) return route
                failureScope = route.failureScope
                lastError = route.error ?: lastError
            }
            // The running core continues by itself. Restarts and other routes need the line, too.
            if (currentLineSilence()?.repairTried == true && core.state.value == TunnelCoreState.Connected) {
                return RunningRouteResult(false, SILENT_LINE)
            }
        }
        val lineWasSilent = currentLineSilence() != null
        val answersBefore = core.signsOfLife()
        // The early start already looked for a running standby.
        val startedEarly = checkStartupOrigin && failureScope == RouteFailureScope.XrayRoute && startupWakeWasSent()
        if (failureScope == RouteFailureScope.XrayRoute && !startedEarly && !lineWasSilent) {
            tryStandbyAfterShutdown(profile, tun, lifecycleToken, deadlineMs)?.let { return it }
        }
        val nearIdle = codespaceIdleWakeTimer.isNear(SystemClock.elapsedRealtime())
        var stopping = false
        val earlyWake = if (failureScope == RouteFailureScope.XrayRoute && !lineWasSilent &&
            !waitingForUnderlyingNetwork && isTunnelCurrent(lifecycleToken, tun)
        ) {
            // Unreadable account data must not keep the local repair below from running.
            val wake = runCatching { activeWakeRecoveryConfig() }.getOrNull()
            val target = wake?.let { idleWakeTarget(profile, lifecycleToken, it) }
            val shouldWake = if (wake != null && startedEarly) true else if (wake == null || target == null) false else if (nearIdle) {
                codespaceIdleWakeTimer.claimIfNear(target, SystemClock.elapsedRealtime())
            } else {
                // No GitHub dependency on a healthy route. All saved routes lead to
                // the same server, so none of them can help while it is stopped.
                val generation = underlyingNetworkGeneration.get()
                val status = wake.request.githubToken?.let { githubCoordinator.readIdleStatus(target.codespaceName, it) }
                currentCoroutineContext().ensureActive()
                val stopped = status.confirmsStoppedCodespace(target.codespaceName)
                val current = isTunnelCurrent(lifecycleToken, tun) && routeNetworkIsCurrent(generation) &&
                    activeWakeRecoveryConfig() == wake
                stopping = current && !stopped && status.allowsRunningStandby(target.codespaceName)
                current && stopped || stopping
            }
            // GitHub needs most of a minute to finish stopping and accepts a start only then.
            val wakeBudgetMs = (deadlineMs - SystemClock.elapsedRealtime())
                .let { if (stopping) it else minOf(IDLE_PRIORITY_WAKE_TIMEOUT_MS, it) }
            if (wake != null && shouldWake && wakeBudgetMs > 0) {
                markTunnelUnverified(
                    if (nearIdle) "The route failed near the estimated Codespace idle timeout. Checking GitHub first..."
                    else if (stopping) "GitHub is stopping this Codespace. It starts again as soon as that is done..."
                    else "GitHub reports that this Codespace is stopped. Waking it now..."
                )
                requestRecoveryWake(
                    wake, profile, tun, lifecycleToken, wakeBudgetMs, retryCooldown, prioritizeIdleWake = !stopping
                )
            } else null
        } else null
        // Its port opens a moment after GitHub reports a new server as available. Wait for the
        // selected route then, instead of trying backups and staying on one of them.
        val freshlyStarted = earlyWake is CodespaceWakeOutcome.Ready &&
            (startedEarly || !earlyWake.githubAlreadyAvailable)
        if (freshlyStarted && !waitingForUnderlyingNetwork && isTunnelCurrent(lifecycleToken, tun)) {
            val waitStartedAt = SystemClock.elapsedRealtime()
            val answered = waitUntilCodespaceEndpointReady(
                profile, maxWaitMs = STARTED_ENDPOINT_WAIT_MS, pollIntervalMs = 300L
            )
            logStartupPhase("started_endpoint", activeEngine, waitStartedAt, answered)
            // A newly available host may be usable through the existing core.
            if (core.state.value == TunnelCoreState.Connected) {
                val checkStartedAt = SystemClock.elapsedRealtime()
                val route = withTimeoutOrNull(IDLE_PRIORITY_ROUTE_CHECK_MS) { verifyRouteAfterTransition() }
                logStartupPhase("started_route", activeEngine, checkStartedAt, route?.success == true)
                if (route?.success == true) return route
            }
        }
        if (failureScope == RouteFailureScope.PacketEngine && activeEngine == ActiveVpnEngine.Hev) {
            markTunnelUnverified("The Android packet path stalled; restarting HEV without waking Codespaces...")
            val hevRepair = restartHevDataPathOnce(tun, lifecycleToken)
            if (hevRepair.success) return hevRepair
            lastError = hevRepair.error ?: lastError
        }
        if (!freshlyStarted) repeat(MAX_LOCAL_ROUTE_RECOVERY_ATTEMPTS) { attempt ->
            if (!awaitUnderlyingNetwork(lifecycleToken, tun)) {
                return RunningRouteResult(false, "VPN lifecycle changed while waiting for an underlying network")
            }
            // GitHub can take ten seconds to answer. Transfers that move again by then need no restart.
            val answersNow = core.signsOfLife()
            if (failureScope == RouteFailureScope.XrayRoute && answersBefore != null && answersNow != null &&
                answersNow - answersBefore >= LIVE_TRANSFER_MIN_BYTES
            ) {
                verifyRouteAfterTransition().let { if (it.success) return it }
            }
            val route = restartRouteOnce(profile, tun, lifecycleToken)
            if (route.success || !route.retryAllowed) return route
            lastError = route.error ?: lastError
            if (route.failureScope == RouteFailureScope.DialerBinding) {
                return route
            }
            if (attempt + 1 < MAX_LOCAL_ROUTE_RECOVERY_ATTEMPTS) delay(1_500)
        }
        if (!freshlyStarted) {
            if (lineIsSilent()) return RunningRouteResult(false, SILENT_LINE)
            if (lineWasSilent && core.state.value == TunnelCoreState.Connected) {
                verifyRouteAfterTransition().let { if (it.success) return it }
            }
        }

        // If only the selected phone-to-edge path failed, a measured backup
        // can recover immediately. Keep one actual route attempt before wake;
        // unresolved or invalid candidates are skipped within a bounded scan.
        val fastAlternative = if (freshlyStarted) null else tryAlternativeStoredProfiles(
            currentProfile = profile,
            tun = tun,
            lifecycleToken = lifecycleToken,
            maxCandidates = PRE_WAKE_ALTERNATIVE_ATTEMPTS
        )
        if (fastAlternative != null &&
            (fastAlternative.success || fastAlternative.failureScope == RouteFailureScope.DialerBinding)
        ) return fastAlternative
        lastError = fastAlternative?.error ?: lastError

        // An inconclusive priority status check did not send a start request.
        // The usual wake can still run after local alternatives fail.
        val outcome = earlyWake?.takeUnless {
            it is CodespaceWakeOutcome.TimedOut && it.idlePreflightOnly && it.retryAfterMs == null
        } ?: run {
            val wake = activeWakeRecoveryConfig()
                ?: return tryAlternativeStoredProfiles(profile, tun, lifecycleToken)
                    ?: RunningRouteResult(false, "$lastError No Codespace wake method is configured.")
            val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) {
                return RunningRouteResult(false, "Tunnel recovery deadline reached; automatic retry remains enabled",
                    retryAfterMs = retryCooldown.remainingMs())
            }
            requestRecoveryWake(wake, profile, tun, lifecycleToken, remainingMs, retryCooldown)
        }
        when (outcome) {
            is CodespaceWakeOutcome.Ready -> {
                if (!outcome.routeReady) {
                    val directRoute = waitForDirectRouteAfterStart(
                        profile = profile,
                        tun = tun,
                        lifecycleToken = lifecycleToken,
                        initialError = lastError
                    )
                    if (directRoute.success) return directRoute
                    lastError = directRoute.error ?: lastError
                    return tryAlternativeStoredProfiles(profile, tun, lifecycleToken)
                        ?: directRoute
                }
            }
            is CodespaceWakeOutcome.Failed -> {
                if (outcome.httpCode == 402 || outcome.workerResponse?.quota_blocked == true) {
                    activeAccountId?.let { id ->
                        runCatching { quotaEstimates.recordConfirmedBlock(id) }
                    }
                }
                if (outcome.retryAllowed) retryCooldown.record(outcome.retryAfterMs)
                if (outcome.controlPlaneUnavailable) {
                    val alternative = tryAlternativeStoredProfiles(profile, tun, lifecycleToken)
                        ?: RunningRouteResult(false, outcome.message)
                    return if (alternative.success) alternative else alternative.copy(
                        retryAllowed = alternative.retryAllowed && outcome.retryAllowed,
                        retryAfterMs = listOfNotNull(alternative.retryAfterMs, retryCooldown.remainingMs()).maxOrNull()
                    )
                }
                return RunningRouteResult(
                    false, outcome.message,
                    retryAllowed = outcome.retryAllowed,
                    retryAfterMs = if (outcome.retryAllowed) retryCooldown.remainingMs() else null
                )
            }
            is CodespaceWakeOutcome.TimedOut -> {
                retryCooldown.record(outcome.retryAfterMs)
                val alternative = tryAlternativeStoredProfiles(profile, tun, lifecycleToken)
                    ?: RunningRouteResult(false, outcome.message)
                return if (alternative.success) alternative else alternative.copy(
                    retryAfterMs = listOfNotNull(alternative.retryAfterMs, retryCooldown.remainingMs()).maxOrNull()
                )
            }
        }

        repeat(MAX_LOCAL_ROUTE_RECOVERY_ATTEMPTS) { attempt ->
            if (!awaitUnderlyingNetwork(lifecycleToken, tun)) {
                return RunningRouteResult(false, "VPN lifecycle changed while waiting for an underlying network")
            }
            val route = restartRouteOnce(profile, tun, lifecycleToken)
            if (route.success || !route.retryAllowed) return route
            lastError = route.error ?: lastError
            if (attempt + 1 < MAX_LOCAL_ROUTE_RECOVERY_ATTEMPTS) delay(1_500)
        }
        return tryAlternativeStoredProfiles(profile, tun, lifecycleToken)
            ?: RunningRouteResult(false, lastError)
    }

    private suspend fun awaitUnderlyingNetwork(
        lifecycleToken: Long,
        tun: ParcelFileDescriptor
    ): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        var announced = false
        var quickLooks = 0
        while (waitingForUnderlyingNetwork && isTunnelCurrent(lifecycleToken, tun)) {
            // Android names the network a moment after it was asked. This is not an outage yet.
            if (quickLooks++ < 25) {
                delay(20)
                continue
            }
            if (!announced) {
                markTunnelUnverified("No underlying network. VPN will reconnect automatically when connectivity returns...")
                announced = true
            }
            delay(500)
        }
        val current = isTunnelCurrent(lifecycleToken, tun)
        logStartupPhase("underlying_network", activeEngine, startedAt, current)
        return current
    }

    private fun scheduleRouteRecovery(
        reason: String,
        delayMs: Long = 0L,
        failureScope: RouteFailureScope = RouteFailureScope.Unknown
    ) {
        synchronized(this) {
            if (startJob?.isActive == true || routeRecoveryInProgress || routeRecoveryJob?.isActive == true || reconnectRetryJob?.isActive == true || cleanupJob?.isActive == true) {
                return
            }
            routeRecoveryInProgress = true
            // A verified route failure takes precedence over a pending standby operation.
            standbyHandoffJob?.cancel()
        }

        val lifecycleToken = activeLifecycleToken
        val profile = activeProfile
        val tun = vpnInterface
        if (profile == null || tun == null) {
            routeRecoveryInProgress = false
            failClosed("Tunnel recovery could not access the active VPN interface")
            return
        }

        if (!isTunnelCurrent(lifecycleToken, tun)) {
            routeRecoveryInProgress = false
            return
        }
        markTunnelUnverified("$reason Reconnecting tunnel...")
        routeRecoveryJob = scope.launch {
            lifecycleOperationMutex.withLock {
                try {
                    if (delayMs > 0) {
                        delay(delayMs)
                    }
                    if (!isTunnelCurrent(lifecycleToken, tun)) {
                        return@withLock
                    }

                    val route = recoverRouteWithWorker(
                        profile,
                        tun,
                        lifecycleToken,
                        reason,
                        failureScope
                    )
                    routeRecoveryInProgress = false
                    withContext(Dispatchers.Main) {
                        if (isTunnelCurrent(lifecycleToken, tun)) {
                            if (route.success) {
                                markTunnelVerified("VPN reconnected and route verified", route.verifiedNetworkGeneration)
                            } else if (!route.retryAllowed) {
                                failClosed(route.error ?: "VPN needs configuration changes")
                            } else if (waitingForUnderlyingNetwork && route.retryAfterMs == null) {
                                markTunnelUnverified("No underlying network. Waiting to reconnect...")
                            } else {
                                schedulePersistentReconnect(route.error ?: "Tunnel recovery failed", route.retryAfterMs)
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (isTunnelCurrent(lifecycleToken, tun)) {
                        withContext(Dispatchers.Main) {
                            schedulePersistentReconnect(error.localizedMessage ?: "Transient recovery failure")
                        }
                    }
                } finally {
                    routeRecoveryInProgress = false
                }
            }
        }
    }

    private fun schedulePersistentReconnect(reason: String, retryAfterMs: Long? = null) {
        if (!desiredConnected || reconnectRetryJob?.isActive == true) return
        val token = activeLifecycleToken
        val tun = vpnInterface ?: return
        if (!isTunnelCurrent(token, tun)) return
        healthJob?.cancel()
        healthJob = null
        // Capture before dispatch: a network callback can arrive while the
        // retry coroutine is queued, before it begins its first backoff wait.
        val scheduledNetworkGeneration = underlyingNetworkGeneration.get()
        markTunnelUnverified("$reason Retrying automatically...")
        reconnectRetryJob = scope.launch {
            var attempt = 0
            var retryWaitMs = retryAfterMs
            var retryReason = reason
            var retryNetworkGeneration = scheduledNetworkGeneration
            while (isActive && desiredConnected && isTunnelCurrent(token, tun)) {
                val backoff = reconnectBackoffMs(attempt)
                val retryDelay = reconnectDelayMs(attempt, retryWaitMs)
                var failedHandoffRetry: Long? = null
                markTunnelUnverified("$retryReason Retrying automatically in ${(retryDelay + 999L) / 1000L}s...")
                val lineIsBack = AtomicBoolean()
                val silence = currentLineSilence()
                val lineWatch = if (silence == null) null else launch {
                    val gateways = lineCheckGateways()
                    if (gateways.isNotEmpty()) lineIsBack.set(
                        lineAnswers(gateways, retryDelay + backoff, OUTAGE_LINE_CHECK_MS, OUTAGE_LINE_CHECKS_AT_ONCE)
                    )
                }
                awaitWakeRetryDelay(
                    retryDelay + Random.nextLong(0L, backoff / 5L + 1L), SystemClock::elapsedRealtime,
                    minimumDelayMs = retryWaitMs?.coerceIn(0L, MAX_WAKE_RETRY_DELAY_MS) ?: 0L,
                    shouldRetryEarly = {
                        val generation = underlyingNetworkGeneration.get()
                        when {
                            lineIsBack.get() -> true
                            !routeNetworkIsCurrent(generation) || generation == retryNetworkGeneration -> false
                            core.state.value in setOf(TunnelCoreState.Error, TunnelCoreState.Disconnected) -> true
                            failedHandoffGeneration == generation -> {
                                failedHandoffRetry = generation
                                true
                            }
                            else -> false
                        }
                    }
                )
                lineWatch?.cancel()
                if (!desiredConnected || !isTunnelCurrent(token, tun)) break
                lifecycleOperationMutex.withLock {
                    if (!desiredConnected || !isTunnelCurrent(token, tun)) return@launch
                    if (failedHandoffRetry?.let { !routeNetworkIsCurrent(it) } == true) {
                        // The early retry was based on a failed path that has since changed.
                        // Retry-After has elapsed; let the new handoff verify before repairing.
                        retryWaitMs = null
                        return@withLock
                    }
                    attempt = (attempt + 1).coerceAtMost(4)
                    val profile = activeProfile
                    if (profile == null) {
                        withContext(Dispatchers.Main) {
                            if (desiredConnected && isTunnelCurrent(token, tun)) {
                                failClosed("No active VPN profile is available to reconnect")
                            }
                        }
                        return@launch
                    }
                    val route = try {
                        recoverRouteWithWorker(profile, tun, token, retryReason)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        RunningRouteResult(false, error.localizedMessage ?: "Recovery temporarily unavailable")
                    }
                    // The return of the line is a reason for one early attempt, not for a row of them.
                    if (lineIsBack.get() && lineSilence === silence && route.error != SILENT_LINE) lineSilence = null
                    retryWaitMs = route.retryAfterMs
                    retryReason = route.error ?: retryReason
                    retryNetworkGeneration = underlyingNetworkGeneration.get()
                    withContext(Dispatchers.Main) {
                        if (!desiredConnected || !isTunnelCurrent(token, tun)) return@withContext
                        if (route.success) {
                            synchronized(this@G2RayVpnService) {
                                reconnectRetryJob = null
                                markTunnelVerified("VPN automatically reconnected and route verified", route.verifiedNetworkGeneration)
                            }
                        } else if (!route.retryAllowed) {
                            failClosed(route.error ?: "VPN needs configuration changes")
                        } else {
                            markTunnelUnverified("$retryReason Retrying automatically...")
                        }
                    }
                    if (route.success || !route.retryAllowed) return@launch
                }
            }
        }
    }

    @Synchronized
    private fun registerUnderlyingNetworkMonitor() {
        if (destroyed || underlyingNetworkCallback != null) {
            return
        }
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
            ?: throw IllegalStateException("Android connectivity service is unavailable")
        // Android 12+ selects the best physical network asynchronously. Mark
        // the route unavailable before registering the callback so startup
        // cannot race ahead and hand libXray an unbound outer socket.
        applyUnderlyingNetwork(null, triggerVerification = false)
        synchronized(availableUnderlyingNetworks) {
            availableUnderlyingNetworks.clear()
            lostUnderlyingNetworks.clear()
        }

        var mergingInitialSnapshot = true
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = synchronized(this@G2RayVpnService) {
                if (underlyingNetworkCallback !== this || destroyed) {
                    return@synchronized
                }
                if (usesPlatformBestUnderlyingNetwork) {
                    applyUnderlyingNetwork(network, triggerVerification = true)
                    return@synchronized
                }
                synchronized(availableUnderlyingNetworks) {
                    lostUnderlyingNetworks.remove(network)
                }
                if (underlyingNetwork != null) return@synchronized
                // The request itself guarantees INTERNET + NOT_VPN. Use this
                // provisional network immediately on older Android releases;
                // onCapabilitiesChanged will score and replace it if needed.
                applyUnderlyingNetwork(network, triggerVerification = true)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) = synchronized(this@G2RayVpnService) {
                if (underlyingNetworkCallback !== this || destroyed) {
                    return@synchronized
                }
                if (usesPlatformBestUnderlyingNetwork) {
                    applyUnderlyingNetwork(
                        network = network.takeIf {
                            underlyingNetworkScore(networkCapabilities) != Int.MIN_VALUE
                        },
                        triggerVerification = true
                    )
                    return@synchronized
                }
                synchronized(availableUnderlyingNetworks) {
                    if (underlyingNetworkScore(networkCapabilities) == Int.MIN_VALUE) {
                        availableUnderlyingNetworks.remove(network)
                    } else {
                        lostUnderlyingNetworks.remove(network)
                        availableUnderlyingNetworks[network] = networkCapabilities
                    }
                }
                applyUnderlyingNetwork(
                    network = preferredUnderlyingNetwork(),
                    triggerVerification = true
                )
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                synchronized(this@G2RayVpnService) {
                    if (underlyingNetworkCallback !== this || network != underlyingNetwork || destroyed) return
                    val previous = underlyingLinkSnapshot
                    val current = UnderlyingLinkSnapshot(linkProperties)
                    underlyingLinkSnapshot = current
                    // A DHCP or carrier reconfiguration can retain the same Network handle.
                    if (previous != null && previous != current) {
                        applyUnderlyingNetwork(network, triggerVerification = true, linkChanged = true)
                    }
                }
            }

            override fun onLost(network: Network) = synchronized(this@G2RayVpnService) {
                if (underlyingNetworkCallback !== this || destroyed) {
                    return@synchronized
                }
                if (usesPlatformBestUnderlyingNetwork) {
                    if (underlyingNetwork == network) {
                        applyUnderlyingNetwork(null, triggerVerification = true)
                    }
                    return@synchronized
                }
                synchronized(availableUnderlyingNetworks) {
                    if (mergingInitialSnapshot) lostUnderlyingNetworks.add(network)
                    availableUnderlyingNetworks.remove(network)
                }
                applyUnderlyingNetwork(
                    network = preferredUnderlyingNetwork(),
                    triggerVerification = true
                )
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        underlyingNetworkCallback = callback
        usesPlatformBestUnderlyingNetwork = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            usesPlatformBestUnderlyingNetwork = true
            val registered = runCatching {
                registerPlatformBestNetworkCallback(connectivityManager, request, callback)
            }.isSuccess
            if (registered) return
            usesPlatformBestUnderlyingNetwork = false
        }

        fun registerRegularCallback(): Boolean =
            runCatching {
                connectivityManager.registerNetworkCallback(request, callback)
            }.isSuccess

        fun publishSnapshot(registered: Boolean, verify: Boolean) {
            try {
                if (registered) mergeUnderlyingNetworkSnapshot(connectivityManager)
                else seedUnderlyingNetworks(connectivityManager)
            } catch (error: RuntimeException) {
                Log.w("G2RayVpnService", "Unable to read the underlying network snapshot", error)
                return
            } finally {
                mergingInitialSnapshot = false
                synchronized(availableUnderlyingNetworks) { lostUnderlyingNetworks.clear() }
            }
            applyUnderlyingNetwork(preferredUnderlyingNetwork(), triggerVerification = verify)
        }

        val registered = registerRegularCallback()
        publishSnapshot(registered, verify = false)
        if (!registered) {
            // The first snapshot can be empty when Android is offline.
            // Poll only until a callback is registered, or this capture ends.
            networkMonitorRetryJob = scope.launch {
                while (isActive) {
                    delay(5_000)
                    synchronized(this@G2RayVpnService) {
                        if (destroyed || underlyingNetworkCallback !== callback) return@launch
                        mergingInitialSnapshot = true
                        // Do not merge stale candidates from the previous poll.
                        synchronized(availableUnderlyingNetworks) { availableUnderlyingNetworks.clear() }
                        val retryRegistered = registerRegularCallback()
                        publishSnapshot(retryRegistered, verify = true)
                        if (retryRegistered) {
                            networkMonitorRetryJob = null
                            return@launch
                        }
                    }
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerPlatformBestNetworkCallback(
        connectivityManager: ConnectivityManager,
        request: NetworkRequest,
        callback: ConnectivityManager.NetworkCallback
    ) {
        connectivityManager.registerBestMatchingNetworkCallback(
            request,
            callback,
            Handler(Looper.getMainLooper())
        )
    }

    @Suppress("DEPRECATION")
    private fun seedUnderlyingNetworks(connectivityManager: ConnectivityManager) {
        val snapshot = snapshotUnderlyingNetworks(connectivityManager)
        synchronized(availableUnderlyingNetworks) {
            availableUnderlyingNetworks.clear()
            lostUnderlyingNetworks.clear()
            availableUnderlyingNetworks.putAll(snapshot)
        }
    }

    private fun mergeUnderlyingNetworkSnapshot(connectivityManager: ConnectivityManager) {
        val snapshot = snapshotUnderlyingNetworks(connectivityManager)
        synchronized(availableUnderlyingNetworks) {
            val merged = mergeUnderlyingNetworkCandidates(
                callbackObserved = availableUnderlyingNetworks,
                callbackLost = lostUnderlyingNetworks,
                snapshot = snapshot
            )
            availableUnderlyingNetworks.clear()
            availableUnderlyingNetworks.putAll(merged)
        }
    }

    @Suppress("DEPRECATION")
    private fun snapshotUnderlyingNetworks(
        connectivityManager: ConnectivityManager
    ): Map<Network, NetworkCapabilities> {
        return buildMap {
            connectivityManager.allNetworks.forEach { network ->
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                    ?: return@forEach
                if (underlyingNetworkScore(capabilities) != Int.MIN_VALUE) {
                    put(network, capabilities)
                }
            }
        }
    }

    private fun preferredUnderlyingNetwork(): Network? {
        return synchronized(availableUnderlyingNetworks) {
            availableUnderlyingNetworks
                .asSequence()
                .map { (network, capabilities) ->
                    network to underlyingNetworkScore(capabilities)
                }
                .maxByOrNull { (network, score) ->
                    score + if (network == underlyingNetwork) 3 else 0
                }
                ?.first
        }
    }

    private fun underlyingNetworkScore(capabilities: NetworkCapabilities): Int {
        val transportScore = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 40
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 30
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
            else -> 10
        }
        return underlyingNetworkPreferenceScore(
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isNotVpn = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            isNotMetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            transportScore = transportScore
        )
    }

    private fun applyUnderlyingNetwork(network: Network?, triggerVerification: Boolean) =
        applyUnderlyingNetwork(network, triggerVerification, linkChanged = false)

    @Synchronized
    private fun applyUnderlyingNetwork(network: Network?, triggerVerification: Boolean, linkChanged: Boolean) {
        if (destroyed) return
        val previous = underlyingNetwork
        val wasWaiting = waitingForUnderlyingNetwork
        if (previous == network && !linkChanged) {
            waitingForUnderlyingNetwork = network == null
            SocketProtector.updateUnderlyingNetwork(network)
            return
        }

        cancelEdgeRefresh()
        underlyingNetwork = network
        if (previous != network) underlyingLinkSnapshot = null
        waitingForUnderlyingNetwork = network == null
        SocketProtector.updateUnderlyingNetwork(network, linkChanged)
        // Socket errors are generation-scoped. Clearing here can erase a
        // replacement network's first real failure after it is published.
        // Serialized transition verification resets probe connections on
        // the changed link. A separate reset job could retire a newer client.
        synchronized(sessionProfileHealth) {
            sessionProfileHealth.clear()
        }
        if (triggerVerification) {
            underlyingNetworkGeneration.incrementAndGet()
            // A prompt probe on the old network must release the lifecycle
            // mutex instead of delaying the replacement network's verification.
            routeReverifyJob?.cancel()
            routeReverifyJob = null
            // A periodic probe owns the same mutex and clients as handoff
            // verification. Cancel its obsolete wait too; otherwise the new
            // physical path can sit behind both old full-path/SOCKS deadlines.
            if (healthJob?.isActive == true) {
                healthJob?.cancel()
                healthJob = null
                if (core.state.value == TunnelCoreState.Connected && activeProfile != null &&
                    !routeRecoveryInProgress && routeRecoveryJob?.isActive != true &&
                    reconnectRetryJob?.isActive != true
                ) {
                    startCoreHealthMonitor()
                }
            }
        }
        if (previous != network) {
            val underlyingNetworksAccepted = runCatching {
                setUnderlyingNetworks(network?.let { arrayOf(it) } ?: emptyArray())
            }.getOrElse { error ->
                Log.w("G2RayVpnService", "Could not publish the selected underlying network", error)
                false
            }
            if (!underlyingNetworksAccepted) {
                Log.w("G2RayVpnService", "Android rejected the selected underlying network metadata")
            }
        }

        // Keep wake sockets bound while an error guard is held, but do not
        // turn a terminal configuration failure into an implicit reconnect.
        if (!triggerVerification || activeProfile == null || cleanupJob?.isActive == true) {
            return
        }
        if (network == null) {
            networkHandoffJob?.cancel()
            networkHandoffJob = null
            val token = activeLifecycleToken
            val tun = vpnInterface
            val networkGeneration = underlyingNetworkGeneration.get()
            scope.launch {
                withContext(Dispatchers.Main) {
                    synchronized(this@G2RayVpnService) {
                        if (
                            waitingForUnderlyingNetwork &&
                            networkGeneration == underlyingNetworkGeneration.get() &&
                            tun != null && isTunnelCurrent(token, tun)
                        ) {
                            markTunnelUnverified("Underlying network changed. Waiting to reconnect...")
                        }
                    }
                }
            }
            return
        }

        val shouldVerify = wasWaiting || previous != null
        if (!shouldVerify || startJob?.isActive == true) {
            return
        }
        queueNetworkVerification(wasWaiting)
    }

    @Synchronized
    private fun queueNetworkVerification(wasWaiting: Boolean) {
        networkHandoffJob?.cancel()
        val handoffNetworkGeneration = underlyingNetworkGeneration.get()
        networkHandoffJob = scope.launch {
            delay(NETWORK_HANDOFF_RECOVERY_DELAY_MS)
            lifecycleOperationMutex.withLock {
                val token = activeLifecycleToken
                val tun = vpnInterface
                fun handoffIsCurrent(): Boolean = isActive && !waitingForUnderlyingNetwork &&
                    handoffNetworkGeneration == underlyingNetworkGeneration.get() &&
                    tun != null && isTunnelCurrent(token, tun)
                when (
                    networkHandoffAction(
                        coroutineActive = handoffIsCurrent(),
                        hasVpnInterface = tun != null,
                        coreState = core.state.value
                    )
                ) {
                    NetworkHandoffAction.Ignore -> return@withLock
                    NetworkHandoffAction.Defer -> return@withLock
                    NetworkHandoffAction.RecoverCore -> {
                        synchronized(this@G2RayVpnService) {
                            if (handoffIsCurrent()) {
                                scheduleRouteRecovery(
                                    core.lastError.value ?: "Xray stopped while the underlying network was unavailable"
                                )
                            }
                        }
                    }
                    NetworkHandoffAction.VerifyRoute -> {
                        val route = verifyRouteAfterTransition()
                        if (!handoffIsCurrent()) return@withLock
                        if (route.success) {
                            if (wasWaiting || !VpnStateRepository.state.value.tunnelVerified) {
                                withContext(Dispatchers.Main) {
                                    synchronized(this@G2RayVpnService) {
                                        if (handoffIsCurrent()) {
                                            markTunnelVerified("VPN connected after network handoff", handoffNetworkGeneration)
                                        }
                                    }
                                }
                            }
                        } else {
                            synchronized(this@G2RayVpnService) {
                                if (handoffIsCurrent()) {
                                    if (reconnectRetryJob?.isActive == true) {
                                        failedHandoffGeneration = handoffNetworkGeneration
                                    }
                                    scheduleRouteRecovery(
                                        route.error ?: "Tunnel route failed after network handoff",
                                        failureScope = route.failureScope
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun unregisterUnderlyingNetworkMonitor() {
        val callback = underlyingNetworkCallback
        underlyingNetworkCallback = null
        networkMonitorRetryJob?.cancel()
        networkMonitorRetryJob = null
        usesPlatformBestUnderlyingNetwork = false
        networkHandoffJob?.cancel()
        networkHandoffJob = null
        underlyingNetwork = null
        underlyingLinkSnapshot = null
        synchronized(availableUnderlyingNetworks) {
            availableUnderlyingNetworks.clear()
            lostUnderlyingNetworks.clear()
        }
        waitingForUnderlyingNetwork = false
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        if (callback != null && connectivityManager != null) {
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
        if (canPublishServiceState()) {
            SocketProtector.updateUnderlyingNetwork(null)
            runCatching { setUnderlyingNetworks(null) }
        }
    }

    private fun rememberLastProfileContext(rawProfile: String, accountId: String?) {
        runCatching {
            secureStore.putStrings(
                mapOf(
                    PREF_LAST_RAW_PROFILE_URI to rawProfile,
                    PREF_LAST_ACCOUNT_ID to accountId,
                    PREF_DESIRED_CONNECTED to "true"
                )
            )
        }
    }

    private fun restoreLastRawProfile(): String? {
        return runCatching {
            secureStore.getString(PREF_LAST_RAW_PROFILE_URI, null)
        }.getOrNull()
    }

    private fun restoreLastAccountId(): String? {
        return runCatching {
            secureStore.getString(PREF_LAST_ACCOUNT_ID, null)
        }.getOrNull()
    }

    private fun selectedProfileForSystemStart(): StoredG2RayProfile {
        check(accountRepository.savedDataReady.value) {
            "Saved VPN settings are unavailable. Open the app to recover them."
        }
        val selection = accountRepository.activeSelection.value
        return accountRepository.profiles.value.firstOrNull {
            it.id == selection.profileId && it.accountId == selection.accountId
        } ?: throw IllegalStateException(
            "No valid active VLESS profile. Import and select a profile first."
        )
    }

    private fun profileBindingFailure(profile: G2RayProfile, accountId: String?): String? {
        if (accountId.isNullOrBlank()) return null
        if (!accountRepository.savedDataReady.value) {
            return "Saved VPN settings are unavailable. Open the app to recover them."
        }
        val account = accountRepository.accounts.value.firstOrNull { it.id == accountId }
            ?: return "The selected Codespace is unavailable. Choose a saved Codespace and retry."
        val expected = account.codespaceName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return "This VPN config belongs to a different Codespace. Select a matching config and retry."
            .takeIf { CodespaceProfileIdentity.conflictsWith(profile, expected) }
    }

    private fun profileCandidatesForAccount(accountId: String?): List<StoredG2RayProfile> =
        parsedProfilesForAccount(accountId).map { it.first }.toList()

    private fun parsedProfilesForAccount(accountId: String?): Sequence<Pair<StoredG2RayProfile, G2RayProfile>> {
        if (accountId.isNullOrBlank()) return emptySequence()
        // Existing links can predate import validation or a later account edit.
        // Filter before ranking/limiting so stale bindings cannot crowd out
        // valid backups or spend a route attempt on another host.
        return accountRepository.profiles.value.asSequence()
            .filter { it.accountId == accountId }
            .mapNotNull { stored ->
                val parsed = VlessUriParser.parse(stored.rawUri).getOrNull() ?: return@mapNotNull null
                if (profileBindingFailure(parsed, accountId) == null) stored to parsed else null
            }
    }

    private fun systemAlwaysOnEnabled(): Boolean? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        runCatching { isAlwaysOn }.getOrNull()
    } else null

    private fun canPublishServiceState(): Boolean {
        val owner = SocketProtector.vpnService
        return owner == null || owner === this
    }

    private fun refreshSystemProtectionState() {
        if (!canPublishServiceState()) return
        if (destroyed) {
            VpnStateRepository.state.update { it.copy(alwaysOnVpn = null, blockConnectionsWithoutVpn = null) }
            return
        }
        val alwaysOn = systemAlwaysOnEnabled()
        val lockdown = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { isLockdownEnabled }.getOrNull()
        } else null
        VpnStateRepository.state.update {
            it.copy(alwaysOnVpn = alwaysOn, blockConnectionsWithoutVpn = lockdown)
        }
    }

    private fun clearLastRawProfile() {
        runCatching {
            secureStore.remove(PREF_LAST_RAW_PROFILE_URI, PREF_LAST_ACCOUNT_ID)
        }
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(status: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun buildNotification(status: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = if (systemAlwaysOnEnabled() == true) pendingIntent else PendingIntent.getService(
            this, 1, Intent(this, G2RayVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.g2ray.client.R.drawable.ic_vpn_notification)
            .setContentTitle("G2Ray VPN")
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(status))
            .setContentIntent(pendingIntent)
            .addAction(0, if (systemAlwaysOnEnabled() == true) "Manage VPN" else "Disconnect", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "G2Ray VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows active VPN connection status"
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        destroyed = true
        foregroundStarted = false
        pendingStartAfterCleanup = false
        pendingStartIntent = null
        if (canPublishServiceState()) {
            VpnStateRepository.state.update { it.copy(alwaysOnVpn = null, blockConnectionsWithoutVpn = null) }
        }
        val state = VpnStateRepository.state.value.tunnelState
        val shouldCleanup = state == TunnelState.Starting ||
            state == TunnelState.Connected ||
            state == TunnelState.Stopping ||
            vpnInterface != null

        if (shouldCleanup) {
            cleanupTunnel(
                finalState = TunnelState.Disconnected,
                finalMessage = "Disconnected",
                publishStopping = false,
                stopService = false
            )
        }

        unregisterUnderlyingNetworkMonitor()
        unregisterIdleTransitionMonitor()

        // Dialer callbacks may still arrive while Xray stops. Never clear a newer service.
        fun releaseOwner() {
            SocketProtector.releaseService(this)
            tunKeeper.close()
            scope.cancel()
        }
        val cleanup = cleanupJob
        if (cleanup == null) releaseOwner() else cleanup.invokeOnCompletion { releaseOwner() }
        super.onDestroy()
    }
}
