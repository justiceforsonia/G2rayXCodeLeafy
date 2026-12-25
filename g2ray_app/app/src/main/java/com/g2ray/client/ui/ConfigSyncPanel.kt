package com.g2ray.client.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

@Composable
internal fun ConfigSyncPanel(vm: G2RayViewModel, id: String, label: String? = null, offerPairing: Boolean = false) {
    val sync = vm.configSync
    val paired by vm.repository.pairedIds.collectAsStateWithLifecycle()
    val states by sync.results.collectAsStateWithLifecycle()
    val result = states[id]
    val binding = if (id in paired) vm.repository.pairing(id) else null
    if (binding == null && result == null && !offerPairing) return
    val plan = result?.plan
    if (label != null && result == null) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label != null) Text(label, style = MaterialTheme.typography.labelLarge)
        result?.let {
            Text(it.message, style = MaterialTheme.typography.bodyMedium,
                color = if (it.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
        if (plan != null) {
            var auto by remember(plan) { mutableStateOf(plan.previous?.automatic ?: true) }
            Text("${plan.pair.space} : ${plan.pair.port}  /  ${plan.ports}")
            var keepRetired by remember(plan) { mutableStateOf(true) }
            if (result.deferredAddition) {
                Text("These changes are applied by themselves after the VPN stops.")
                return@Column
            }
            if (!plan.additive) Text("Only previously synced configs will be updated or retired.")
            if (plan.retire.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = keepRetired, onCheckedChange = { keepRetired = it })
                    Text("Keep retired configs as manual (${plan.retire.size})")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = auto, onCheckedChange = { auto = it })
                Text("Auto-sync new configs on app open")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { sync.apply(id, plan, auto, keepRetired) }) { Text("Apply sync") }
                TextButton(onClick = { sync.clear(id) }) { Text("Cancel") }
            }
        } else if (offerPairing && binding == null && result?.busy != true) {
            val scanner = rememberLauncherForActivityResult(ScanContract()) { scan ->
                scan.contents?.let { sync.fetch(id, it) }
            }
            Button(onClick = { sync.pairNow(id) }) { Text("Get configs now") }
            Text("This normally happens by itself with the GitHub token or one config link.",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the private Codespace pairing QR").setBeepEnabled(false)
                    .setOrientationLocked(false))
            }) {
                Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Pair with a QR instead")
            }
        } else if (binding != null && label == null) {
            val enabled = result?.busy != true
            Text("Paired: ${binding.space} : ${binding.port}", style = MaterialTheme.typography.labelLarge)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Auto-sync new configs on app open", modifier = Modifier.weight(1f))
                Switch(checked = binding.automatic, enabled = enabled, onCheckedChange = { sync.setAutomatic(id, it) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = enabled, onClick = { sync.fetch(id) }) { Text("Sync account") }
                TextButton(enabled = enabled, onClick = { sync.unpair(id) }) { Text("Unpair") }
            }
        }
    }
}
