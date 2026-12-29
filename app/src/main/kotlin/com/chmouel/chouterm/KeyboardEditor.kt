package com.chmouel.chouterm

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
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

private data class Slot(val row: Int, val index: Int)

@Composable
internal fun KeyboardEditor(initial: KeyboardLayout, save: (KeyboardLayout) -> Unit, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var layout by remember { mutableStateOf(initial) }
    var prefix by remember { mutableStateOf(encodeKeys(initial.prefix)) }
    var json by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var row by remember { mutableIntStateOf(0) }
    var slot by remember { mutableStateOf<Slot?>(null) }
    var macro by remember { mutableStateOf<ToolbarKey?>(null) }
    var editing by remember { mutableStateOf<Slot?>(null) }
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
    fun select(next: Slot?) {
        slot = next
        if (next != null) row = next.row
    }
    fun change(next: Slot?, operation: (List<MutableList<ToolbarKey>>) -> Unit) {
        val rows = layout.rows.map { it.toMutableList() }
        operation(rows)
        layout = layout.copy(rows = rows)
        select(next)
        error = null
    }
    fun add(key: ToolbarKey) {
        val index = slot?.let { it.index + 1 } ?: layout.rows[row].size
        change(Slot(row, index)) { it[row].add(index, key) }
    }
    fun swap(from: Slot, to: Slot) {
        change(to) { rows ->
            val old = rows[from.row][from.index]
            rows[from.row][from.index] = rows[to.row][to.index]
            rows[to.row][to.index] = old
        }
    }
    KeyboardPage("Keyboard", dismiss, {
        TextButton(onClick = { validated()?.let { save(it); dismiss() } }) { Text("Save") }
    }, close = true) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(json == null, { validated()?.let {
                layout = it
                prefix = encodeKeys(it.prefix)
                select(null)
                json = null
            } }, { Text("Visual") })
            FilterChip(json != null, { if (json == null) validated()?.let { json = it.configJson() } }, { Text("JSON") })
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                layout = KeyboardLayout.default
                prefix = layout.prefix
                json = null
                select(null)
                error = null
            }) { Text("Reset") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Size", Modifier.weight(1f))
            KeySize.entries.forEach { size ->
                FilterChip(layout.size == size, { layout = layout.copy(size = size) }, { Text(size.label) })
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (json != null) {
            Text("Paste a Whipit layout or import a file. Switch to Visual to preview before saving.")
            Row {
                TextButton(onClick = { importer.launch("*/*") }) { Text("Import JSON") }
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Keyboard", json))
                    Toast.makeText(context, "Layout copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy JSON") }
            }
            OutlinedTextField(json.orEmpty(), { json = it; error = null }, Modifier.fillMaxWidth(),
                minLines = 10, maxLines = 18, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                label = { Text("Layout JSON") })
            Text("""Herdr command  {"label":"WK","action":"space.prev"}""", style = MaterialTheme.typography.bodySmall)
            Text("""Terminal keys  {"label":"WK","send":"prefix+k"}""", style = MaterialTheme.typography.bodySmall)
        } else {
            OutlinedTextField(prefix, { prefix = it; error = null }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Terminal prefix") }, supportingText = { Text("PF opens Commands in Herdr Core. SSH and text macros send this prefix.") })
            Text("Hold and drag to swap keys. Tap to edit or insert after a key.", style = MaterialTheme.typography.bodySmall)
            EditableRows(layout, row, slot, { row = it; select(null) }, ::select, ::swap)
            slot?.let { at ->
                val key = layout.rows[at.row][at.index]
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    for (step in listOf(-1, 1)) {
                        val to = at.copy(index = at.index + step)
                        TextButton(enabled = to.index in layout.rows[at.row].indices, onClick = { swap(at, to) }) {
                            Text(if (step < 0) "←" else "→")
                        }
                    }
                    TextButton(onClick = {
                        val to = Slot(1 - at.row, minOf(at.index, layout.rows[1 - at.row].size))
                        change(to) { it[to.row].add(to.index, it[at.row].removeAt(at.index)) }
                    }) { Text("Other row") }
                    if (key.action is KeyAction.Literal || key.action is KeyAction.Herdr) TextButton(onClick = { editing = at; macro = key }) { Text("Edit") }
                    TextButton(onClick = { change(null) { it[at.row].removeAt(at.index) } }) { Text("Remove") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Add to row ${row + 1}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { editing = null; macro = ToolbarKey(KeyAction.Literal("")) }) { Text("+ Macro") }
            }
            val groups = listOf("Controls" to keyLabels.keys.filter { it !in symbols },
                "Navigation" to herdrActions.values.map { it.id }, "Symbols" to symbols.keys.toList())
            for ((name, ids) in groups) {
                Text(name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    ids.forEach { id ->
                        val icon = keyIcon(id)
                        AssistChip(onClick = { add(ToolbarKey(namedAction(id))) }, label = {
                            if (icon == null) Text(keyLabels[id] ?: id)
                            else KeyIcon(icon, id.replace('_', ' '))
                        })
                    }
                }
            }
            Text("Macros", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (c in "CDZLAERW") AssistChip(onClick = { add(ToolbarKey(KeyAction.Literal((c.code - 64).toChar().toString()), "^$c")) },
                    label = { Text("^$c") })
            }
        }
    }
    macro?.let { key ->
        var label by remember { mutableStateOf(key.label.orEmpty()) }
        var send by remember { mutableStateOf(encodeKeys((key.action as? KeyAction.Literal)?.text.orEmpty())) }
        var command by remember { mutableStateOf((key.action as? KeyAction.Herdr)?.command) }
        var choosing by remember { mutableStateOf(false) }
        if (choosing) HerdrPalette({ choosing = false }) {
            command = it
            choosing = false
        } else AlertDialog(onDismissRequest = { macro = null }, title = { Text("Macro") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(label, { label = it }, singleLine = true, label = { Text("Label") })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(command == null, { command = null }, { Text("Send text") })
                    FilterChip(command != null, { choosing = true }, { Text("Herdr") })
                }
                val action = command
                if (action == null) OutlinedTextField(send, { send = it }, label = { Text("Send") },
                    supportingText = { Text("Examples  prefix+k   \\x1b[A   \\u0003") })
                else OutlinedButton(onClick = { choosing = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(herdrActions.getValue(action).label)
                }
            }
        }, confirmButton = {
            Button(enabled = label.isNotBlank() && (command != null || send.isNotEmpty() && decodeKeys(send) != "prefix+"), onClick = {
                val result = ToolbarKey(command?.let { KeyAction.Herdr(it) } ?: sentAction(decodeKeys(send)), label)
                val at = editing
                if (at == null) add(result) else change(at) { it[at.row][at.index] = result }
                macro = null
            }) { Text("Done") }
        }, dismissButton = { TextButton(onClick = { macro = null }) { Text("Cancel") } })
    }
}

@Composable
private fun EditableRows(layout: KeyboardLayout, activeRow: Int, selected: Slot?, row: (Int) -> Unit,
    select: (Slot?) -> Unit, swap: (Slot, Slot) -> Unit) {
    val bounds = remember(layout) { mutableMapOf<Slot, Rect>() }
    var target by remember(layout) { mutableStateOf<Slot?>(null) }
    for ((r, keys) in layout.rows.withIndex()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { row(r) }, modifier = Modifier.width(44.dp)) {
                Text("${r + 1}", color = if (r == activeRow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                keys.forEachIndexed { index, key ->
                    val at = Slot(r, index)
                    val active = at == target || at == selected
                    val bg = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
                    Box(Modifier.onGloballyPositioned { bounds[at] = it.boundsInWindow() }
                        .background(bg, MaterialTheme.shapes.small)
                        .pointerInput(layout, at) {
                            var point = Offset.Zero
                            detectDragGesturesAfterLongPress(
                                onDragStart = { point = (bounds[at]?.topLeft ?: Offset.Zero) + it; target = at },
                                onDragCancel = { target = null },
                                onDragEnd = { target?.let { swap(at, it) }; target = null },
                            ) { change, distance ->
                                change.consume()
                                point += distance
                                target = bounds.entries.firstOrNull { it.value.contains(point) }?.key
                            }
                        }.clickable { select(if (selected == at) null else at) }.padding(10.dp)) {
                        val icon = key.action.suggestedIcon()?.let { keyIcon(it) }
                        if (icon != null) KeyIcon(icon, key.action.description(emptyList()))
                        else Text(key.label ?: key.suggestedLabel(emptyList()), maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
