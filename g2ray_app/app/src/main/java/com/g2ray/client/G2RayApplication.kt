package com.g2ray.client

import android.app.Application
import android.os.Build
import com.g2ray.client.data.AccountRepository
import com.g2ray.client.data.DirectSender
import com.g2ray.client.data.EncryptedPrefsStore
import com.g2ray.client.data.QuotaEstimateStore
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubNetwork
import com.g2ray.client.network.RouteMeasurementContext
import com.g2ray.client.update.CodespaceRemoteProcess
import com.g2ray.client.update.CodespaceUpdater
import com.g2ray.client.update.NewestVersion
import com.g2ray.client.vpn.SocketProtector
import com.g2ray.client.vpn.DiagnosticEvents
import com.g2ray.client.vpn.VpnEnginePreferences
import java.io.File
import kotlinx.coroutines.*

class G2RayApplication : Application() {
    private val diagnosticScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override fun onCreate() {
        super.onCreate()
        // The keeper process only holds the VPN interface. Saved data has one reader and writer.
        if (isKeeperProcess()) return
        diagnosticScope.launch {
            DiagnosticEvents.setEnabled(runCatching { VpnEnginePreferences(secureStore).isDiagnosticsEnabled() }.getOrDefault(false))
        }
    }
    private fun isKeeperProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) getProcessName()
            else runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault("")
        return name.endsWith(":keeper")
    }
    internal val secureStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { EncryptedPrefsStore(this) }
    internal val quotaEstimates by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { QuotaEstimateStore(secureStore) }
    val routeMeasurementContext by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { RouteMeasurementContext(this) }

    val accountRepository: AccountRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AccountRepository(secureStore)
    }

    internal val directSender by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DirectSender(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    // It lives here, because an update goes on when the screen that started it is closed.
    internal val codespaceUpdater by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val versions = GitHubNetwork.createProjectVersionsApi(
            SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
        val stopper = GitHubNetwork.createStopApiService(false,
            SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
        CodespaceUpdater(
            api = versions,
            newestVersion = NewestVersion(versions, BuildConfig.PROJECT_RELEASE_REPOSITORY, BuildConfig.PROJECT_SOURCE_REVISION),
            coordinator = GitHubCodespaceCoordinator(GitHubNetwork.createApiService(false,
                SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)),
            remote = CodespaceRemoteProcess(File(applicationInfo.nativeLibraryDir, "libg2ray_remote.so"), cacheDir),
            stop = { name, token ->
                stopper.stopCodespace(name, "Bearer ${token.trim()}").let { it.errorBody()?.close(); it.isSuccessful }
            },
            script = { assets.open("codespace-update.sh").bufferedReader().use { it.readText() } },
            inUse = ::codespacesInUse,
            store = secureStore,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }

    private fun codespacesInUse(): Set<String> {
        val state = VpnStateRepository.state.value
        if (state.tunnelState in setOf(TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error)) return emptySet()
        val standby = runCatching { VpnEnginePreferences(secureStore).getStandbyAccountId() }.getOrNull()
        val accounts = setOf(state.activeAccountId, accountRepository.activeSelection.value.accountId, standby)
        return accountRepository.accounts.value.filter { it.id in accounts }.mapNotNullTo(hashSetOf()) { it.codespaceName }
    }
}
