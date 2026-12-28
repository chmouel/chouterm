package com.chmouel.chouterm

import android.content.ClipboardManager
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
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

internal val hostColors = listOf(Color(0xff70debd), Color(0xff82bfff), Color(0xffefb565),
    Color(0xffe699bc), Color(0xffbcafff))

@Composable
internal fun HostPicker(model: TerminalModel, library: Library, dismiss: () -> Unit, settings: () -> Unit) {
    var editing by remember { mutableStateOf<Profile?>(null) }
    var removing by remember { mutableStateOf<Profile?>(null) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var keys by remember { mutableStateOf(false) }
    if (keys) {
        KeyList(model, library) { keys = false }
        return
    }
    val edit = editing
    if (edit != null) {
        val existing = library.hosts.contains(edit)
        HostForm(edit, library, model::addKey, existing, saving, { if (!saving) editing = null }, { removing = edit }) { host, password ->
            if (saving) return@HostForm
            saving = true
            scope.launch {
                val saved = model.save(host, password)
                saving = false
                if (saved == null) return@launch
                if (existing) model.tabs.value.filter { it.host.id == host.id }.forEach(model::close)
                model.open(saved)
                dismiss()
            }
        }
        removing?.let { host ->
            Confirm("Remove ${host.name}?", "This closes its shells. Shared SSH keys stay in the vault.",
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
            val sessions by model.tabs.collectAsState()
            val selected by model.selected.collectAsState()
            if (selected?.host?.core == true) {
                sessions.lastOrNull { !it.host.core }?.let { shell ->
                    TextButton(onClick = { model.select(shell); dismiss() }) { Text("Back to SSH shells") }
                }
            }
            TextButton(onClick = { keys = true }) { Text("SSH keys") }
            if (library.hosts.isEmpty()) Text("Save a host to open your first SSH shell.")
            library.hosts.forEach { host ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(hostColors[host.color], CircleShape))
                    Column(Modifier.weight(1f).clickable { model.open(host); dismiss() }.padding(12.dp)) {
                        Text(if (host.core) "${host.name} · Herdr" else host.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
private fun HostForm(host: Profile, library: Library, addKey: (VaultKey) -> Unit, existing: Boolean, saving: Boolean, cancel: () -> Unit, remove: () -> Unit,
    save: (Profile, String) -> Unit) {
    var name by remember { mutableStateOf(host.name) }
    var address by remember { mutableStateOf(host.address) }
    var port by remember { mutableStateOf(host.port.toString()) }
    var user by remember { mutableStateOf(host.user) }
    var color by remember { mutableIntStateOf(host.color) }
    var core by remember { mutableStateOf(host.core) }
    var useKey by remember { mutableStateOf(host.keyId.isNotEmpty()) }
    var keyId by remember { mutableStateOf(host.keyId) }
    var password by remember(useKey) { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    if (importing) {
        ImportKey(library, { importing = false }) {
            addKey(it)
            keyId = it.id
            importing = false
        }
        return
    }
    val same = existing && host.address == address.trim() && host.user == user.trim() && port.toIntOrNull() == host.port
    val valid = address.isNotBlank() && address.trim().none { it.isWhitespace() || it.isISOControl() ||
        it.category == CharCategory.FORMAT || it in "/@" } && user.isNotBlank() &&
        (port.toIntOrNull() ?: 0) in 1..65535 && if (useKey) library.keys.any { it.id == keyId }
        else (same && host.keyId.isEmpty()) || password.isNotEmpty()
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
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Herdr Core", Modifier.weight(1f))
                    Switch(core, { core = it })
                }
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
                    FilterChip(!useKey, { useKey = false }, { Text("Password") })
                    FilterChip(useKey, { useKey = true }, { Text("Private key") })
                }
                if (useKey) {
                    library.keys.forEach { key ->
                        Row(Modifier.fillMaxWidth().clickable { keyId = key.id },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = key.id == keyId, onClick = { keyId = key.id })
                            Text(key.name)
                        }
                    }
                    TextButton(onClick = { importing = true }) { Text("Import SSH key") }
                } else {
                    Field("Password", password, type = KeyboardType.Password, reveal = true) { password = it }
                    if (same && host.keyId.isEmpty()) Text("Leave blank to keep saved credentials.",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (existing) Text("Saving closes this host’s open shells.", style = MaterialTheme.typography.bodySmall)
                Button(enabled = valid && !saving, modifier = Modifier.fillMaxWidth(), onClick = {
                    save(host.copy(name = name.trim().ifEmpty { address.trim() }, address = address.trim(),
                        port = port.toInt(), user = user.trim(), color = color,
                        core = core, focus = if (same && core) host.focus else "",
                        keyId = if (useKey) keyId else ""), password)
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
private fun KeyList(model: TerminalModel, library: Library, dismiss: () -> Unit) {
    var importing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<VaultKey?>(null) }
    if (importing) {
        ImportKey(library, { importing = false }) {
            model.addKey(it)
            importing = false
        }
        return
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("SSH keys") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Use one key across hosts. New connections require biometrics.")
            library.keys.forEach { key ->
                val count = library.hosts.count { it.keyId == key.id }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(key.name, Modifier.weight(1f))
                    if (count == 0) TextButton(onClick = { removing = key }) { Text("Remove") }
                    else Text(if (count == 1) "1 host" else "$count hosts")
                }
            }
        }
    }, confirmButton = { Button(onClick = { importing = true }) { Text("Import SSH key") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Done") } })
    removing?.let { key ->
        Confirm("Remove ${key.name}?", "This permanently deletes the saved key and passphrase.",
            "Remove", { removing = null }) {
            model.deleteKey(key)
            removing = null
        }
    }
}

@Composable
private fun ImportKey(library: Library, dismiss: () -> Unit, save: (VaultKey) -> Unit) {
    var name by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var key by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun acceptKey(text: String?) {
        val normalized = text?.let(::normalizePrivateKey)
        if (normalized == null) {
            error = "Expected a complete private key with BEGIN and END lines (up to 64 KiB)."
            return
        }
        key = normalized
        error = null
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val content = try {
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
                        text.toString()
                    }
                }
            } catch (_: Exception) { null }
            acceptKey(content)
        }
    }
    val duplicate = library.keys.any { it.name.equals(name.trim(), ignoreCase = true) }
    val normalized = remember(key) { normalizePrivateKey(key) }
    var visible by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().imePadding().widthIn(max = 600.dp).fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Import SSH key", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = dismiss) { Text("Cancel") }
                }
                HorizontalDivider()
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Field("Key name", name) { name = it }
                    if (duplicate) Text("Choose a different name.", color = MaterialTheme.colorScheme.error)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(onClick = {
                            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                            acceptKey(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString())
                            visible = false
                        }) { Text("Paste key") }
                        TextButton(onClick = {
                            visible = false
                            picker.launch(arrayOf("*/*"))
                        }) { Text("Choose file") }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide key" else "Show key") }
                    }
                    OutlinedTextField(key, { key = it; error = null }, Modifier.fillMaxWidth(),
                        label = { Text("Private key") },
                        placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_regular)) }),
                        minLines = 10, maxLines = 12,
                        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                    Field("Passphrase (optional)", passphrase, type = KeyboardType.Password, reveal = true) { passphrase = it }
                    Text("Keep a backup. Changing enrolled biometrics can invalidate saved keys.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                error?.let { Text(it, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
                Button(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).height(48.dp),
                    enabled = !saving && !duplicate && name.isNotBlank() && normalized != null, onClick = {
                        visible = false
                        saving = true
                        scope.launch {
                            try {
                                save(KeyVault.importKey(context, name.trim(), passphrase, requireNotNull(normalized)))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = (e as? VaultError)?.message ?: "Could not protect this SSH key (${e.javaClass.simpleName})."
                            } finally { saving = false }
                        }
                    }) { Text("Save key") }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, modifier: Modifier = Modifier,
    type: KeyboardType = KeyboardType.Ascii, reveal: Boolean = false, change: (String) -> Unit) {
    var visible by remember(label) { mutableStateOf(false) }
    OutlinedTextField(value, change, modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true,
        trailingIcon = if (reveal) {
            { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } }
        } else null,
        visualTransformation = if (type == KeyboardType.Password && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false))
}

@Composable
internal fun Settings(initial: Appearance, save: (Appearance) -> Unit, model: TerminalModel, library: Library, dismiss: () -> Unit) {
    var style by remember { mutableStateOf(initial) }
    var page by remember { mutableStateOf("") }
    if (page == "keyboard") {
        KeyboardEditor(library.keyboard, model::keyboard) { page = "" }
        return
    }
    if (page == "snippets") {
        Snippets(library.snippets, model::snippets, null) { page = "" }
        return
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Terminal settings") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row {
                TextButton(onClick = { page = "keyboard" }) { Text("Keyboard") }
                TextButton(onClick = { page = "snippets" }) { Text("Snippets") }
            }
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
