package com.g2ray.client.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.g2ray.client.BuildConfig
import com.g2ray.client.model.G2RayAccount
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.update.UpdateStep

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodespaceUpdatesScreen(vm: G2RayViewModel, onBack: () -> Unit) {
    val run by vm.codespaceUpdater.state.collectAsStateWithLifecycle()
    val accounts by vm.newestAccounts.collectAsStateWithLifecycle()
    val keys by vm.apiKeys.collectAsStateWithLifecycle()
    val vpn by VpnStateRepository.state.collectAsStateWithLifecycle()
    val ready = remember(accounts, keys) { vm.updateTargets().mapTo(hashSetOf()) { it.accountId } }
    Scaffold(topBar = { TopAppBar(title = { Text("Update Codespaces") }, navigationIcon = {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
    }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Brings every saved Codespace and its GitHub repository to the newest version. " +
                "Stopped ones are started for it and stopped again. Your configs keep working.")
            Text("One Codespace takes about 7 minutes and uses a little of its free time. Three are updated at once. You can leave the app meanwhile.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!vpn.tunnelVerified || vpn.tunnelState != TunnelState.Connected) Text(
                "The VPN is off. GitHub would see all these accounts together at this phone's own address. Connect first; " +
                    "the Codespace you connect through is then only checked.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !run.running && ready.isNotEmpty(), onClick = { vm.updateCodespaces() }) {
                    Text(if (run.running) "Updating ${run.finished} of ${run.accounts.size}" else "Update all (${ready.size})")
                }
                if (run.running) OutlinedButton(onClick = vm.codespaceUpdater::cancel) { Text("Cancel") }
            }
            if (run.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            run.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            run.version?.let { version ->
                Text("Newest version: ${version.short} from ${version.repository}" +
                    if (BuildConfig.PROJECT_SOURCE_REVISION.startsWith(version.commit)) ", the same as this app."
                    else ". This app was built from ${BuildConfig.PROJECT_SOURCE_REVISION.take(7).ifEmpty { "an unknown version" }}.",
                    style = MaterialTheme.typography.bodySmall)
            }
            accounts.forEach { account ->
                HorizontalDivider()
                AccountRow(vm, account, account.id in ready)
            }
        }
    }
}

@Composable
private fun AccountRow(vm: G2RayViewModel, account: G2RayAccount, ready: Boolean) {
    val run by vm.codespaceUpdater.state.collectAsStateWithLifecycle()
    val status = run.accounts[account.id]
    val known = remember(account.codespaceName, status?.step) {
        account.codespaceName?.let(vm.codespaceUpdater::verifiedVersion)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(account.displayName, fontWeight = FontWeight.Bold)
            Text(
                when {
                    status != null -> status.message
                    !ready -> "Needs a Codespace name and a GitHub token."
                    known != null -> "Last seen on version ${known.take(7)}."
                    else -> "Not checked yet."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (status?.step == UpdateStep.Failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (status?.step == UpdateStep.Working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else TextButton(enabled = ready && !run.running, onClick = { vm.updateCodespaces(account.id) }) { Text("Update") }
    }
}
