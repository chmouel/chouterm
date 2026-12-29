package com.chmouel.chouterm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import javax.crypto.SecretKey

@Composable
internal fun rememberPinRequest(library: Library, reason: String): suspend () -> SecretKey {
    var pending by remember { mutableStateOf<CompletableDeferred<SecretKey>?>(null) }
    pending?.let { result ->
        PinPrompt(reason, setup = !library.usesPin,
            cancel = { result.completeExceptionally(VaultError("Key access cancelled.")) },
            done = { result.complete(it) })
    }
    return {
        check(pending == null)
        val result = CompletableDeferred<SecretKey>()
        pending = result
        try { result.await() } finally { pending = null }
    }
}

@Composable
internal fun PinPrompt(reason: String, setup: Boolean = false, change: Boolean = false,
    cancel: () -> Unit, done: (SecretKey) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val creating = setup || change
    val ready = (setup || validPin(current)) && (!creating || validPin(next) && next == confirm)
    val back = { if (!busy) cancel() }
    val action = when {
        setup -> "Set ChouTerm PIN"
        change -> "Change ChouTerm PIN"
        else -> "Unlock"
    }
    FullScreen(back, secure = true) {
        Page(if (creating) action else "ChouTerm PIN", back, large = false, bottomBar = {
            BottomAction(action, ready && !busy) {
                if (busy) return@BottomAction
                busy = true
                error = null
                scope.launch {
                    try {
                        val vault = PinVault(context.applicationContext)
                        done(if (setup) vault.setup(next) else vault.unlock(current, if (change) next else null))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        current = ""
                        error = (e as? VaultError)?.message ?: "Cannot access the PIN vault. Check your device and try again."
                    } finally { busy = false }
                }
            }
        }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (setup) Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Reduced security", style = MaterialTheme.typography.titleLarge)
                        Text("Android authentication is unavailable. A ChouTerm PIN offers less protection than your device lock.")
                        Text("If you forget this PIN, you’ll need to import your keys again or restore a backup.")
                    }
                }
                Text(reason)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    if (!setup) PinField(if (change) "Current PIN" else "ChouTerm PIN", current, !change) { current = it }
                    if (creating) {
                        Text("Choose 6–12 digits for all SSH keys protected by your ChouTerm PIN.")
                        PinField("New PIN", next, false) { next = it }
                        PinField("Confirm PIN", confirm, true) { confirm = it }
                        if (confirm.length >= next.length && confirm != next)
                            Text("PINs don’t match.", color = MaterialTheme.colorScheme.error)
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
private fun PinField(label: String, value: String, last: Boolean, update: (String) -> Unit) {
    Field(label, value, type = KeyboardType.NumberPassword,
        imeAction = if (last) ImeAction.Done else ImeAction.Next) { text ->
        if (text.length <= 12 && text.all { it in '0'..'9' }) update(text)
    }
}
