package com.chmouel.chouterm

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class UploadSource { Files, Photos, Camera }

@Composable
internal fun uploadControls(model: TerminalModel, session: TerminalSession?, state: ShellState?, layout: CoreLayout?):
    (UploadSource, InputTarget) -> Unit {
    val uploads = model.transfers
    val pending by uploads.pending.collectAsState()
    val request = pending
    val target = request?.target
    LaunchedEffect(request, session, state, layout?.channel, layout?.focus) {
        if (request == null) return@LaunchedEffect
        if (target != null && !target.current(model)) {
            if (uploads.dismiss(request))
                model.error.value = "Terminal changed. Choose the files again."
        } else if (target == null && state == ShellState.Active && session?.canInput == true) {
            uploads.pending.compareAndSet(request, request.copy(target = session.inputTarget()))
        }
    }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), uploads::picked)
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10), uploads::picked)
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture(), uploads::cameraResult)
    val recent = session?.uploads?.collectAsState()?.value.orEmpty()
    var history by remember(session, layout?.channel) { mutableStateOf(false) }
    fun choose(kind: UploadSource = UploadSource.Files, source: InputTarget? = session?.inputTarget()) {
        if (source == null || !source.current(model) || source.session !== session || uploads.pickerTarget != null) return
        uploads.pickerTarget = source
        try {
            when (kind) {
                UploadSource.Files -> picker.launch(arrayOf("*/*"))
                UploadSource.Photos -> photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                UploadSource.Camera -> camera.launch(uploads.prepareCamera())
            }
        } catch (_: Exception) {
            uploads.picked(emptyList())
            model.error.value = "Could not open the camera or file picker."
        }
    }
    if (target != null && target.current(model) && session === target.session && state == ShellState.Active) {
        val files = request.files
        val names by produceState<List<String>?>(null, files) {
            value = withContext(Dispatchers.IO) { files.map(uploads::displayName) }
        }
        val pane = layout?.focus?.let { focus ->
            layout.tabs.find { it.id == focus.tab }?.let { tab ->
                if (tab.panes.size == 1) tab.title else tab.title + " / " + tab.panes.find { it.id == focus.pane }?.title
            }
        }
        val destination = listOfNotNull(session.host.name, pane).joinToString("  ·  ")
        fun dismiss() { uploads.dismiss(request) }
        AlertDialog(onDismissRequest = ::dismiss,
            title = { Text(if (files.size == 1) "Upload file?" else "Upload ${files.size} files?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(destination, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${session.host.user}@${session.host.endpoint}", style = MaterialTheme.typography.bodyMedium)
                    HorizontalDivider()
                    names?.forEach { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    Text("Save in /tmp/s and paste the quoted path without pressing Enter.",
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(enabled = names != null, onClick = {
                    if (target.current(model)) names?.let { uploads.start(request, it) }
                    else {
                        dismiss()
                        model.error.value = "Terminal changed. Choose the files again."
                    }
                }) { Text("Upload") }
            },
            dismissButton = { TextButton(onClick = ::dismiss) { Text("Cancel") } })
    } else if (history && session != null && state == ShellState.Active) {
        AlertDialog(onDismissRequest = { history = false },
            title = { Text("Recent uploads") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Tap to copy a path from this session.", style = MaterialTheme.typography.bodySmall)
                    recent.forEach { file ->
                        Column(Modifier.fillMaxWidth().clickable {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText(file.name, file.path))
                            history = false
                            Toast.makeText(context, "Path copied", Toast.LENGTH_SHORT).show()
                        }.padding(vertical = 12.dp)) {
                            Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(file.path, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { Button(onClick = { history = false; choose() }) { Text("Choose files") } },
            dismissButton = { TextButton(onClick = { history = false }) { Text("Close") } })
    }
    return { kind, source ->
        if (kind == UploadSource.Files && recent.isNotEmpty()) history = true
        else choose(kind, source)
    }
}
