package com.chmouel.chouterm

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch

internal val hostColors = listOf(Color(0xff70debd), Color(0xff82bfff), Color(0xffefb565),
    Color(0xffe699bc), Color(0xffbcafff))

@Composable
internal fun HostPicker(model: TerminalModel, library: Library, dismiss: () -> Unit, settings: () -> Unit) {
    var editing by remember { mutableStateOf<Profile?>(null) }
    var removing by remember { mutableStateOf<Profile?>(null) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    val edit = editing
    if (edit != null) {
        val existing = library.hosts.contains(edit)
        HostForm(edit, existing, saving, { if (!saving) editing = null }, { removing = edit }) { host, password, key ->
            if (saving) return@HostForm
            saving = true
            scope.launch {
                val saved = model.save(host, password, key)
                saving = false
                if (saved == null) return@launch
                if (existing) model.tabs.value.filter { it.host?.id == host.id }.forEach(model::close)
                model.open(saved)
                dismiss()
            }
        }
        removing?.let { host ->
            Confirm("Remove ${host.name}?", "This closes its shells and removes the saved credentials.",
                "Remove", { removing = null }) {
                model.delete(host)
                removing = null
                editing = null
            }
        }
        return
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("SSH hosts") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (library.hosts.isEmpty()) Text("Save a host to open your first SSH shell.")
            library.hosts.forEach { host ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(hostColors[host.color], CircleShape))
                    Column(Modifier.weight(1f).clickable { model.open(host); dismiss() }.padding(12.dp)) {
                        Text(host.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${host.user}@${host.endpoint}", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { editing = host }) { Text("Edit") }
                }
            }
        }
    }, confirmButton = {
        Button(onClick = { editing = Profile("", "", 22, "", library.hosts.size % hostColors.size) }) {
            Text("Add host")
        }
    }, dismissButton = { TextButton(onClick = settings) { Text("Settings") } })
}

@Composable
private fun HostForm(host: Profile, existing: Boolean, saving: Boolean, cancel: () -> Unit, remove: () -> Unit,
    save: (Profile, String, String) -> Unit) {
    var name by remember { mutableStateOf(host.name) }
    var address by remember { mutableStateOf(host.address) }
    var port by remember { mutableStateOf(host.port.toString()) }
    var user by remember { mutableStateOf(host.user) }
    var color by remember { mutableIntStateOf(host.color) }
    var useKey by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var keyError by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            key = try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openInputStream(uri)).bufferedReader().use { reader ->
                        val text = StringBuilder()
                        val buffer = CharArray(4096)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            require(text.length + count <= 65536)
                            text.append(buffer, 0, count)
                        }
                        text.toString().also { require(it.contains("PRIVATE KEY-----")) }
                    }
                }
            } catch (_: Exception) { "" }
            keyError = key.isEmpty()
        }
    }
    val same = existing && host.address == address.trim() && host.user == user.trim() && port.toIntOrNull() == host.port
    val valid = address.isNotBlank() && address.trim().none { it.isWhitespace() || it.isISOControl() ||
        it.category == CharCategory.FORMAT || it in "/@" } && user.isNotBlank() &&
        (port.toIntOrNull() ?: 0) in 1..65535 && if (useKey) key.isNotBlank() else same || password.isNotEmpty()
    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 480.dp), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (existing) "Edit host" else "New SSH host", style = MaterialTheme.typography.titleLarge)
                Field("Name (optional)", name) { name = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("Hostname or IP", address, Modifier.weight(1f)) { address = it }
                    Field("Port", port, Modifier.width(88.dp), KeyboardType.Number) { port = it.take(5) }
                }
                Field("Username", user) { user = it }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    hostColors.forEachIndexed { index, shade ->
                        Box(Modifier.size(42.dp).clickable { color = index }
                            .semantics { contentDescription = "Host color ${index + 1}" }
                            .padding(4.dp).border(if (index == color) 2.dp else 0.dp,
                                if (index == color) Color.White else Color.Transparent, CircleShape)
                            .padding(5.dp).background(shade, CircleShape))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!useKey, { useKey = false; password = "" }, { Text("Password") })
                    FilterChip(useKey, { useKey = true; password = "" }, { Text("Private key") })
                }
                if (useKey) {
                    TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Choose key file") }
                    if (keyError) Text("Could not read the private key", color = MaterialTheme.colorScheme.error)
                    Field("Paste OpenSSH key", key, type = KeyboardType.Password, lines = 3) {
                        key = it
                        keyError = false
                    }
                }
                Field(if (useKey) "Passphrase (optional)" else "Password", password,
                    type = KeyboardType.Password) { password = it }
                if (existing) Text(if (same) "Leave credentials blank to keep them. Saving closes this host’s open shells." else "Enter new credentials. Saving closes this host’s open shells.",
                    style = MaterialTheme.typography.bodySmall)
                Button(enabled = valid && !saving, modifier = Modifier.fillMaxWidth(), onClick = {
                    save(host.copy(name = name.trim().ifEmpty { address.trim() }, address = address.trim(),
                        port = port.toInt(), user = user.trim(), color = color), password, if (useKey) key.trim() + "\n" else "")
                }) { Text("Save and connect") }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = cancel) { Text("Cancel") }
                    if (existing) TextButton(enabled = !saving, onClick = remove) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, modifier: Modifier = Modifier,
    type: KeyboardType = KeyboardType.Ascii, lines: Int = 1, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = lines == 1, maxLines = lines,
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false))
}

@Composable
internal fun Settings(initial: Appearance, save: (Appearance) -> Unit, dismiss: () -> Unit) {
    var style by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Terminal settings") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Font")
            FilterChip(!style.systemFont, { style = style.copy(systemFont = false) }, { Text("JetBrains Mono Nerd Font") })
            FilterChip(style.systemFont, { style = style.copy(systemFont = true) }, { Text("System monospace") })
            Text("Size  ${style.size}")
            Slider(style.size.toFloat(), { style = style.copy(size = it.toInt()) }, valueRange = 9f..22f, steps = 12)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Light theme", Modifier.weight(1f))
                Switch(style.light, { style = style.copy(light = it) })
            }
            Text("Cursor")
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("Bar", "Block", "Line").forEachIndexed { index, label ->
                    FilterChip(index == style.cursor, { style = style.copy(cursor = index) }, { Text(label) })
                }
            }
            Text("Scrollback lines")
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(1000, 10000, 50000).forEach { lines ->
                    FilterChip(lines == style.history, { style = style.copy(history = lines) }, { Text("${lines / 1000}k") })
                }
            }
        }
    }, confirmButton = { Button(onClick = { save(style); dismiss() }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
