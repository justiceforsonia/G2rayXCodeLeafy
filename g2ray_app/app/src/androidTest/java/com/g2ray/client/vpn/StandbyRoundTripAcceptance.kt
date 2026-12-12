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
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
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
 * Refuse a second reset, a standby mutation, or a change in developer activity.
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

    suspend fun run(primaryToken: String, checkBackup: () -> Unit, probe: () -> String) = coroutineScope {
        check(route() == "primary" && read("standbyHandoffJob") == null)
        val api = GitHubNetwork.createApiService(false, SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
        val realStop = GitHubNetwork.createStopApiService(false, SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
        val anchor = requireNotNull(GitHubCodespaceCoordinator(api).readIdleStatus(primaryName, primaryToken))
        check(anchor.name == primaryName && anchor.state == "Available" && anchor.pending_operation == false)
        val ageMs = System.currentTimeMillis() - Instant.parse(requireNotNull(anchor.last_used_at)).toEpochMilli()
        val shortened = (ageMs / 60_000L).toInt() + 3
        require(shortened in 5..(requireNotNull(anchor.idle_timeout_minutes) - 5)) {
            "Need at least two minutes idle and ample real time before provider expiry"
        }
        val near = anchor.copy(idle_timeout_minutes = shortened)
        val stopCount = AtomicInteger()
        val startCount = AtomicInteger()
        val observations = AtomicInteger()
        val approvals = AtomicInteger()
        val first = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - first
        val controlled = object : GitHubCodespacesApiService {
            override suspend fun getCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                check(codespaceName == primaryName || codespaceName == backup.codespaceName)
                val response = api.getCodespace(codespaceName, authorization)
                if (codespaceName == primaryName && stopCount.get() == 0 && response.isSuccessful) {
                    check(response.body() == anchor) { "Primary session changed during preflight" }
                    approvals.incrementAndGet()
                    return Response.success(near, response.headers())
                }
                return response
            }

            override suspend fun startCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                check(codespaceName == primaryName && stopCount.get() == 1 && startCount.incrementAndGet() == 1)
                report("event=primary_start t_ms=${elapsed()}")
                return api.startCodespace(codespaceName, authorization)
            }
        }
        val gatedStop = object : GitHubCodespaceStopApiService {
            override suspend fun stopCodespace(codespaceName: String, authorization: String): Response<GitHubCodespaceResponse> {
                check(codespaceName == primaryName && route() == "standby" && approvals.get() >= 2)
                checkBackup()
                check(api.getCodespace(primaryName, authorization).body() == anchor && route() == "standby")
                check(stopCount.incrementAndGet() == 1)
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
        val monitor = launch(Dispatchers.IO) {
            while (isActive) {
                val before = route()
                val start = elapsed()
                val result = try {
                    probe()
                    observations.incrementAndGet()
                    "ok"
                } catch (error: IOException) {
                    error.javaClass.simpleName
                }
                report("event=round_trip_https start_ms=$start end_ms=${elapsed()} result=$result from=$before to=${route()}")
                delay(300L)
            }
        }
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
            report("event=round_trip_complete tun_retained=true stops=1 starts=1 t_ms=${elapsed()}")
        } finally {
            active?.cancel()
            synchronized(service) {
                timer.clear()
                delegate.set(service, original)
                stopDelegate.set(service, originalStop)
            }
            monitor.cancelAndJoin()
        }
    }
}
