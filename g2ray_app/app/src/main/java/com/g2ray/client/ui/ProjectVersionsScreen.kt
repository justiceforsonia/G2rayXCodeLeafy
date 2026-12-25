package com.g2ray.client.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.g2ray.client.BuildConfig
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.TunnelState
import com.g2ray.client.model.VpnStateRepository
import com.g2ray.client.network.MobileUpdateResult
import com.g2ray.client.network.MobileVersionResult
import com.g2ray.client.network.MobileVersionStatus
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProjectVersionsScreen(vm: G2RayViewModel, accountId: String, onBack: () -> Unit) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val keys by vm.apiKeys.collectAsStateWithLifecycle()
    val connection by VpnStateRepository.state.collectAsStateWithLifecycle()
    val account = accounts.firstOrNull { it.id == accountId }
    val githubKeys = keys.filter { it.kind == ApiKeyKind.GITHUB_TOKEN && it.enabled }
    fun accountKey(id: String?) = githubKeys.filter { it.accountId == id }
        .minWithOrNull(compareBy({ it.priority }, { it.createdAt }))
    val key = accountKey(accountId)
    val codespace = account?.codespaceName
    val sourceChoices = com.g2ray.client.model.G2RayAccount.newestFirst(accounts).filter { it.id != accountId && accountKey(it.id) != null }
    var publisherAccountId by rememberSaveable(accountId) { mutableStateOf<String?>(null) }
    val selectedPublisher = sourceChoices.firstOrNull { it.id == publisherAccountId }
    val publisherKey = accountKey(selectedPublisher?.id)
    var choosingPublisher by remember { mutableStateOf(false) }
    var result by remember(accountId, codespace, key?.id, key?.updatedAt, publisherKey?.id, publisherKey?.updatedAt) {
        mutableStateOf<MobileVersionResult?>(null)
    }
    var refresh by remember { mutableIntStateOf(0) }
    var checking by remember { mutableStateOf(true) }
    var submitting by remember { mutableStateOf(false) }
    var submission by remember(accountId, codespace, key?.id, key?.updatedAt) { mutableStateOf<MobileUpdateResult?>(null) }
    var confirmation by remember(accountId, codespace, key?.id, key?.updatedAt) { mutableStateOf<MobileVersionStatus?>(null) }
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current

    LaunchedEffect(accountId, codespace, key?.id, key?.updatedAt, publisherKey?.id, publisherKey?.updatedAt, refresh) {
        checking = true
        result = vm.checkProjectVersions(accountId, selectedPublisher?.id)
        checking = false
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Versions") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = { refresh++ }, enabled = !checking && !submitting) {
                    Icon(Icons.Default.Refresh, contentDescription = "Check versions")
                }
            }
        )
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(account?.displayName ?: "Saved Codespace", style = MaterialTheme.typography.titleLarge)
            if (connection.activeAccountId == accountId && connection.tunnelState == TunnelState.Connected &&
                connection.tunnelVerified
            ) Text("Connected via this account", color = MaterialTheme.colorScheme.primary)
            RevisionRow("Android app ${BuildConfig.VERSION_NAME}", BuildConfig.PROJECT_SOURCE_REVISION.ifBlank { null })
            if (checking || submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
            HorizontalDivider()
            when (val current = result) {
                null -> Text("Checking GitHub...")
                is MobileVersionResult.Unavailable -> Text(current.message, color = MaterialTheme.colorScheme.error)
                is MobileVersionResult.Checked -> {
                    val checked = current.status
                    RevisionRow("GitHub: ${checked.repo.fullName}", checked.repositoryHead)
                    RevisionRow("Published source: ${checked.publisher.fullName}", checked.reviewedHead)
                    Text(apkRevisionLabel(BuildConfig.PROJECT_SOURCE_REVISION, checked.reviewedHead),
                        style = MaterialTheme.typography.bodySmall)
                    val repoLabel = when (checked.reviewedHead) {
                        null -> "Published source not readable by this account"
                        checked.repositoryHead -> "Repository matches published source"
                        else -> "Repository and published source differ"
                    }
                    Text(repoLabel, style = MaterialTheme.typography.bodyMedium)
                    if (!checked.repo.matches(checked.publisher) && sourceChoices.isNotEmpty()) {
                        Box {
                            OutlinedButton(
                                onClick = { choosingPublisher = true },
                                enabled = !checking && !submitting
                            ) { Text("Source access: ${selectedPublisher?.displayName ?: "This account"}") }
                            DropdownMenu(expanded = choosingPublisher, onDismissRequest = { choosingPublisher = false }) {
                                DropdownMenuItem(text = { Text("This account") }, onClick = {
                                    choosingPublisher = false
                                    publisherAccountId = null
                                })
                                sourceChoices.forEach { source ->
                                    DropdownMenuItem(text = { Text(source.displayName) }, onClick = {
                                        choosingPublisher = false
                                        publisherAccountId = source.id
                                    })
                                }
                            }
                        }
                    }
                    Text("Codespace checkout", style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { Text(checked.codespace, style = MaterialTheme.typography.bodyMedium) }
                    Text(checkoutLabel(checked), style = MaterialTheme.typography.bodyMedium)
                    if (checked.privateMain) {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = checked.canRequestUpdate && !checking && !submitting && submission !is MobileUpdateResult.Accepted,
                            onClick = { confirmation = checked }
                        ) { Text("Update from published source") }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                            runCatching { browser.openUri(checked.repo.workflowUrl) }.onFailure {
                                submission = MobileUpdateResult.Rejected("Could not open GitHub Actions.")
                            }
                        }) { Text("Open GitHub Actions") }
                        if (!checked.workflowReady) Text(
                            "This token could not verify the update workflow.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    } else {
                        Text(
                            "Updates are only enabled for private project repositories",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
            when (val submitted = submission) {
                MobileUpdateResult.Accepted -> Text("GitHub queued the request. Check Actions and refresh to verify completion.")
                is MobileUpdateResult.Rejected -> Text(submitted.message, color = MaterialTheme.colorScheme.error)
                null -> Unit
            }
        }
    }

    confirmation?.let { checked ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text("Update ${checked.repo.owner}?") },
            text = {
                Text("Sync the reviewed commit ${checked.reviewedHead?.take(12)} to GitHub. Enrolled Codespaces pull it without restarting Xray or replacing saved configs.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    submitting = true
                    scope.launch {
                        try {
                            submission = vm.requestProjectUpdate(accountId, selectedPublisher?.id, checked)
                        } finally {
                            submitting = false
                        }
                    }
                }) { Text("Confirm update") }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun RevisionRow(label: String, revision: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        SelectionContainer {
            Text(revision ?: "Unknown", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

internal fun apkRevisionLabel(installed: String, published: String?): String = when {
    installed.isBlank() || published == null -> "Android source comparison unavailable."
    installed.endsWith("-local") -> "Android app contains local source changes."
    installed == published -> "Android app was built from the published source."
    else -> "Android app was built from a different commit. Not every project update changes the APK."
}

internal fun checkoutLabel(status: MobileVersionStatus): String {
    val workspace = status.checkout
    if (status.codespaceState?.lowercase() !in setOf("available", "running")) {
        return "GitHub state: ${status.codespaceState ?: "unknown"}. Live checkout not verified."
    }
    if (workspace?.ref != null && workspace.ref != "main") return "GitHub did not report a main checkout."
    if (workspace?.has_uncommitted_changes == true || workspace?.has_unpushed_changes == true ||
        (workspace?.ahead ?: 0) > 0
    ) return "Local changes or unpushed commits; automatic pull blocked."
    status.checkoutConfirmedAt?.let {
        return "Codespace confirmed ${status.repositoryHead.take(12)} at $it."
    }
    if (workspace?.behind != null && workspace.behind > 0) {
        return "GitHub reports the checkout is ${workspace.behind} commit(s) behind its repository."
    }
    return "Checkout version not confirmed. GitHub's ahead/behind count may be stale."
}
