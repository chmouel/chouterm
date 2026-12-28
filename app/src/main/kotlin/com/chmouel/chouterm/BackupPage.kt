package com.chmouel.chouterm

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun KeyPassphrase(name: String, cancel: () -> Unit, connect: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    FullScreen(cancel, secure = true) {
        Page("Unlock $name", cancel, large = false, bottomBar = {
            BottomAction("Continue", text.isNotEmpty()) { connect(text) }
        }) {
            Field("Key passphrase", text, Modifier.padding(16.dp), KeyboardType.Password, reveal = true,
                supporting = "Used for this connection only.") { text = it }
        }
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
    var creating by remember { mutableStateOf(false) }
    fun clear() {
        password = ""
        confirm = ""
        preview = null
        source = null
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
    FullScreen(::back, secure = true) {
        Page("Backup and restore", ::back, large = false) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (pending != null) {
                    Text("Review backup",
                        style = MaterialTheme.typography.titleLarge)
                    Text("Existing entries stay unchanged. Check each server’s fingerprint when you reconnect.")
                    pending.hosts.forEach { Text("${it.name} · ${it.user}@${it.endpoint}") }
                    pending.keys.forEach { Text("SSH key · ${it.name}") }
                    Button(onClick = {
                        runTask("Restore failed. Check the file and try again.") {
                            model.restore(context, pending)
                            clear()
                            message = "Restore complete. Open a host to connect."
                        }
                    }) { Text("Restore") }
                } else if (creating || uri != null) {
                    Text(if (creating) "Choose a password you can remember. You’ll need it to restore your hosts and keys."
                        else "Enter the password you used for this backup.")
                    Field("Backup password", password, type = KeyboardType.Password, reveal = true,
                        supporting = if (creating) "At least 12 characters" else null) { password = it }
                    if (creating) {
                        Field("Confirm password", confirm, type = KeyboardType.Password,
                            error = if (confirm.isNotEmpty() && password != confirm) "Passwords don’t match" else null) { confirm = it }
                        Button(enabled = password.length in 12..1024 && password == confirm, onClick = {
                            runTask("Could not prepare the backup. Check your SSH keys and try again.") {
                                val archive = exportBackup(context, library)
                                val bytes = withContext(Dispatchers.IO) { archive.encrypt(password) }
                                clear()
                                saveFile(bytes)
                            }
                        }) { Text("Choose where to save") }
                    } else if (uri != null) {
                        Button(enabled = password.isNotEmpty(), onClick = {
                            runTask("Could not open this backup. Check the password and file.") {
                                val backup = withContext(Dispatchers.IO) {
                                    requireNotNull(context.contentResolver.openInputStream(uri)).use { Backup.read(it, password) }
                                }
                                password = ""
                                val missing = backup.missing(model.library.value)
                                if (missing.hosts.isEmpty() && missing.keys.isEmpty()) {
                                    clear()
                                    message = "Nothing to add. Existing hosts and key names were skipped."
                                } else preview = missing
                            }
                        }) { Text("Review backup") }
                    }
                } else {
                    Text("Hosts · ${library.hosts.size}     SSH keys · ${library.keys.size}", style = MaterialTheme.typography.titleLarge)
                    Text("Save an encrypted file with your connections and private keys. Approve each key with biometrics.")
                    Text("Login passwords and key passphrases stay out of the backup.")
                    Button(enabled = library.keys.isNotEmpty() || library.hosts.isNotEmpty(),
                        onClick = { creating = true; message = "" }) { Text("Create backup") }
                    OutlinedButton(onClick = { open.launch(arrayOf("*/*")) }) { Text("Restore from file") }
                }
                if (message.isNotEmpty()) Text(message)
            }
        }
    }
}
