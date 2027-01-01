package com.g2ray.client

import android.app.Application
import android.content.Intent
import android.os.Build
import com.g2ray.client.data.AccountRepository
import com.g2ray.client.data.DirectSender
import com.g2ray.client.data.EncryptedPrefsStore
import com.g2ray.client.data.QuotaEstimateStore
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.network.GitHubCodespaceCoordinator
import com.g2ray.client.network.GitHubCodespaceStopApiService
import com.g2ray.client.network.GitHubNetwork
import com.g2ray.client.network.RouteMeasurementContext
import com.g2ray.client.update.CodespaceRemoteProcess
import com.g2ray.client.update.CodespaceUpdater
import com.g2ray.client.update.NewestVersion
import com.g2ray.client.vpn.ExitManager
import com.g2ray.client.vpn.ExitTarget
import com.g2ray.client.vpn.G2RayVpnService
import com.g2ray.client.vpn.MetaAiCheck
import com.g2ray.client.vpn.SocketProtector
import com.g2ray.client.vpn.DiagnosticEvents
import com.g2ray.client.vpn.VpnEnginePreferences
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class G2RayApplication : Application() {
    private val diagnosticScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override fun onCreate() {
        super.onCreate()
        // ":keeper" only holds the VPN interface and ":probe" opens one page. Saved data has one reader and writer.
        if (isHelperProcess()) return
        diagnosticScope.launch {
            DiagnosticEvents.setEnabled(runCatching { VpnEnginePreferences(secureStore).isDiagnosticsEnabled() }.getOrDefault(false))
        }
    }
    private fun isHelperProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) getProcessName()
            else runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault("")
        return ':' in name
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

    private val stopper by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GitHubNetwork.createStopApiService(false, SocketProtector::protectControlPlane, SocketProtector::lookupControlPlane)
    }

    private suspend fun stopCodespace(api: GitHubCodespaceStopApiService, name: String, token: String): Boolean =
        api.stopCodespace(name, "Bearer ${token.trim()}").let { it.errorBody()?.close(); it.isSuccessful }

    private fun codespaceRemote() =
        CodespaceRemoteProcess(File(applicationInfo.nativeLibraryDir, "libg2ray_remote.so"), cacheDir)

    // Like an update, a change of the exit address goes on when its screen is closed.
    internal val exitManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ExitManager(
            preferences = VpnEnginePreferences(secureStore),
            target = {
                val id = VpnStateRepository.state.value.activeAccountId ?: accountRepository.activeSelection.value.accountId
                val name = accountRepository.accounts.value.firstOrNull { it.id == id }?.codespaceName?.takeIf(String::isNotBlank)
                val token = id?.let { accountRepository.enabledApiKey(it, ApiKeyKind.GITHUB_TOKEN) }
                    ?.encryptedValue?.takeIf(String::isNotBlank)
                if (name != null && token != null) ExitTarget(name, token) else null
            },
            remote = codespaceRemote(),
            stopServer = { name, token -> stopCodespace(stopper, name, token) },
            readAddress = { ExitManager.readAddress(this) },
            askMetaAi = {
                MetaAiCheck.askTwice { limit -> MetaAiCheck.run(this, VpnStateRepository.state.map { it.tunnelState }, limit) }
            },
            connected = VpnStateRepository.state.map { it.tunnelVerified && it.tunnelState == TunnelState.Connected }
                .distinctUntilChanged(),
            reconnect = {
                val running = VpnStateRepository.state.value.tunnelState !in
                    setOf(TunnelState.Disabled, TunnelState.Disconnected, TunnelState.Error, TunnelState.Stopping)
                if (running) startService(Intent(this, G2RayVpnService::class.java).setAction(G2RayVpnService.ACTION_APPLY_EXIT))
                running
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }

    // It lives here, because an update goes on when the screen that started it is closed.
    // Unlike a request that brings a dead tunnel back, its requests do not go past the VPN: they are about every
    // account, and GitHub must not see all of them together at the phone's own address.
    internal val codespaceUpdater by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val versions = GitHubNetwork.createProjectVersionsApi()
        val stopper = GitHubNetwork.createStopApiService(false)
        CodespaceUpdater(
            api = versions,
            newestVersion = NewestVersion(versions, BuildConfig.PROJECT_RELEASE_REPOSITORY, BuildConfig.PROJECT_SOURCE_REVISION),
            coordinator = GitHubCodespaceCoordinator(GitHubNetwork.createApiService(false)),
            remote = codespaceRemote(),
            stop = { name, token -> stopCodespace(stopper, name, token) },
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
