package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

internal val modifierBits = mapOf("ctrl" to 2, "shift" to 1, "alt" to 4)
private val repeating = setOf("backspace", "delete", "pgup", "pgdn", "arrow_left", "arrow_right", "arrow_up", "arrow_down")

@Composable
internal fun TerminalKeyboard(layout: KeyboardLayout, view: TerminalView, action: (String) -> Unit) {
    val size = layout.size
    val columns = remember(layout) { layout.columns() }
    if (columns.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((top, bottom) in columns) {
            Column(Modifier.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (key in listOf(top, bottom)) {
                    if (key == null) Spacer(Modifier.height(size.height.dp)) else {
                        val bit = modifierBits[key.id] ?: 0
                        val active = view.modifiers and bit != 0 || (key.id == "autocomplete" && !view.suggestions)
                        KeyButton(key, size, active, view.locked and bit != 0) {
                            if (key.id in actionLabels || key.id == "snippets") action(key.id)
                            else view.press(key, layout.prefix)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyButton(key: ToolbarKey, size: KeySize, active: Boolean, locked: Boolean, onClick: () -> Unit) {
    val source = remember(key) { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val click by rememberUpdatedState(onClick)
    var repeated by remember(key) { mutableStateOf(false) }
    if (key.id in repeating) {
        LaunchedEffect(source) {
            source.interactions.collect { if (it is PressInteraction.Cancel) repeated = false }
        }
        LaunchedEffect(pressed) {
            if (pressed) {
                repeated = false
                delay(360)
                while (true) {
                    repeated = true
                    click()
                    delay(65)
                }
            }
        }
    }
    val color = when {
        active || pressed -> MaterialTheme.colorScheme.primary.copy(alpha = if (locked) .45f else .24f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val title = if (key.id.isEmpty()) key.label else key.id.replace('_', ' ')
    Box(Modifier.fillMaxWidth().widthIn(min = size.width.dp, max = 180.dp).height(size.height.dp)
        .background(color, RoundedCornerShape(size.radius.dp))
        .semantics { contentDescription = title }
        .clickable(interactionSource = source, indication = null) {
            if (!repeated) click()
            repeated = false
        }.padding(horizontal = size.pad.dp), contentAlignment = Alignment.Center) {
        val tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
        val icon = keyIcon(key.id, active)
        if (icon != null) {
            KeyIcon(icon, null, (size.symbol + 3).dp, tint)
            return@Box
        }
        val font = if (key.label.length == 1) size.symbol.sp else size.font.sp
        Text(key.label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = font, lineHeight = font,
            color = tint)
    }
}

@Composable
internal fun Snippets(items: List<Snippet>, save: (List<Snippet>) -> Unit, send: ((Snippet) -> Unit)?, dismiss: () -> Unit) {
    var search by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Snippet?>(null) }
    var removing by remember { mutableStateOf<Snippet?>(null) }
    val draft = editing
    if (draft != null) {
        val existing = items.any { it.id == draft.id }
        KeyboardPage(if (existing) "Edit snippet" else "New snippet", { editing = null }, {
            TextButton(enabled = draft.title.isNotBlank() && draft.command.isNotEmpty(), onClick = {
                val value = draft.copy(title = draft.title.trim())
                save(if (existing) items.map { if (it.id == value.id) value else it } else listOf(value) + items)
                editing = null
            }) { Text("Save") }
        }, close = true) {
            OutlinedTextField(draft.title, { editing = draft.copy(title = it) }, Modifier.fillMaxWidth(),
                label = { Text("Title") }, singleLine = true)
            OutlinedTextField(draft.command, { editing = draft.copy(command = it) }, Modifier.fillMaxWidth(),
                label = { Text("Command") }, minLines = 4)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (draft.sendEnter) "Run (send Enter)" else "Insert only", Modifier.weight(1f))
                Switch(draft.sendEnter, { editing = draft.copy(sendEnter = it) })
            }
            if (existing) TextButton(onClick = { removing = draft }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        }
        removing?.let { item ->
            Confirm("Delete snippet?", item.title, "Delete", { removing = null }) {
                save(items.filterNot { it.id == item.id })
                removing = null
                editing = null
            }
        }
        return
    }
    KeyboardPage("Snippets", dismiss, {}, fab = {
        ExtendedFloatingActionButton(onClick = { editing = Snippet() },
            icon = { Glyph(R.drawable.ic_add, null) }, text = { Text("New snippet") })
    }) {
        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Search snippets") })
        val results = items.filter { it.title.contains(search, true) || it.command.contains(search, true) }
        if (results.isEmpty()) Text(if (items.isEmpty()) "Save a command to use it in any terminal." else "No matches",
            Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (item in results) {
            Row(Modifier.fillMaxWidth().clickable {
                if (send == null) editing = item else { dismiss(); send(item) }
            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.titleMedium)
                    Text(item.command, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (item.sendEnter) "Runs with Enter" else "Inserts only",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                IconButton(onClick = { editing = item }) { Glyph(R.drawable.ic_edit, "Edit ${item.title}") }
            }
        }
        Spacer(Modifier.height(72.dp))
    }
}

@Composable
internal fun TabJump(model: TerminalModel, layout: CoreLayout?, tabs: List<TerminalSession>,
    session: TerminalSession, dismiss: () -> Unit) {
    var search by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Jump to tab") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(search, { search = it }, singleLine = true, label = { Text("Search") })
            if (layout != null) {
                for (tab in layout.tabs) for (pane in tab.panes) {
                    val title = if (tab.title == pane.title) tab.title else "${tab.title} · ${pane.title}"
                    if (title.contains(search, true)) TextButton(onClick = {
                        dismiss()
                        if (session.layout.value?.channel == layout.channel && layout.focus != layout.target(tab, pane))
                            session.selectPane(layout.target(tab, pane))
                    }) { Text(title) }
                }
            } else {
                for (tab in tabs) if (tab.host.name.contains(search, true)) TextButton(onClick = {
                    dismiss()
                    if (tab in model.tabs.value) model.select(tab)
                }) { Text(tab.host.name) }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text("Close") } })
}
