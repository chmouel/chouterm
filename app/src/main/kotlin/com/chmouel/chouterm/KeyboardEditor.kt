package com.chmouel.chouterm

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun KeyboardPage(title: String, dismiss: () -> Unit, buttons: @Composable RowScope.() -> Unit,
    close: Boolean = false, fab: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    FullScreen(dismiss) {
        Page(title, dismiss, if (close) R.drawable.ic_close else R.drawable.ic_arrow_back, large = false,
            actions = buttons, fab = fab) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

@Composable
internal fun KeyboardEditor(library: Library, host: Profile?, save: (KeyboardLayout) -> Unit, dismiss: () -> Unit) {
    val initial = library.keyboard
    val snippets = library.snippets
    val accent = host?.let { hostColors[it.color] } ?: MaterialTheme.colorScheme.primary
    var layout by remember { mutableStateOf(initial) }
    val history = remember { mutableStateListOf<KeyboardLayout>() }
    var editing by remember { mutableStateOf<Slot?>(null) }
    var settings by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var row by remember { mutableIntStateOf(0) }
    val oversized = remember(layout) { layout.configJson().length > 65536 }
    fun close() {
        if (layout == initial) dismiss() else discard = true
    }
    fun change(next: KeyboardLayout) {
        if (layout != next) {
            history.add(layout)
            layout = next
        }
        editing = null
    }
    FullScreen(::close) {
        Page("Keyboard", ::close, R.drawable.ic_close, large = false, actions = {
            TextButton(enabled = history.isNotEmpty(), onClick = { layout = history.removeAt(history.lastIndex) }) { Text("Undo") }
            IconButton(onClick = { settings = true }) { Glyph(R.drawable.ic_settings, "Keyboard options") }
            TextButton(enabled = !oversized, onClick = { save(layout); dismiss() }) { Text("Save") }
        }) {
            Text("Shared across all hosts", Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    KeyboardPreview(layout, snippets, accent, { editing = it }, ::change)
                }
                Column(Modifier.padding(end = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (r in 0..1) {
                        val count = layout.rows[r].size
                        Box(Modifier.height(layout.size.height.dp).background(MaterialTheme.colorScheme.secondaryContainer,
                            MaterialTheme.shapes.small).clickable(enabled = count < 100, onClickLabel = "Add key to row ${r + 1}") {
                            row = r
                            editing = Slot(r, count)
                        }.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                            Text(if (count < 100) "+ Add key" else "Row full", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                }
            }
            Text("Tap a key to edit it. Hold and drag to move it within or between rows.",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (oversized) Text("Layout exceeds 64 KiB. Remove keys or shorten text before saving.",
                Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            HorizontalDivider()
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                for (r in 0..1) SegmentedButton(row == r, { row = r }, SegmentedButtonDefaults.itemShape(r, 2)) {
                    Text("Row ${r + 1}")
                }
            }
            if (layout.rows[row].isEmpty()) Text("This row is empty.", Modifier.padding(16.dp))
            layout.rows[row].forEachIndexed { index, item ->
                val missing = item.missing(snippets)
                val available = host?.core != false || item.action !is KeyAction.Herdr || item.action.supportsSsh
                Row(Modifier.fillMaxWidth().clickable { editing = Slot(row, index) }
                    .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    KeyFace(item, layout.size, snippets, accent, Modifier.widthIn(max = 112.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.action.description(snippets), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (missing || !available) Text(if (missing) "Choose a replacement" else "Requires Herdr Core",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Glyph(R.drawable.ic_chevron_right, null)
                }
            }
        }
    }
    if (discard) Confirm("Discard keyboard changes?", "Your saved layout will stay as it is.", "Discard",
        { discard = false }, dismiss)
    if (settings) KeyboardOptions(layout, { settings = false }) {
        change(it)
        settings = false
    }
    editing?.let { at ->
        val original = layout.rows[at.row].getOrNull(at.index)
        KeySheet(original, layout, snippets, accent, host?.core != false, layout.rows[at.row].size < 100,
            dismiss = { editing = null },
            remove = { change(layout.changeRows { it[at.row].removeAt(at.index) }) },
            duplicate = { value -> change(layout.changeRows { it[at.row].add(at.index + 1, value) }) },
        ) { value ->
            change(layout.changeRows {
                if (original == null) it[at.row].add(value) else it[at.row][at.index] = value
            })
        }
    }
}

@Composable
private fun KeyboardOptions(initial: KeyboardLayout, dismiss: () -> Unit, apply: (KeyboardLayout) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var layout by remember { mutableStateOf(initial) }
    var prefix by remember { mutableStateOf(encodeKeys(initial.prefix)) }
    var json by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            try {
                json = withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openInputStream(uri)).bufferedReader().use { reader ->
                        val text = StringBuilder()
                        val buf = CharArray(4096)
                        while (true) {
                            val count = reader.read(buf)
                            if (count < 0) break
                            require(text.length + count <= 65536)
                            text.append(buf, 0, count)
                        }
                        text.toString()
                    }
                }
                error = null
            } catch (_: Exception) { error = "Could not read layout. Choose a JSON file up to 64 KiB." }
        }
    }

    fun validated(): KeyboardLayout? = try {
        val value = decodeKeys(prefix)
        KeyboardLayout.parse(json ?: layout.copy(prefix = value).configJson(), layout.size, value).also { error = null }
    } catch (e: Exception) {
        error = if (e is IllegalArgumentException || e is IllegalStateException) e.message ?: "Invalid layout" else "Invalid JSON"
        null
    }
    fun close() {
        if (layout != initial || prefix != encodeKeys(initial.prefix) || (json != null && json != layout.configJson()))
            discard = true else dismiss()
    }
    KeyboardPage(if (json == null) "Keyboard options" else "Layout JSON", ::close, {
        TextButton(onClick = { validated()?.let(apply) }) { Text("Apply") }
    }) {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (json == null) {
            Text("Key size", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                KeySize.entries.forEachIndexed { index, size ->
                    SegmentedButton(layout.size == size, { layout = layout.copy(size = size) },
                        SegmentedButtonDefaults.itemShape(index, KeySize.entries.size)) { Text(size.label) }
                }
            }
            OutlinedTextField(prefix, { prefix = it; error = null }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Terminal prefix") },
                supportingText = { Text("The prefix key opens Commands in Herdr and sends this sequence over SSH.") })
            TextButton(onClick = { validated()?.let { layout = it; json = it.configJson() } }) { Text("Import or export JSON") }
            TextButton(onClick = { apply(KeyboardLayout.default) }) { Text("Reset to defaults", color = MaterialTheme.colorScheme.error) }
        } else {
            Row {
                TextButton(onClick = { importer.launch("*/*") }) { Text("Import JSON") }
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Keyboard", json))
                    Toast.makeText(context, "Layout copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy JSON") }
            }
            OutlinedTextField(json.orEmpty(), { json = it; error = null }, Modifier.fillMaxWidth(),
                minLines = 8, maxLines = 18, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                label = { Text("Layout JSON") })
        }
    }
    if (discard) Confirm("Discard changes?", "Your keyboard draft will stay as it is.", "Discard", { discard = false }, dismiss)
}
