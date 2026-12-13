package com.g2ray.client.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.g2ray.client.model.G2RayProfile
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceResponse
import com.g2ray.client.network.GitHubCodespaceStopApiService
import com.g2ray.client.network.GitHubCodespacesApiService
import com.g2ray.client.network.GitHubNetwork
import com.g2ray.client.network.confirmsStoppedCodespace
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import retrofit2.Response

/**
 * Instrumentation only. Shorten just the local estimate for one unchanged idle
 * session. Both routes, provider operations, health proofs and the TUN are real.
 * Refuse a second reset or a change in developer activity. Cold mode also
 * permits exactly one acknowledged standby start and post-handback stop. The
 * opt-in simulation uses two real exits but never sends a provider mutation.
 */
internal class StandbyRoundTripAcceptance(
    private val service: G2RayVpnService,
    private val connectivity: ConnectivityManager,
    private val primaryAccount: String,
    private val primaryName: String,
    private val primaryProfile: G2RayProfile,
    private val backup: CodespaceStandby,
    private val report: (String) -> Unit
) {
    private fun field(name: String) = G2RayVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun read(name: String) = field(name).get(service)
    private val vpn = requireNotNull(connectivity.activeNetwork)
    private val tun = requireNotNull(read("vpnInterface") as? ParcelFileDescriptor)

    private fun route(): String {
        check(read("vpnInterface") === tun && tun.fileDescriptor.valid() && connectivity.activeNetwork == vpn &&
            connectivity.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        ) { "Android VPN capture changed during the round trip" }
        if (!VpnStateRepository.state.value.tunnelVerified) return "switching"
        return when (read("activeAccountId")) {
            primaryAccount -> {
                check(read("activeProfile") == primaryProfile && read("activeStandbyName") == null)
                "primary"
            }
            backup.accountId -> {
                check(read("activeProfile") == backup.profile && read("activeStandbyName") == backup.displayName)
                "standby"
            }
            else -> error("Unexpected runtime account")
        }
    }

    suspend fun run(
        primaryToken: String,
        coldStandbyToken: String?,
        simulateReset: Boolean,
        checkBackup: () -> Unit,
        checkHandback: () -> Unit,
        probe: () -> String,
        freshProbe: () -> String
    ) = coroutineScope {
        check(route() == "primary" && read("standbyHandoffJob") == null)
        require(!simulateReset || coldStandbyToken == null)
        val api = GitHubNetwork.createApiService(false, SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
        val realStop = GitHubNetwork.createStopApiService(false, SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
        val anchor = requireNotNull(GitHubCodespaceCoordinator(api).readIdleStatus(primaryName, primaryToken))
        check(anchor.name == primaryName && anchor.state == "Available" && anchor.pending_operation == false)
        suspend fun requireStandbyStopped(token: String): GitHubCodespaceResponse {
            val status = GitHubCodespaceCoordinator(api).readIdleStatus(backup.codespaceName, token)
            check(status.confirmsStoppedCodespace(backup.codespaceName)) { "Standby shutdown not confirmed" }
            return requireNotNull(status)
        }
        if (coldStandbyToken != null) {
            requireStandbyStopped(coldStandbyToken)
            report("event=cold_standby_initial shutdown_confirmed=true")
        }
        val ageMs = System.currentTimeMillis() - Instant.parse(requireNotNull(anchor.last_used_at)).toEpochMilli()
        val shortened = (ageMs / 60_000L).toInt() + 3
        require(shortened in 5..(requireNotNull(anchor.idle_timeout_minutes) - 5)) {
            "Need at least two minutes idle and ample real time before provider expiry"
        }
        val near = anchor.copy(idle_timeout_minutes = shortened)
        val stopCount = AtomicInteger()
        val startCount = AtomicInteger()
        var simulatedShutdownAt = Long.MAX_VALUE
        val peerStart = AtomicBoolean()
        val peerAck = AtomicBoolean()
        val pendingPeerSession = AtomicReference<String?>()
        val peerStop = AtomicBoolean()
        val socksPort = requireNotNull((read("core") as XrayCoreManager).activeSocksPort())
        val observations = AtomicInteger()
        val approvals = AtomicInteger()
        val first = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - first
        report("event=round_trip_begin elapsed_ms=$first")
        val exits = mutableMapOf<String, Int>()
        // Per-run ordinals let us distinguish old sockets from newly routed
        // requests without writing any client or exit address to the log.
        fun exitId(address: String) = synchronized(exits) { exits.getOrPut(address) { exits.size + 1 } }
        val controlled = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                check(codespaceName == primaryName || codespaceName == backup.codespaceName)
                val response = api.getCodespace(codespaceName, authorization)
                if (simulateReset && codespaceName == primaryName && stopCount.get() == 1 && startCount.get() == 0) {
                    check(response.body() == anchor && route() == "standby")
                    val done = elapsed() >= simulatedShutdownAt
                    return Response.success(anchor.copy(
                        state = if (done) "Shutdown" else "ShuttingDown",
                        pending_operation = !done
                    ), response.headers())
                }
                if (codespaceName == backup.codespaceName && response.isSuccessful) {
                    val status = response.body()
                    val pending = pendingPeerSession.get()
                    if (pending != null && status?.name == codespaceName && status.state == "Available" &&
                        status.pending_operation == false && status.last_used_at == pending &&
                        peerAck.compareAndSet(false, true)
                    ) report("event=standby_session_confirmed t_ms=${elapsed()}")
                }
                if (codespaceName == primaryName && stopCount.get() == 0 && response.isSuccessful) {
                    check(response.body() == anchor) { "Primary session changed during preflight" }
                    approvals.incrementAndGet()
                    return Response.success(near, response.headers())
                }
                return response
            }

            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                if (codespaceName == backup.codespaceName) {
                    check(coldStandbyToken != null && route() == "primary" && stopCount.get() == 0)
                    val before = requireStandbyStopped(coldStandbyToken)
                    check(peerStart.compareAndSet(false, true))
                    report("event=standby_start t_ms=${elapsed()}")
                    val response = api.startCodespace(codespaceName, authorization)
                    val body = response.body()
                    peerAck.set(response.isSuccessful && body?.name == codespaceName &&
                        body.state.equals("starting", ignoreCase = true))
                    val state = body?.state?.takeIf { it in setOf("Shutdown", "Queued", "Starting", "Available") }
                    if (response.code() == 200 && body?.name == codespaceName && state in setOf("Shutdown", "Queued")) {
                        val prior = Instant.parse(requireNotNull(before.last_used_at))
                        val started = Instant.parse(requireNotNull(body.last_used_at))
                        val date = requireNotNull(response.headers().getDate("Date")).time
                        if (started > prior && date - started.toEpochMilli() in -2_000L..15_000L) {
                            pendingPeerSession.set(body.last_used_at)
                        }
                    }
                    report("event=standby_start_reply http=${response.code()} state=$state acknowledged=${peerAck.get()} t_ms=${elapsed()}")
                    return response
                }
                check(codespaceName == primaryName && stopCount.get() == 1 && startCount.incrementAndGet() == 1)
                if (simulateReset) {
                    report("event=simulated_primary_start t_ms=${elapsed()}")
                    return api.getCodespace(primaryName, authorization)
                }
                report("event=primary_start t_ms=${elapsed()}")
                return api.startCodespace(codespaceName, authorization)
            }
        }
        val gatedStop = object : GitHubCodespaceStopApiService {
            override suspend fun stopCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                if (codespaceName == backup.codespaceName) {
                    check(coldStandbyToken != null && peerAck.get() && stopCount.get() == 1 && startCount.get() == 1)
                    check(route() == "primary")
                    checkHandback()
                    check(route() == "primary" && peerStop.compareAndSet(false, true))
                    report("event=standby_stop primary_exit_verified=true t_ms=${elapsed()}")
                    return realStop.stopCodespace(codespaceName, authorization)
                }
                check(codespaceName == primaryName && route() == "standby" && approvals.get() >= 2)
                check(coldStandbyToken == null || peerAck.get()) { "Not risking a reset with ambiguous standby ownership" }
                checkBackup()
                check(api.getCodespace(primaryName, authorization).body() == anchor && route() == "standby")
                check(stopCount.incrementAndGet() == 1)
                if (simulateReset) {
                    report("event=simulated_primary_stop standby_exit_verified=true t_ms=${elapsed()}")
                    // The provider acknowledges the POST before the slow shutdown completes.
                    simulatedShutdownAt = elapsed() + 55_000L
                    return Response.success(anchor.copy(state = "ShuttingDown", pending_operation = true))
                }
                report("event=primary_stop standby_exit_verified=true t_ms=${elapsed()}")
                return realStop.stopCodespace(codespaceName, authorization)
            }
        }
        val delegate = field("githubCoordinator\$delegate")
        val stopDelegate = field("githubStopApiService\$delegate")
        val original = delegate.get(service)
        val originalStop = stopDelegate.get(service)
        val timer = read("codespaceIdleWakeTimer") as CodespaceIdleWakeTimer
        val target = IdleWakeTarget(read("activeLifecycleToken") as Long, primaryAccount, primaryName)
        fun monitor(kind: String, request: () -> String) = launch(Dispatchers.IO) {
            while (isActive) {
                val before = route()
                val start = elapsed()
                var exit = 0
                val result = try {
                    exit = exitId(request())
                    if (kind == "round_trip_https") observations.incrementAndGet()
                    "ok"
                } catch (error: IOException) {
                    error.javaClass.simpleName
                }
                report("event=$kind start_ms=$start end_ms=${elapsed()} result=$result from=$before to=${route()} exit=$exit")
                delay(300L)
            }
        }
        val retained = monitor("round_trip_https", probe)
        val fresh = monitor("fresh_https", freshProbe)
        var active: Job? = null
        try {
            withTimeout(15_000L) { while (observations.get() < 3) delay(100L) }
            val operation = synchronized(service) {
                check(read("standbyHandoffJob") == null && route() == "primary")
                delegate.set(service, lazyOf(GitHubCodespaceCoordinator(controlled)))
                stopDelegate.set(service, lazyOf(gatedStop))
                timer.clear()
                timer.observe(target, near, System.currentTimeMillis(), SystemClock.elapsedRealtime())
                G2RayVpnService::class.java.getDeclaredMethod("maybeLaunchStandbyBackupHandoff")
                    .apply { isAccessible = true }.invoke(service)
                requireNotNull(read("standbyHandoffJob") as? Job) { "Prewarm was not admitted" }
            }
            active = operation
            withTimeout(480_000L) { operation.join() }
            val returned = observations.get()
            withTimeout(15_000L) { while (observations.get() < returned + 3) delay(100L) }
            check(!operation.isCancelled && stopCount.get() == 1 && startCount.get() == 1 && route() == "primary")
            if (coldStandbyToken != null) {
                check(peerStart.get() && peerAck.get() && peerStop.get())
                requireStandbyStopped(coldStandbyToken)
                report("event=cold_standby_final shutdown_confirmed=true t_ms=${elapsed()}")
            }
            report("event=core_continuity same_listener=${socksPort == (read("core") as XrayCoreManager).activeSocksPort()}")
            val operations = if (simulateReset) "stops=0 starts=0 simulated_reset=true" else "stops=1 starts=1"
            report("event=round_trip_complete tun_retained=true $operations t_ms=${elapsed()}")
        } finally {
            active?.cancel()
            synchronized(service) {
                timer.clear()
                delegate.set(service, original)
                stopDelegate.set(service, originalStop)
            }
            retained.cancelAndJoin()
            fresh.cancelAndJoin()
        }
    }
}
