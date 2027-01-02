package com.chmouel.chouterm

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun KeyPassphrase(name: String, protection: KeyProtection, cancel: () -> Unit,
    connect: (String, Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(false) }
    FullScreen(cancel, secure = true) {
        Page("Unlock $name", cancel, large = false, bottomBar = {
            BottomAction("Continue", text.isNotEmpty()) { connect(text, save) }
        }) {
            Field("Key passphrase", text, Modifier.padding(16.dp), KeyboardType.Password, reveal = true,
                imeAction = ImeAction.Done,
                keyboardActions = KeyboardActions(onDone = { if (text.isNotEmpty()) connect(text, save) }),
                supporting = if (save) "Saved behind ${protection.label}." else "Used for this connection only.") {
                text = it
            }
            ListItem(headlineContent = { Text("Save passphrase") },
                supportingContent = { Text("Protect with ${protection.label} so you don’t have to type it every time.") },
                trailingContent = { Switch(save, null) },
                modifier = Modifier.toggleable(save, role = Role.Switch) { save = it })
        }
    }
}

internal fun backupPasswordHint(password: String, confirm: String): String? {
    val length = Backup.passwordLength
    return when {
        password.isEmpty() -> "Use at least ${length.first} characters."
        password.length < length.first -> "Password too short · ${password.length} of ${length.first} characters"
        password.length > length.last -> "Use at most ${length.last} characters."
        confirm.isEmpty() -> "Enter the password again to confirm."
        password != confirm -> "Passwords don’t match."
        else -> null
    }
}

@Composable
internal fun BackupPage(model: TerminalModel, library: Library, saveFile: (ByteArray) -> Unit, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<Backup?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val second = remember { FocusRequester() }
    var attempted by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    fun clear() {
        password = ""
        confirm = ""
        preview = null
        source = null
        attempted = false
        creating = false
    }
    fun back() {
        if (busy) return
        if (source != null || creating) { clear(); message = "" } else dismiss()
    }
    fun runTask(failure: String, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = (e as? VaultError)?.message ?: failure }
            finally { busy = false }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            clear()
            message = ""
            source = uri
        }
    }
    val uri = source
    val pending = preview
    val requestPin = rememberPinRequest(library, if (creating) "Back up SSH keys" else "Restore SSH keys")
    FullScreen(::back, secure = true) {
        val hint = backupPasswordHint(password, confirm)
        val title = when {
            creating -> "Create backup"
            uri != null -> "Restore backup"
            else -> "Backup and restore"
        }
        Page(title, ::back, large = false, bottomBar = {
            if (creating && !busy) {
                Column {
                    val reason = message.ifEmpty { hint.orEmpty() }
                    if (reason.isNotEmpty()) Text(reason,
                        color = if (attempted || message.isNotEmpty()) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                            .padding(horizontal = 16.dp, vertical = 8.dp))
                    BottomAction("Choose where to save", true) {
                        if (hint != null) {
                            attempted = true
                            if (password.length in Backup.passwordLength) second.requestFocus() else first.requestFocus()
                        } else runTask("Could not prepare the backup. Check your SSH keys and try again.") {
                            val archive = exportBackup(context, library, requestPin)
                            val bytes = withContext(Dispatchers.IO) { archive.encrypt(password) }
                            clear()
                            saveFile(bytes)
                        }
                    }
                }
            }
        }) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (pending != null) {
                    Text("Review backup",
                        style = MaterialTheme.typography.titleLarge)
                    Text("Existing entries stay unchanged. Check each server’s fingerprint when you reconnect.")
                    pending.hosts.forEach { Text("${it.name} · ${it.user}@${it.endpoint}") }
                    pending.keys.forEach { Text("SSH key · ${it.name}") }
                    pending.snippets.forEach { Text("Snippet · ${it.title}") }
                    Button(onClick = {
                        runTask("Restore failed. Check the file and try again.") {
                            model.restore(context, pending, requestPin)
                            clear()
                            message = "Restore complete."
                        }
                    }) { Text("Restore") }
                } else if (creating || uri != null) {
                    Text(if (creating) "You’ll need this password to restore your hosts, snippets, and keys."
                        else "Enter the password you used for this backup.")
                    Field("Backup password", password, Modifier.focusRequester(first),
                        type = KeyboardType.Password, reveal = true,
                        imeAction = if (creating) ImeAction.Next else ImeAction.Done,
                        keyboardActions = if (creating) KeyboardActions(onNext = { second.requestFocus() })
                            else KeyboardActions.Default) {
                        attempted = false
                        message = ""
                        password = it
                    }
                    if (creating) {
                        Field("Confirm password", confirm, Modifier.focusRequester(second),
                            type = KeyboardType.Password, reveal = true, imeAction = ImeAction.Done) {
                            attempted = false
                            message = ""
                            confirm = it
                        }
                    } else if (uri != null) {
                        Button(enabled = password.isNotEmpty(), onClick = {
                            runTask("Could not open this backup. Check the password and file.") {
                                val backup = withContext(Dispatchers.IO) {
                                    requireNotNull(context.contentResolver.openInputStream(uri)).use { Backup.read(it, password) }
                                }
                                password = ""
                                val missing = backup.missing(model.library.value)
                                if (missing.hosts.isEmpty() && missing.keys.isEmpty() && missing.snippets.isEmpty()) {
                                    clear()
                                    message = "Nothing to add. Existing hosts, snippets, and key names were skipped."
                                } else preview = missing
                            }
                        }) { Text("Review backup") }
                    }
                } else {
                    Text("Hosts · ${library.hosts.size}     Snippets · ${library.snippets.size}     SSH keys · ${library.keys.size}",
                        style = MaterialTheme.typography.titleLarge)
                    Text("Save an encrypted file with your hosts, snippets, and private keys. Unlock your keys to include them.")
                    Text("Login passwords and key passphrases stay out of the backup.")
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val button = Modifier.weight(1f).fillMaxHeight()
                        val padding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        Button(modifier = button, contentPadding = padding,
                            enabled = library.keys.isNotEmpty() || library.hosts.isNotEmpty() || library.snippets.isNotEmpty(),
                            onClick = { creating = true; message = "" }) {
                            Text("Create backup", textAlign = TextAlign.Center)
                        }
                        OutlinedButton(modifier = button, contentPadding = padding,
                            onClick = { open.launch(arrayOf("*/*")) }) {
                            Text("Restore from file", textAlign = TextAlign.Center)
                        }
                    }
                }
                if (!creating && message.isNotEmpty()) Text(message)
            }
        }
    }
}
