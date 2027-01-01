package com.g2ray.client.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.g2ray.client.G2RayApplication
import com.g2ray.client.vpn.ExitManager
import com.g2ray.client.vpn.ExitRoute

private const val CLOUDFLARE_TERMS = "https://www.cloudflare.com/application/terms/"

private enum class ExitQuestion { SetUpCloudflare, Restart, Find }

@Composable
internal fun ExitAddressCard(connected: Boolean) {
    val manager = (LocalContext.current.applicationContext as? G2RayApplication)?.exitManager ?: return
    val status by manager.state.collectAsStateWithLifecycle()
    var question by rememberSaveable { mutableStateOf<ExitQuestion?>(null) }
    // While the question is open, the VPN can go over to another Codespace.
    var server by rememberSaveable { mutableStateOf<String?>(null) }
    fun ask(about: ExitQuestion) { server = manager.activeServer(); question = about }
    val uris = LocalUriHandler.current
    // Also without a connection: a restored backup can have changed the choice.
    LaunchedEffect(connected) { if (!manager.state.value.busy) manager.refresh() }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Exit address", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                FeatureInfoButton(FeatureHelp.Exit)
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ExitRoute.entries.forEachIndexed { index, route -> SegmentedButton(
                    selected = status.route == route,
                    // Back to the server's own address must work even if Cloudflare broke the connection.
                    enabled = !status.busy && (connected || route == ExitRoute.Codespace),
                    onClick = {
                        if (route == ExitRoute.Cloudflare && manager.needsSetup()) ask(ExitQuestion.SetUpCloudflare)
                        else if (route != status.route) manager.choose(route)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, ExitRoute.entries.size)
                ) { Text(route.label) } }
            }
            Text(status.seen?.takeIf { connected }?.let { "Websites see ${ExitManager.describe(it)}" }
                ?: if (connected) "Websites see: not known yet" else "Connect the VPN to see and change it.",
                style = MaterialTheme.typography.bodyMedium)
            if (status.message.isNotEmpty()) Text(status.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall)
            if (status.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = manager::cancel) { Text("Cancel") }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = manager::checkMetaAi, enabled = connected, modifier = Modifier.weight(1f)) { Text("Check Meta AI") }
                    OutlinedButton(onClick = {
                        if (manager.newAddressRestartsServer()) ask(ExitQuestion.Restart) else manager.newAddress()
                    }, enabled = connected, modifier = Modifier.weight(1f)) { Text("New address") }
                }
                TextButton(onClick = { ask(ExitQuestion.Find) }, enabled = connected) { Text("Find an address Meta AI accepts") }
            }
        }
    }

    question?.let { asked ->
        AlertDialog(
            onDismissRequest = { question = null },
            title = { Text(when (asked) {
                ExitQuestion.SetUpCloudflare -> "Set up Cloudflare on the server?"
                ExitQuestion.Restart -> "Restart the server?"
                ExitQuestion.Find -> "Search for an address?"
            }) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when (asked) {
                    ExitQuestion.SetUpCloudflare -> "The server registers itself with Cloudflare WARP, without your name or address. " +
                        "Cloudflare then sees which websites the server opens. The connection stops for a few seconds. " +
                        "By continuing you accept Cloudflare's terms."
                    ExitQuestion.Restart -> "It then gets a new address. The Internet stops for about two minutes, " +
                        "also for other devices that use this server."
                    ExitQuestion.Find -> "The app opens meta.ai. While Meta refuses the address, it gets a new one, " +
                        "at most ${ExitManager.MAX_CHANGES} times. Without Cloudflare, each change restarts the server and stops the Internet for about two minutes, " +
                        "also for other devices that use this server."
                })
                if (asked == ExitQuestion.SetUpCloudflare) TextButton(onClick = { uris.openUri(CLOUDFLARE_TERMS) }) { Text("Cloudflare's terms") }
            } },
            confirmButton = { TextButton(onClick = {
                question = null
                when (asked) {
                    ExitQuestion.SetUpCloudflare -> manager.choose(ExitRoute.Cloudflare, server)
                    ExitQuestion.Restart -> manager.newAddress(server)
                    ExitQuestion.Find -> manager.findForMetaAi(server)
                }
            }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { question = null }) { Text("Cancel") } }
        )
    }
}
