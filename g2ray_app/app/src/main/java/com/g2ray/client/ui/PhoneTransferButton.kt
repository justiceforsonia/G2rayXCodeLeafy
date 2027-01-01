package com.g2ray.client.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Phonelink
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.g2ray.client.data.DirectTransfer
import com.g2ray.client.data.PhoneTransfer
import com.g2ray.client.data.PortableSetup
import com.g2ray.client.data.counted
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.model.G2RayAccount
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SendSetupButton(vm: G2RayViewModel) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) {
        Icon(Icons.Default.Phonelink, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("Send to another G2Ray")
    }
    if (open) SendDialog(vm) { open = false }
}

@Composable
internal fun ReceiveSetupButton(vm: G2RayViewModel) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) {
        Icon(Icons.Default.Download, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("Receive from another G2Ray")
    }
    if (open) ReceiveDialog(vm) { open = false }
}

// The dialogs show credentials: no screenshots, saveable state or clipboard.
private val secureDialog = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)

@Composable
private fun SendDialog(vm: G2RayViewModel, close: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val offer by vm.transferOffer.collectAsStateWithLifecycle()
    var step by remember { mutableStateOf(SendStep.Ask) }
    var chosen by remember { mutableStateOf<List<String>>(emptyList()) }
    val forSomebodyElse = chosen.isNotEmpty()
    var opened by remember { mutableStateOf(false) }
    var fileCode by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failed = "The setup could not be read. Check the saved configs."
    LaunchedEffect(step) {
        if (step != SendStep.Send) return@LaunchedEffect
        try { vm.openTransfer(chosen.takeIf { forSomebodyElse }); opened = true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = failed }
    }
    val save = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                fileCode = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    val setup = vm.transferSetup(chosen.takeIf { forSomebodyElse })
                    requireNotNull(resolver.openOutputStream(uri, "wt")).use { PhoneTransfer.write(setup, it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Backup failed. Check saved profiles and storage, then save a new file."
            } finally {
                busy = false
            }
        }
    }
    fun finish() {
        vm.closeTransfer()
        close()
    }
    AlertDialog(
        properties = secureDialog,
        onDismissRequest = { if (!busy && fileCode.isEmpty()) finish() },
        title = { Text(when {
            fileCode.isNotEmpty() -> "File code"
            step == SendStep.Ask -> "Who is it for?"
            step == SendStep.Choose -> "Codespaces to share"
            forSomebodyElse -> "Send ${counted(chosen.size, "Codespace")}"
            else -> "Send everything"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val current = offer
                when {
                    step == SendStep.Ask -> {
                        Button(onClick = { step = SendStep.Send }, modifier = Modifier.fillMaxWidth()) { Text("For me: everything") }
                        Text("All accounts, configs, GitHub tokens, pairings and settings.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { step = SendStep.Choose }, modifier = Modifier.fillMaxWidth()) {
                            Text("For somebody else")
                        }
                        Text("Only the Codespaces you choose. Your other accounts and your settings stay here.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    step == SendStep.Choose -> ChooseCodespaces(vm, chosen) { chosen = it }
                    fileCode.isNotEmpty() -> {
                        Text("File saved. In the other G2Ray tap Receive, open the file and scan or type this code. It disappears when you close.")
                        QrImage(fileCode)
                        Text(fileCode.split("-").chunked(4).joinToString("\n") { it.joinToString("-") },
                            fontFamily = FontFamily.Monospace, modifier = Modifier.align(Alignment.CenterHorizontally))
                    }
                    current != null -> {
                        Text("On this phone, for example in the work profile: open the other G2Ray, tap Receive and type")
                        Text("${current.code.take(3)} ${current.code.drop(3)}", style = MaterialTheme.typography.displaySmall,
                            fontFamily = FontFamily.Monospace, modifier = Modifier.align(Alignment.CenterHorizontally))
                        if (current.link != null) {
                            Text("On another phone in the same Wi-Fi or hotspot: tap Receive and scan")
                            QrImage(current.link)
                        } else Text("To send to another phone, connect both to the same Wi-Fi or hotspot first.",
                            style = MaterialTheme.typography.bodySmall)
                        Text(if (current.sent > 0) "Sent." else "Waiting for the other G2Ray...",
                            color = MaterialTheme.colorScheme.primary)
                        Text(if (forSomebodyElse) "Sends only the chosen Codespaces with their configs and GitHub tokens."
                            else "Sends all accounts, configs, GitHub tokens, pairings and settings.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    opened -> Text("Closed. Open it again to send.")
                }
                if (busy || (step == SendStep.Send && !opened && error == null)) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = {
            if (step != SendStep.Send) TextButton(onClick = ::finish) { Text("Cancel") }
            else if (fileCode.isEmpty()) TextButton(enabled = !busy, onClick = {
                error = null
                try { save.launch("G2Ray-${System.currentTimeMillis()}.g2raybackup") }
                catch (_: Exception) { error = "File picker unavailable." }
            }) { Text("Save as file") }
        },
        confirmButton = {
            when (step) {
                SendStep.Ask -> Unit
                SendStep.Choose -> Button(enabled = forSomebodyElse, onClick = { step = SendStep.Send }) { Text("Continue") }
                SendStep.Send -> Button(enabled = !busy, onClick = ::finish) { Text("Done") }
            }
        }
    )
}

private enum class SendStep { Ask, Choose, Send }

@Composable
private fun ChooseCodespaces(vm: G2RayViewModel, chosen: List<String>, onChange: (List<String>) -> Unit) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val keys by vm.apiKeys.collectAsStateWithLifecycle()
    val selection by vm.activeSelection.collectAsStateWithLifecycle()
    val standby by vm.standbyAccountId.collectAsStateWithLifecycle()
    Text("Best take two that you do not use yourself: each has its own free hours, and nobody interrupts the other. " +
        "The first one you tick becomes the main server there, the second its standby.")
    Text("The other person also gets the GitHub tokens of these accounts and can do with them whatever the tokens allow.",
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    G2RayAccount.newestFirst(accounts).filter { account -> profiles.any { it.accountId == account.id } }.forEach { account ->
        val place = chosen.indexOf(account.id)
        Row(
            Modifier.fillMaxWidth().toggleable(value = place >= 0, role = Role.Checkbox) { on ->
                onChange(if (on) chosen + account.id else chosen - account.id)
            }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = place >= 0, onCheckedChange = null)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(account.displayName)
                listOfNotNull(
                    when (place) { 0 -> "Main server there"; 1 -> "Standby there"; else -> null },
                    "You use it now".takeIf { account.id == selection.accountId },
                    "Your standby".takeIf { account.id == standby },
                    "No GitHub token: works only while it is running"
                        .takeIf { keys.none { it.accountId == account.id && it.enabled && it.kind == ApiKeyKind.GITHUB_TOKEN } }
                ).takeIf { it.isNotEmpty() }?.let {
                    Text(it.joinToString(". "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.QrImage(text: String) {
    val qr = remember(text) { encodeConfigQr(text, 384).asImageBitmap() }
    Image(qr, contentDescription = "Transfer QR", modifier = Modifier.align(Alignment.CenterHorizontally).size(188.dp))
}

@Composable
private fun ReceiveDialog(vm: G2RayViewModel, close: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<PortableSetup?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun load(read: suspend () -> PortableSetup) {
        busy = true
        error = null
        scope.launch {
            try {
                preview = withContext(Dispatchers.IO) { read() }
                code = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: DirectTransfer.WrongCode) {
                code = ""
                error = "Wrong code. Type the code that the other G2Ray shows now."
            } catch (_: DirectTransfer.NothingFound) {
                error = "No sending G2Ray found. Open Settings > Send in the other one and keep it open. " +
                    "Android 17 can block this between profiles; use a file then."
            } catch (_: Exception) {
                error = "Could not read it. Check the code and the file. Nothing was changed."
            } finally {
                busy = false
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            file = uri
            code = ""
            error = null
        }
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { scanned ->
        scanned.contents?.let {
            when {
                file == null && DirectTransfer.parseLink(it) != null -> load { vm.receiveTransfer(it) }
                file != null && it.length in 32..64 && it.matches(Regex("[A-Za-z2-9-]+")) -> code = it
                else -> error = "Not a transfer code."
            }
        }
    }
    fun openScanner() {
        try {
            scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the code of the other G2Ray").setBeepEnabled(false).setOrientationLocked(false))
        } catch (_: Exception) { error = "Scanner unavailable. Type the code." }
    }
    fun openFile(uri: Uri, key: String) = load {
        require(uri.scheme == "content")
        requireNotNull(resolver.openInputStream(uri)).use { PhoneTransfer.read(it, key) }
    }

    val setup = preview
    AlertDialog(
        properties = secureDialog,
        onDismissRequest = { if (!busy) close() },
        title = { Text(when {
            result != null -> "Received"
            setup != null -> "Add everything?"
            else -> "Receive from another G2Ray"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    result != null -> Text(result.orEmpty())
                    setup != null -> {
                        Text("${counted(setup.accounts.size, "Codespace")}, ${counted(setup.profiles.size, "config")}, " +
                            "${counted(setup.keys.size, "saved token")}.")
                        Text(if (vm.accounts.value.isEmpty()) "This G2Ray becomes a copy, including the settings."
                            else "New ones are added. What is already saved here stays, and so do this app's settings.")
                    }
                    file != null -> {
                        Text("File selected. Type or scan its code.")
                        OutlinedTextField(value = code, onValueChange = { if (it.length <= 64) code = it },
                            enabled = !busy, singleLine = true, label = { Text("File code") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = { IconButton(enabled = !busy, onClick = ::openScanner) {
                                Icon(Icons.Default.QrCodeScanner, "Scan file code")
                            } })
                    }
                    else -> {
                        Text("In the other G2Ray open Settings and tap Send. On this phone, for example from the main to the work profile, type the 6 digits it shows:")
                        OutlinedTextField(value = code, enabled = !busy, singleLine = true, label = { Text("6 digits") },
                            onValueChange = { typed ->
                                val digits = typed.filter(Char::isDigit).take(6)
                                // Every wrong code counts, so the same one must not be sent twice.
                                if (digits != code) {
                                    code = digits
                                    if (digits.length == 6) load { vm.receiveTransfer(digits) }
                                }
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedButton(enabled = !busy, onClick = ::openScanner) {
                            Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Scan from another phone")
                        }
                        TextButton(enabled = !busy, onClick = {
                            try { pick.launch(arrayOf("*/*")) } catch (_: Exception) { error = "File picker unavailable." }
                        }) { Text("Open a backup file") }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { if (result == null) TextButton(enabled = !busy, onClick = close) { Text("Cancel") } },
        confirmButton = {
            val selected = file
            when {
                result != null -> Button(onClick = close) { Text("Done") }
                setup != null -> Button(enabled = !busy, onClick = {
                    busy = true
                    error = null
                    vm.restorePhoneSetup(setup) { outcome ->
                        busy = false
                        outcome.onSuccess {
                            result = it.summary
                        }.onFailure { error = "Nothing was changed. Disconnect the VPN in this app and try again." }
                    }
                }) { Text("Add everything") }
                selected != null -> Button(enabled = code.isNotBlank() && !busy, onClick = { openFile(selected, code) }) { Text("Open") }
            }
        }
    )
}
