package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs

private data class CommandEdit(val index: Int?, val command: String, val sendEnter: Boolean)
private data class KeyEdit(val index: Int?, val label: String, val steps: List<KeyStep>)
private data class SnippetEdit(val index: Int?, val id: String, val sendEnter: Boolean?)

@Composable
internal fun AgentShortcutEditor(agent: AgentMark, initial: AgentShortcutConfig, snippets: List<Snippet>,
    save: (AgentShortcutConfig) -> Unit, dismiss: () -> Unit) {
    val defaults = remember(agent) { agent.defaultShortcuts() }
    var draft by remember(agent, initial) { mutableStateOf(initial) }
    var commandEdit by remember { mutableStateOf<CommandEdit?>(null) }
    var keyEdit by remember { mutableStateOf<KeyEdit?>(null) }
    var snippetEdit by remember { mutableStateOf<SnippetEdit?>(null) }
    var resetUndo by remember { mutableStateOf<AgentShortcutConfig?>(null) }
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val dotColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .04f)
    fun close() {
        if (draft != initial) discard = true else dismiss()
    }

    FullScreen(::close) {
        Page("Agent shortcuts", ::close, large = false, actions = {
            TextButton(enabled = draft != initial, onClick = { save(draft) }) { Text("Save") }
        }) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Surface(Modifier.fillMaxWidth().drawBehind {
                    val pitch = 16.dp.toPx()
                    var y = pitch / 2
                    while (y < size.height) {
                        var x = pitch / 2
                        while (x < size.width) {
                            drawCircle(dotColor, radius = 1.dp.toPx(), center = androidx.compose.ui.geometry.Offset(x, y))
                            x += pitch
                        }
                        y += pitch
                    }
                }, shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(Modifier.size(48.dp), shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer) {
                            Box(contentAlignment = Alignment.Center) { AgentIcon(agent, Modifier.size(26.dp)) }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(agent.label, style = MaterialTheme.typography.titleLarge)
                            Text("${draft.commands.size} CMD · ${draft.snippets.size} SNIP · ${draft.keys.size} KEY",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (draft != initial) Spacer(Modifier.padding(end = 6.dp).size(6.dp)
                                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(50)))
                                Text(if (draft == defaults) "DEFAULT" else "CUSTOM",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace))
                            }
                        }
                    }
                }

                EditorSection("Commands", "Slash commands and optional Enter") {
                    draft.commands.forEachIndexed { index, command ->
                        AgentShortcutRow(command.command, if (command.sendEnter) "Sends Enter" else "Inserts with a space",
                            command.sendEnter, { commandEdit = CommandEdit(index, command.command, command.sendEnter) },
                            { draft = draft.copy(commands = draft.commands.move(index, -1)) },
                            { draft = draft.copy(commands = draft.commands.move(index, 1)) },
                            { draft = draft.copy(commands = draft.commands.filterIndexed { i, _ -> i != index }) },
                            index > 0, index < draft.commands.lastIndex)
                    }
                    AddShortcutButton("Add command", enabled = draft.commands.size < 32) {
                        commandEdit = CommandEdit(null, "", false)
                    }
                }

                EditorSection("Saved snippets", "Links stay connected to your snippet library") {
                    draft.snippets.forEachIndexed { index, linked ->
                        val item = snippets.find { it.id == linked.id }
                        val runs = item?.copy(sendEnter = linked.sendEnter ?: item.sendEnter)?.payload()?.contains('\r') == true
                        AgentShortcutRow(item?.title ?: "Unlinked snippet", if (item == null) "Choose a saved snippet" else "Linked snippet",
                            runs, { snippetEdit = SnippetEdit(index, linked.id, linked.sendEnter) },
                            { draft = draft.copy(snippets = draft.snippets.move(index, -1)) },
                            { draft = draft.copy(snippets = draft.snippets.move(index, 1)) },
                            { draft = draft.copy(snippets = draft.snippets.filterIndexed { i, _ -> i != index }) },
                            index > 0, index < draft.snippets.lastIndex, missing = item == null)
                    }
                    AddShortcutButton("Link snippet", enabled = draft.snippets.size < 32) {
                        if (snippets.isNotEmpty()) snippetEdit = SnippetEdit(null, "", null)
                        else error = "Save a snippet in Settings first."
                    }
                }

                EditorSection("Keyboard shortcuts", "Individual keys, chords and sequences") {
                    draft.keys.forEachIndexed { index, shortcut ->
                        val steps = shortcut.steps.map(KeyStep::parse)
                        val sendsEnter = steps.any { it.key == "enter" }
                        AgentShortcutRow(shortcut.label, steps.joinToString(" › ") { it.label }, sendsEnter,
                            { keyEdit = KeyEdit(index, shortcut.label, steps) },
                            { draft = draft.copy(keys = draft.keys.move(index, -1)) },
                            { draft = draft.copy(keys = draft.keys.move(index, 1)) },
                            { draft = draft.copy(keys = draft.keys.filterIndexed { i, _ -> i != index }) },
                            index > 0, index < draft.keys.lastIndex)
                    }
                    AddShortcutButton("Add shortcut", enabled = draft.keys.size < 32) {
                        keyEdit = KeyEdit(null, "", emptyList())
                    }
                }

                TextButton(enabled = draft != defaults, onClick = {
                    resetUndo = draft
                    draft = defaults
                }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Restore defaults") }
                resetUndo?.let { previous ->
                    Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                        Text("Defaults restored", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { draft = previous; resetUndo = null }) { Text("Undo") }
                    }
                }
            }
        }
    }

    commandEdit?.let { edit ->
        var command by remember(edit) { mutableStateOf(edit.command) }
        var sendEnter by remember(edit) { mutableStateOf(edit.sendEnter) }
        val normalized = validAgentCommand(command)
        val duplicate = draft.commands.withIndex().any { it.index != edit.index && it.value.command.equals(normalized, true) }
        AlertDialog(onDismissRequest = { commandEdit = null }, title = { Text("Command") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(command, { command = it }, Modifier.fillMaxWidth(), label = { Text("Slash command") },
                    singleLine = true, isError = command.isNotBlank() && command != "/" && (normalized == null || duplicate))
                if (command.isNotBlank() && command != "/" && normalized == null)
                    Text("Use /command followed by optional arguments, up to 80 characters.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Text("Add arguments after the command, for example /review uncommitted.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (duplicate) Text("That command is already in this menu.", color = MaterialTheme.colorScheme.error)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Send Enter")
                        Text(if (sendEnter) "Runs immediately when tapped" else "Leaves a space for arguments",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(sendEnter, { sendEnter = it })
                }
            }
        }, confirmButton = {
            TextButton(enabled = normalized != null && !duplicate && (edit.index != null || draft.commands.size < 32), onClick = {
                val value = AgentShortcutCommand(normalized!!, sendEnter)
                draft = draft.copy(commands = if (edit.index == null) draft.commands + value
                    else draft.commands.mapIndexed { i, old -> if (i == edit.index) value else old })
                commandEdit = null
            }) { Text("Done") }
        }, dismissButton = {
            Row {
                if (edit.index != null) TextButton(onClick = {
                    draft = draft.copy(commands = draft.commands.filterIndexed { i, _ -> i != edit.index })
                    commandEdit = null
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { commandEdit = null }) { Text("Cancel") }
            }
        })
    }

    keyEdit?.let { edit ->
        var label by remember(edit) { mutableStateOf(edit.label) }
        var steps by remember(edit) { mutableStateOf(edit.steps) }
        val normalizedLabel = label.trim()
        val validLabel = normalizedLabel.length in 1..64 && normalizedLabel.none(Char::isISOControl)
        val duplicate = draft.keys.withIndex().any { it.index != edit.index && it.value.label.equals(normalizedLabel, true) }
        AlertDialog(onDismissRequest = { keyEdit = null }, title = { Text("Keyboard shortcut") }, text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true,
                    isError = label.isNotBlank() && (!validLabel || duplicate))
                if (!validLabel && label.isNotBlank()) Text("Use 1–64 visible characters.", color = MaterialTheme.colorScheme.error)
                if (duplicate) Text("That name is already in this menu.", color = MaterialTheme.colorScheme.error)
                if (steps.any { it.key == "enter" }) Text("Sends Enter", color = MaterialTheme.colorScheme.primary)
                ShortcutBuilder(steps) { steps = it }
            }
        }, confirmButton = {
            TextButton(enabled = validLabel && !duplicate && steps.isNotEmpty() &&
                (edit.index != null || draft.keys.size < 32), onClick = {
                val value = AgentShortcutKey(normalizedLabel, steps.map(KeyStep::json))
                draft = draft.copy(keys = if (edit.index == null) draft.keys + value
                    else draft.keys.mapIndexed { i, old -> if (i == edit.index) value else old })
                keyEdit = null
            }) { Text("Done") }
        }, dismissButton = {
            Row {
                if (edit.index != null) TextButton(onClick = {
                    draft = draft.copy(keys = draft.keys.filterIndexed { i, _ -> i != edit.index })
                    keyEdit = null
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { keyEdit = null }) { Text("Cancel") }
            }
        })
    }

    snippetEdit?.let { edit ->
        var search by remember(edit) { mutableStateOf("") }
        var id by remember(edit) { mutableStateOf(edit.id) }
        var sendEnter by remember(edit) { mutableStateOf(edit.sendEnter) }
        val linkedIds = draft.snippets.filterIndexed { index, _ -> index != edit.index }.map { it.id }.toSet()
        val results = snippets.filter { it.title.contains(search, true) || it.command.contains(search, true) }
        AlertDialog(onDismissRequest = { snippetEdit = null }, title = { Text("Link saved snippet") }, text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Search snippets") }, singleLine = true)
                if (results.isEmpty()) Text(if (snippets.isEmpty()) "Save a snippet in Settings first." else "No matching snippets.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                else if (results.none { it.id !in linkedIds }) Text("All matching snippets are already linked.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                results.forEach { item ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = item.id !in linkedIds) { id = item.id }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(id == item.id, { id = item.id }, enabled = item.id !in linkedIds)
                        Column(Modifier.weight(1f)) {
                            Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(item.command, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (id.isNotBlank() && snippets.any { it.id == id }) {
                    Text("Send Enter", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(sendEnter == null, { sendEnter = null }, { Text("As saved") })
                        FilterChip(sendEnter == true, { sendEnter = true }, { Text("Always") })
                        FilterChip(sendEnter == false, { sendEnter = false }, { Text("Never") })
                    }
                    val selected = snippets.first { it.id == id }
                    Text("Preview", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(selected.command, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (selected.command.contains('\n') || selected.command.contains('\r'))
                        Text("Line breaks may submit earlier lines.", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                }
            }
        }, confirmButton = {
            TextButton(enabled = id.isNotBlank() && id !in linkedIds && snippets.any { it.id == id } &&
                (edit.index != null || draft.snippets.size < 32), onClick = {
                val value = AgentShortcutSnippet(id, sendEnter)
                draft = draft.copy(snippets = if (edit.index == null) draft.snippets + value
                    else draft.snippets.mapIndexed { i, old -> if (i == edit.index) value else old })
                snippetEdit = null
            }) { Text("Link") }
        }, dismissButton = {
            Row {
                if (edit.index != null) TextButton(onClick = {
                    draft = draft.copy(snippets = draft.snippets.filterIndexed { i, _ -> i != edit.index })
                    snippetEdit = null
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { snippetEdit = null }) { Text("Cancel") }
            }
        })
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { error = null }, title = { Text("No saved snippets") },
            text = { Text(message) }, confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } })
    }
    if (discard) Confirm("Discard changes?", "Your agent shortcut edits have not been saved.",
        "Discard", { discard = false }, dismiss)
}

@Composable
private fun EditorSection(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        content()
    }
}

@Composable
private fun AddShortcutButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick), shape = RoundedCornerShape(12.dp),
        color = if (enabled) MaterialTheme.colorScheme.surface.copy(alpha = .7f) else MaterialTheme.colorScheme.surface.copy(alpha = .35f),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(R.drawable.ic_add, null, Modifier.size(18.dp))
            Text(label, color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AgentShortcutRow(title: String, detail: String, sendsEnter: Boolean?, onEdit: () -> Unit,
    moveEarlier: () -> Unit, moveLater: () -> Unit, remove: () -> Unit, canEarlier: Boolean, canLater: Boolean,
    missing: Boolean = false) {
    var menu by remember { mutableStateOf(false) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val haptic = LocalHapticFeedback.current
    val dragThreshold = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.toPx() }
    val dragState = rememberDraggableState { dragOffset += it }
    Surface(Modifier.graphicsLayer {
        translationY = dragOffset
        val lifted = if (dragOffset == 0f) 1f else 1.03f
        scaleX = lifted
        scaleY = lifted
    }, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, if (missing) MaterialTheme.colorScheme.error.copy(alpha = .5f)
            else MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.fillMaxWidth().semantics {
            customActions = buildList {
                if (canEarlier) add(CustomAccessibilityAction("Move earlier") { moveEarlier(); true })
                if (canLater) add(CustomAccessibilityAction("Move later") { moveLater(); true })
                add(CustomAccessibilityAction("Remove") { remove(); true })
            }
        }.clickable(onClick = onEdit).padding(start = 10.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).semantics { contentDescription = "Reorder $title" }
                .draggable(state = dragState, orientation = Orientation.Vertical, onDragStarted = { dragOffset = 0f },
                    onDragStopped = {
                        if (abs(dragOffset) > dragThreshold) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (dragOffset < 0 && canEarlier) moveEarlier()
                            else if (dragOffset > 0 && canLater) moveLater()
                        }
                        dragOffset = 0f
                    }), contentAlignment = Alignment.CenterStart) {
                Text("⠿", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(Modifier.weight(1f)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                Text(if (missing) "UNLINKED · $detail" else detail, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (sendsEnter == true) Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Text("↵", Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
            } else if (sendsEnter == false) Text("▏", Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                IconButton(onClick = { menu = true }) { Glyph(R.drawable.ic_more_vert, "Actions for $title") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Move earlier") }, enabled = canEarlier,
                        onClick = { menu = false; moveEarlier() })
                    DropdownMenuItem(text = { Text("Move later") }, enabled = canLater,
                        onClick = { menu = false; moveLater() })
                    DropdownMenuItem(text = { Text("Remove", color = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; remove() })
                }
            }
        }
    }
}

private fun <T> List<T>.move(index: Int, offset: Int): List<T> {
    val next = index + offset
    if (next !in indices) return this
    return toMutableList().apply { add(next, removeAt(index)) }
}
