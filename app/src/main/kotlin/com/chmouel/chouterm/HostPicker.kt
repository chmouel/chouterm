package com.chmouel.chouterm

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val logoPink = Color(0xfff57ac8)
private const val disconnectIcon = "M10 3H3V21H10 M9 12H21 M16 7L21 12L16 17"
private const val reorderIcon = "M3 6H12 M3 12H12 M3 18H12 M15 7L18 4L21 7 M18 4V20 M15 17L18 20L21 17"
internal val hostColors = listOf(Color(0xff70debd), Color(0xff82bfff), Color(0xffefb565),
    Color(0xffe699bc), Color(0xffbcafff), logoPink)

/** Shows the host list as the start screen when [root], otherwise as a window over the terminal. */
@Composable
internal fun HostPicker(model: TerminalModel, library: Library, root: Boolean, dismiss: () -> Unit, settings: () -> Unit) {
    var editing by remember { mutableStateOf<Profile?>(null) }
    var removing by remember { mutableStateOf<Profile?>(null) }
    var forgettingKey by remember { mutableStateOf<Profile?>(null) }
    var saving by remember { mutableStateOf(false) }
    var keys by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val add = { editing = Profile("", "", 22, "", hostColors.indexOf(logoPink)) }
    val list = @Composable {
        HostList(model, library, root, { model.open(it); dismiss() }, { editing = it }, { removing = it }, { forgettingKey = it },
            add, { keys = true }, settings, dismiss)
    }
    if (root) list() else FullScreen(dismiss) { list() }
    if (keys) KeyList(model, library) { keys = false }
    editing?.let { edit ->
        val existing = library.hosts.any { it.id == edit.id }
        HostForm(edit, library, model::addKey, existing, saving, { if (!saving) editing = null }, { removing = edit },
            saveAvatar = { model.avatar(edit.id, it); editing = null }) { host, password ->
            if (saving) return@HostForm
            saving = true
            scope.launch {
                val saved = model.save(host, password)
                saving = false
                if (saved == null) return@launch
                if (existing) model.tabs.value.filter { it.host.id == host.id }.forEach(model::close)
                editing = null
                model.open(saved)
                dismiss()
            }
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
    forgettingKey?.let { host ->
        val matching = library.hosts.filter { it.endpoint == host.endpoint }
        Confirm("Forget saved host key?", "This clears the server host key for ${matching.joinToString { it.name }} at ${host.endpoint} and closes open shells there. Saved passwords and private keys stay intact. Verify the new fingerprint before trusting it.",
            "Forget key", { forgettingKey = null }) {
            model.forgetHostKey(host.endpoint)
            forgettingKey = null
        }
    }
}

@Composable
internal fun List<TerminalSession>.connectedHostIds(): Set<String> = buildSet {
    for (session in this@connectedHostIds) {
        val state = key(session.id) { session.state.collectAsState().value }
        if (state == ShellState.Active) add(session.host.id)
    }
}

@Composable
internal fun HostListAvatar(host: Profile, initials: String?, connected: Boolean) {
    Box {
        HostAvatar(host, initials)
        if (connected) {
            val surface = MaterialTheme.colorScheme.surface
            val green = if (surface.luminance() > .5f) Color(0xff007552) else Color(0xff70debd)
            Box(Modifier.align(Alignment.BottomEnd).size(15.dp).background(surface, CircleShape)
                .padding(2.dp).background(green, CircleShape).semantics { contentDescription = "Connected" })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HostList(model: TerminalModel, library: Library, root: Boolean, open: (Profile) -> Unit,
    edit: (Profile) -> Unit, remove: (Profile) -> Unit, forgetKey: (Profile) -> Unit, add: () -> Unit,
    keys: () -> Unit, settings: () -> Unit,
    dismiss: () -> Unit) {
    val sessions by model.tabs.collectAsState()
    val selected by model.selected.collectAsState()
    val scroll = rememberScrollState()
    var reordering by remember { mutableStateOf(false) }
    BackHandler(reordering) { reordering = false }
    Page(if (reordering) "Reorder hosts" else "Hosts", if (root || reordering) null else dismiss,
        scrollState = scroll, actions = {
        if (reordering) {
            IconButton(onClick = { reordering = false }) { Glyph(R.drawable.ic_check, "Done") }
        } else {
            IconButton(onClick = keys) { Glyph(R.drawable.ic_key, "SSH keys") }
            IconButton(onClick = settings) { Glyph(R.drawable.ic_settings, "Settings") }
            if (library.hosts.size > 1) IconButton(onClick = { reordering = true }) {
                KeyIcon(reorderIcon, "Reorder hosts", 24.dp)
            }
        }
    }, fab = {
        if (!reordering && library.hosts.isNotEmpty()) ExtendedFloatingActionButton(onClick = add,
            icon = { Glyph(R.drawable.ic_add, null) }, text = { Text("Add host") })
    }) {
        val connected = sessions.connectedHostIds()
        if (reordering) {
            ReorderHosts(library.hosts, connected, scroll, model::moveHost)
            return@Page
        }
        if (library.hosts.isEmpty()) EmptyHosts(add)
        val initials = remember(library.hosts) { hostInitials(library.hosts) }
        val (active, others) = library.hosts.partition { it.id in connected }
        if (active.isNotEmpty()) Section("Connected")
        (active + others).forEachIndexed { index, host ->
            if (index > 0 && index == active.size) Section("Other hosts")
            val shells = sessions.onHost(host.id)
            val current = selected?.takeIf { it in shells }
            val hostSession = current ?: shells.firstOrNull()
            val hostState = hostSession?.state?.collectAsState()?.value
            val hostLayout = hostSession?.layout?.collectAsState()?.value
            val canReconnect = host.core && hostState == ShellState.Active && hostLayout?.focus != null
            val autoConnect = library.autoConnect == host.id
            var menu by remember(host.id) { mutableStateOf(false) }
            ListItem(headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(host.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (current != null) Glyph(R.drawable.ic_check, "Current host", Modifier.padding(start = 6.dp).size(18.dp))
                    if (host.core) Surface(Modifier.padding(start = 8.dp), shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer) {
                        Text(if (host.rex) "Rex" else "Herdr", Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }, supportingContent = {
                Column {
                    Text("${host.user}@${host.endpoint}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (autoConnect) Text("Auto-connect on startup", color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelSmall)
                }
            }, leadingContent = { HostListAvatar(host, initials[host.id], host.id in connected) }, trailingContent = {
                Box {
                    IconButton(onClick = { menu = true }) { Glyph(R.drawable.ic_more_vert, "More options for ${host.name}") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (shells.size > 1) shells.forEachIndexed { index, shell ->
                            DropdownMenuItem(text = { Text("Shell ${index + 1}") },
                                leadingIcon = { if (shell === current) Glyph(R.drawable.ic_check, "Current") },
                                onClick = { menu = false; model.select(shell); dismiss() })
                        }
                        if (host.core && hostSession != null) {
                            if (canReconnect) DropdownMenuItem(text = { Text("Reconnect") },
                                leadingIcon = { KeyIcon(keyIcon("refresh")!!, null, 24.dp) },
                                onClick = { menu = false; model.reconnect(hostSession) })
                            DropdownMenuItem(text = { Text("Disconnect from host") },
                                leadingIcon = { KeyIcon(disconnectIcon, null, 24.dp) },
                                onClick = { menu = false; model.close(hostSession) })
                            HorizontalDivider()
                        }
                        if (!host.core && shells.isNotEmpty()) {
                            DropdownMenuItem(text = { Text("New shell") }, leadingIcon = { Glyph(R.drawable.ic_add, null) },
                                onClick = { menu = false; open(host) })
                            HorizontalDivider()
                        }
                        if (host.fingerprint.isNotEmpty()) DropdownMenuItem(text = { Text("Forget host key") },
                            onClick = { menu = false; forgetKey(host) })
                        DropdownMenuItem(text = { Text("Auto-connect on startup") },
                            leadingIcon = { Checkbox(checked = autoConnect, onCheckedChange = null) },
                            enabled = autoConnect || host.canAutoConnect,
                            onClick = { menu = false; model.toggleAutoConnect(host.id) })
                        DropdownMenuItem(text = { Text("Edit") }, leadingIcon = { Glyph(R.drawable.ic_edit, null) },
                            onClick = { menu = false; edit(host) })
                        DropdownMenuItem(text = { Text("Remove", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Glyph(R.drawable.ic_delete, null) }, onClick = { menu = false; remove(host) })
                    }
                }
            }, modifier = Modifier.combinedClickable(onLongClickLabel = "Host actions", onLongClick = { menu = true }) {
                val resume = model.hostSession(host.id)
                when {
                    resume != null -> { model.select(resume); dismiss() }
                    host.encrypted.isEmpty() -> edit(host)
                    else -> open(host)
                }
            })
        }
        Spacer(Modifier.height(88.dp))
    }
}

@Composable
private fun EmptyHosts(add: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(R.drawable.ic_terminal, null, Modifier.size(56.dp))
        Text("No hosts yet", style = MaterialTheme.typography.titleLarge)
        Text("Save an SSH host to open your first shell.", textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = add, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
            Glyph(R.drawable.ic_add, null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text("Add host")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostForm(host: Profile, library: Library, addKey: (VaultKey) -> Unit, existing: Boolean, saving: Boolean, cancel: () -> Unit, remove: () -> Unit,
    saveAvatar: (String) -> Unit, save: (Profile, String) -> Unit) {
    var name by remember { mutableStateOf(host.name) }
    var address by remember { mutableStateOf(host.address) }
    var port by remember { mutableStateOf(host.port.toString()) }
    var user by remember { mutableStateOf(host.user) }
    var color by remember { mutableIntStateOf(host.color) }
    var avatar by remember { mutableStateOf(host.avatar) }
    var applied by remember { mutableStateOf<AvatarCrop?>(null) }
    var adjusting by remember { mutableStateOf<AvatarCrop?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    fun processPicture(change: suspend () -> Unit) {
        loading = true
        failed = false
        scope.launch {
            try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                loading = false
            }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) processPicture {
            adjusting = withContext(Dispatchers.IO) { readAvatar(resolver, uri) }
        }
    }
    var backend by remember { mutableStateOf(host.backend) }
    var projectsDirectory by remember { mutableStateOf(host.projectsDirectory) }
    var rexSocket by remember { mutableStateOf(host.rexSocket) }
    var useKey by remember { mutableStateOf(host.keyId.isNotEmpty()) }
    var keyId by remember { mutableStateOf(host.keyId) }
    var password by remember(useKey) { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val same = existing && host.encrypted.isNotEmpty() && host.address == address.trim() && host.user == user.trim() &&
        port.toIntOrNull() == host.port
    val sameCore = same && host.rexSocket == rexSocket.trim()
    val addressValid = address.trim().none { it.isWhitespace() || it.isISOControl() ||
        it.category == CharCategory.FORMAT || it in "/@" }
    val portValid = (port.toIntOrNull() ?: 0) in 1..65535
    val socketValid = rexSocket.none(Char::isISOControl) &&
        (rexSocket.isBlank() || rexSocket.trim().startsWith('/'))
    val projectsValid = validProjectsDirectory(projectsDirectory.trim())
    val credentialsValid = if (useKey) library.keys.any { it.id == keyId }
        else (same && host.keyId.isEmpty()) || password.isNotEmpty()
    val valid = address.isNotBlank() && addressValid && user.isNotBlank() && portValid &&
        (backend != Backend.Rex || socketValid) && (backend == Backend.SSH || projectsValid) && credentialsValid
    val draft = host.copy(name = name.trim().ifEmpty { address.trim() }, address = address.trim(),
        port = port.toIntOrNull() ?: 0, user = user.trim(), color = color, avatar = avatar,
        backend = backend, focus = if (sameCore && host.core && backend == host.backend) host.focus else "",
        collapsedWorkspaces = if (sameCore && host.core && backend == host.backend) host.collapsedWorkspaces else emptySet(),
        recentProjects = if (same && backend != Backend.SSH && host.projectsDirectory == projectsDirectory.trim())
            host.recentProjects else emptyList(),
        projectsDirectory = if (backend == Backend.SSH) "" else projectsDirectory.trim(),
        rexSocket = if (backend == Backend.Rex) rexSocket.trim() else "",
        keyId = if (useKey) keyId else "")
    val pictureOnly = existing && avatar != host.avatar && password.isEmpty() && draft == host.copy(avatar = avatar)
    FullScreen(cancel, secure = true) {
        Page(if (existing) "Edit host" else "New host", cancel, R.drawable.ic_close, large = false, actions = {
            if (existing) Box {
                IconButton(onClick = { menu = true }) { Glyph(R.drawable.ic_more_vert, "More options") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Remove host", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Glyph(R.drawable.ic_delete, null) }, enabled = !saving,
                        onClick = { menu = false; remove() })
                }
            }
        }, bottomBar = {
            val label = when {
                saving -> "Connecting…"
                pictureOnly -> "Save picture"
                else -> "Save and connect"
            }
            BottomAction(label, (valid || pictureOnly) && !saving && !loading) {
                if (pictureOnly) saveAvatar(avatar) else save(draft, password)
            }
        }) {
            Section("Connection")
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("Hostname or IP", address, error = if (address.isNotEmpty() && !addressValid)
                    "No spaces, slashes or @" else null) { address = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("Username", user, Modifier.weight(1f)) { user = it }
                    Field("Port", port, Modifier.width(96.dp), KeyboardType.Number,
                        error = if (port.isNotEmpty() && !portValid) "1–65535" else null) { port = it.take(5) }
                }
                Field("Name", name, supporting = "Optional. Defaults to the hostname.") { name = it }
            }
            Section("Authentication")
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(!useKey, { useKey = false }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Password") }
                    SegmentedButton(useKey, { useKey = true }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("SSH key") }
                }
                if (useKey) {
                    if (library.keys.isEmpty()) OutlinedButton(onClick = { importing = true }, Modifier.fillMaxWidth()) {
                        Glyph(R.drawable.ic_add, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Import SSH key")
                    } else {
                        var expanded by remember { mutableStateOf(false) }
                        ExposedDropdownMenuBox(expanded, { expanded = it }) {
                            OutlinedTextField(library.keys.find { it.id == keyId }?.name.orEmpty(), {}, readOnly = true,
                                modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                                label = { Text("Key") }, singleLine = true,
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) })
                            ExposedDropdownMenu(expanded, { expanded = false }) {
                                library.keys.forEach { key ->
                                    DropdownMenuItem(text = { Text(key.name) }, leadingIcon = { Glyph(R.drawable.ic_key, null) },
                                        onClick = { keyId = key.id; expanded = false })
                                }
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("Import SSH key…") }, leadingIcon = { Glyph(R.drawable.ic_add, null) },
                                    onClick = { expanded = false; importing = true })
                            }
                        }
                    }
                } else {
                    Field("Password", password, type = KeyboardType.Password, reveal = true,
                        supporting = if (same && host.keyId.isEmpty()) "Leave blank to keep the saved password." else null) { password = it }
                }
            }
            Section("Options")
            val initials = remember(library.hosts, draft.name, draft.avatar) {
                hostInitials(library.hosts.filterNot { it.id == draft.id } + draft)
            }
            ListItem(headlineContent = { Text("Host picture") }, leadingContent = { HostAvatar(draft, initials[draft.id]) },
                supportingContent = { Column {
                    if (failed) Text("Could not process this picture.", color = MaterialTheme.colorScheme.error)
                    FlowRow {
                        if (avatar.isNotEmpty()) TextButton(enabled = !loading && !saving, onClick = {
                            adjusting = applied ?: avatarBitmap(avatar)?.let { AvatarCrop(it) }
                            failed = adjusting == null
                        }) { Text("Resize") }
                        TextButton(enabled = !loading && !saving, onClick = {
                            try {
                                photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            } catch (_: android.content.ActivityNotFoundException) {
                                failed = true
                            }
                        }) { Text(if (loading) "Loading…" else if (avatar.isEmpty()) "Choose picture" else "Change") }
                        if (avatar.isNotEmpty()) TextButton(enabled = !loading && !saving,
                            onClick = { avatar = ""; applied = null; failed = false }) { Text("Remove") }
                    }
                } })
            for (option in Backend.entries) {
                ListItem(headlineContent = { Text(option.label) },
                    leadingContent = { RadioButton(backend == option, null) },
                    modifier = Modifier.selectable(backend == option, role = Role.RadioButton) { backend = option })
            }
            if (backend == Backend.Rex) {
                Field("Rex socket path", rexSocket,
                    error = when {
                        rexSocket.any(Char::isISOControl) -> "Path can’t contain control characters"
                        !socketValid -> "Enter an absolute socket path"
                        else -> null
                    },
                    supporting = "Blank uses personal Rex. Linux shared socket: /run/rex/server.sock.") { rexSocket = it }
            }
            if (backend != Backend.SSH) {
                Field("Projects directory", projectsDirectory,
                    error = if (projectsValid) null else "Enter an absolute path or a path starting with ~/",
                    supporting = "Find Git projects for new workspaces here, e.g. ~/git/perso.") { projectsDirectory = it }
            }
            ListItem(headlineContent = { Text("Colour") }, supportingContent = {
                FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    hostColors.forEachIndexed { index, shade ->
                        Box(Modifier.size(40.dp).background(shade, CircleShape)
                            .selectable(index == color, role = Role.RadioButton) { color = index }
                            .semantics { contentDescription = "Host colour ${index + 1}" },
                            contentAlignment = Alignment.Center) {
                            if (index == color) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(20.dp), tint = Color(0xff101318))
                        }
                    }
                }
            })
            if (existing && !pictureOnly) Text("Saving closes this host’s open shells.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
        }
    }
    adjusting?.let { initial ->
        AdjustAvatar(initial, hostColors[color], { adjusting = null }) { crop ->
            adjusting = null
            processPicture {
                avatar = withContext(Dispatchers.Default) { crop.encode() }
                applied = crop
            }
        }
    }
    if (importing) ImportKey(library, { importing = false }) {
        addKey(it)
        keyId = it.id
        importing = false
    }
}

@Composable
internal fun KeyList(model: TerminalModel, library: Library, dismiss: () -> Unit) {
    var importing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<VaultKey?>(null) }
    var removing by remember { mutableStateOf<VaultKey?>(null) }
    var changingPin by remember { mutableStateOf(false) }
    FullScreen(dismiss) {
        Page("SSH keys", dismiss, fab = {
            ExtendedFloatingActionButton(onClick = { importing = true },
                icon = { Glyph(R.drawable.ic_add, null) }, text = { Text("Import key") })
        }) {
            Text("Share one key across hosts. Unlock it when you connect.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (library.usesPin) {
                TextButton(onClick = { changingPin = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text("Change ChouTerm PIN")
                }
            }
            if (library.keys.isEmpty()) Text("No keys yet.", Modifier.padding(16.dp))
            library.keys.forEach { key ->
                val count = library.hosts.count { it.keyId == key.id }
                ListItem(headlineContent = { Text(key.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        val usage = when (count) { 0 -> "Not used"; 1 -> "Used by 1 host"; else -> "Used by $count hosts" }
                        val details = if (key.askPassphrase) "${key.protection.label} · Passphrase not saved · $usage"
                            else "${key.protection.label} · $usage"
                        Text(details)
                    },
                    leadingContent = { Glyph(R.drawable.ic_key, null) },
                    trailingContent = {
                        Row {
                            IconButton(onClick = { editing = key }) {
                                Glyph(R.drawable.ic_edit, "Edit passphrase for ${key.name}")
                            }
                            if (count == 0) IconButton(onClick = { removing = key }) {
                                Glyph(R.drawable.ic_delete, "Remove ${key.name}")
                            }
                        }
                    },
                    modifier = Modifier.clickable { editing = key })
            }
            Spacer(Modifier.height(88.dp))
        }
    }
    if (changingPin) PinPrompt("Enter your current PIN to choose a new one.", change = true,
        cancel = { changingPin = false }, done = { changingPin = false })
    if (importing) ImportKey(library, { importing = false }) {
        model.addKey(it)
        importing = false
    }
    editing?.let { key ->
        EditKeyPassphrase(key, library, { editing = null }) {
            model.updateKey(it)
            editing = null
        }
    }
    removing?.let { key ->
        Confirm("Remove ${key.name}?", "This permanently deletes the saved key and passphrase.",
            "Remove", { removing = null }) {
            model.deleteKey(key)
            removing = null
        }
    }
}

@Composable
private fun EditKeyPassphrase(key: VaultKey, library: Library, dismiss: () -> Unit, save: (VaultKey) -> Unit) {
    var passphrase by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestPin = rememberPinRequest(library,
        "${if (key.askPassphrase) "Save" else "Update"} passphrase · ${key.name}")
    val back = { if (!saving) dismiss() }
    val ready = !saving && (!key.askPassphrase || passphrase.isNotEmpty())
    fun submit() {
        if (!ready) return
        saving = true
        error = null
        scope.launch {
            try {
                save(KeyVault.updatePassphrase(context, key, passphrase, requestPin))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? VaultError)?.message ?: "Could not update this SSH key."
            } finally { saving = false }
        }
    }
    FullScreen(back, secure = true) {
        Page(if (key.askPassphrase) "Save passphrase" else "Update passphrase", back, R.drawable.ic_close, large = false,
            bottomBar = {
                BottomAction(if (saving) "Saving…" else "Save passphrase", ready, ::submit)
            }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${key.name} · Protected by ${key.protection.label}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Field("Passphrase", passphrase, type = KeyboardType.Password, reveal = true,
                    imeAction = ImeAction.Done, keyboardActions = KeyboardActions(onDone = { submit() }),
                    supporting = if (key.askPassphrase)
                        "Saved behind ${key.protection.label} so you don’t have to type it every time."
                    else "Leave blank if this key has no passphrase.") {
                    passphrase = it
                    error = null
                }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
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
    val requestPin = rememberPinRequest(library, "Save SSH key · ${name.trim()}")
    var visible by remember { mutableStateOf(false) }
    FullScreen(dismiss, secure = true) {
        Page("Import SSH key", dismiss, R.drawable.ic_close, large = false, bottomBar = {
            BottomAction(if (saving) "Saving…" else "Save key",
                !saving && !duplicate && name.isNotBlank() && normalized != null) {
                visible = false
                saving = true
                scope.launch {
                    try {
                        save(KeyVault.importKey(context, name.trim(), passphrase, requireNotNull(normalized), requestPin))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = (e as? VaultError)?.message ?: "Could not protect this SSH key (${e.javaClass.simpleName})."
                    } finally { saving = false }
                }
            }
        }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Field("Key name", name, error = if (duplicate) "Choose a different name." else null) { name = it }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = {
                        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                        acceptKey(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString())
                        visible = false
                    }) { Text("Paste") }
                    OutlinedButton(onClick = {
                        visible = false
                        picker.launch(arrayOf("*/*"))
                    }) { Text("Choose file") }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { visible = !visible }) {
                        Glyph(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                            if (visible) "Hide key" else "Show key")
                    }
                }
                OutlinedTextField(key, { key = it; error = null }, Modifier.fillMaxWidth(),
                    label = { Text("Private key") },
                    placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_regular)) }),
                    minLines = 8, maxLines = 12, isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                Field("Passphrase", passphrase, type = KeyboardType.Password, reveal = true,
                    supporting = "Optional") { passphrase = it }
                Text("Keep a backup. Changing enrolled biometrics can invalidate saved keys.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun Field(label: String, value: String, modifier: Modifier = Modifier,
    type: KeyboardType = KeyboardType.Ascii, reveal: Boolean = false, error: String? = null,
    supporting: String? = null, imeAction: ImeAction = ImeAction.Next,
    keyboardActions: KeyboardActions = KeyboardActions.Default, change: (String) -> Unit) {
    var visible by remember(label) { mutableStateOf(false) }
    OutlinedTextField(value, change, modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, isError = error != null,
        supportingText = (error ?: supporting)?.let { { Text(it) } },
        trailingIcon = if (reveal) {
            {
                IconButton(onClick = { visible = !visible }) {
                    Glyph(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                        if (visible) "Hide $label" else "Show $label")
                }
            }
        } else null,
        visualTransformation = if ((type == KeyboardType.Password || type == KeyboardType.NumberPassword) && !visible)
            PasswordVisualTransformation() else VisualTransformation.None,
        keyboardActions = keyboardActions,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false, imeAction = imeAction))
}
