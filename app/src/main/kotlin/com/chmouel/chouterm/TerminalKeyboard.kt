package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val repeating = setOf("backspace", "delete", "pgup", "pgdn", "arrow_left", "arrow_right", "arrow_up", "arrow_down")

@Composable
internal fun TerminalKeyboard(layout: KeyboardLayout, snippets: List<Snippet>, view: TerminalView, accent: Color,
    core: Boolean, action: (KeyAction) -> Unit, agent: AgentMark? = null,
    agentShortcuts: AgentShortcutConfig? = null, customizeAgent: () -> Unit = {}, agentIdentity: Any? = null,
    agentAction: ((KeyAction) -> Unit)? = null) {
    if (layout.rows.all { it.isEmpty() }) return
    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    KeyboardGrid(layout, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) { _, key ->
        if (key.control == "spacer") {
            Spacer(Modifier.widthIn(min = layout.size.width.dp).height(layout.size.height.dp))
            return@KeyboardGrid
        }
        if (key.control == "agent") {
            AgentShortcutButton(agent, agentAction ?: action, { open, customize ->
                KeyButton(key, layout.size, snippets, accent, active = false, locked = false,
                    enabled = agent != null, agent = agent, onClick = open, onLongClick = customize,
                    longClickLabel = "Customize ${agent?.label.orEmpty()} shortcuts")
            }, agentShortcuts, snippets, customizeAgent, agentIdentity)
            return@KeyboardGrid
        }
        val bit = modifierBits[key.control] ?: 0
        val active = view.modifiers and bit != 0 ||
            (key.control == "autocomplete" && !view.suggestions) ||
            (key.control == "hints" && view.hints != null)
        val enabled = core || key.action !is KeyAction.Herdr || key.action.supportsSsh
        KeyButton(key, layout.size, snippets, accent, active, view.locked and bit != 0, enabled,
            onClick = { action(key.action) })
    }
}

internal data class Slot(val row: Int, val index: Int)

@Composable
internal fun KeyboardGrid(layout: KeyboardLayout, modifier: Modifier,
    widths: MutableMap<Int, Int>? = null, content: @Composable (Slot, ToolbarKey) -> Unit) {
    Row(modifier.padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        layout.columns().forEachIndexed { index, (top, bottom) ->
            val measure = if (widths == null) Modifier else Modifier.onSizeChanged { widths[index] = it.width }
            Column(measure.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (top == null) Spacer(Modifier.height(layout.size.height.dp)) else content(Slot(0, index), top)
                if (bottom == null) Spacer(Modifier.height(layout.size.height.dp)) else content(Slot(1, index), bottom)
            }
        }
    }
}

@Composable
private fun KeyButton(key: ToolbarKey, size: KeySize, snippets: List<Snippet>, accent: Color,
    active: Boolean, locked: Boolean, enabled: Boolean, agent: AgentMark? = null, onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null, longClickLabel: String? = null) {
    val source = remember(key) { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val click by rememberUpdatedState(onClick)
    var repeated by remember(key) { mutableStateOf(false) }
    if (key.control in repeating) {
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
    KeyFace(key, size, snippets, accent, Modifier.fillMaxWidth()
        .combinedClickable(interactionSource = source, indication = null, enabled = enabled,
            onLongClick = onLongClick, onLongClickLabel = longClickLabel) {
            if (!repeated) click()
            repeated = false
        }, active, locked, pressed, enabled, agent)
}

@Composable
internal fun KeyFace(key: ToolbarKey, size: KeySize, snippets: List<Snippet>, accent: Color,
    modifier: Modifier = Modifier, active: Boolean = false, locked: Boolean = false,
    pressed: Boolean = false, enabled: Boolean = true, agent: AgentMark? = null) {
    val colors = MaterialTheme.colorScheme
    val ink = if (colors.surfaceContainerHigh.luminance() < .5f) accent else Color.Black.copy(alpha = .58f).compositeOver(accent)
    val missing = key.missing(snippets)
    val tint = when {
        missing -> colors.error
        !enabled -> colors.onSurface.copy(alpha = .38f)
        pressed -> lerp(ink, colors.onSurface, .3f)
        else -> ink
    }
    val title = if (agent == null) key.action.description(snippets) else "${agent.label} shortcuts"
    val shape = RoundedCornerShape(size.radius.dp)
    if (key.control == "spacer") {
        Box(modifier.widthIn(min = size.width.dp, max = 180.dp).height(size.height.dp)
            .border(1.dp, colors.outlineVariant.copy(alpha = .7f), shape)
            .semantics { contentDescription = title })
        return
    }
    Box(modifier.widthIn(min = size.width.dp, max = 180.dp).height(size.height.dp)
        .background(colors.surfaceContainerHigh, shape)
        .drawBehind {
            if (active) {
                val y = this.size.height - 3.dp.toPx()
                if (locked) {
                    val half = 4.dp.toPx()
                    drawLine(tint, Offset(center.x - half, y), Offset(center.x + half, y), 2.dp.toPx(), StrokeCap.Round)
                } else drawCircle(tint, 1.25.dp.toPx(), Offset(center.x, y))
            }
        }
        .semantics { contentDescription = title }
        .padding(horizontal = size.pad.dp), contentAlignment = Alignment.Center) {
        if (agent != null && key.label == null && key.icon == null) {
            AgentIcon(agent, Modifier.size((size.symbol + 3).dp), describe = false)
            return@Box
        }
        val icon = if (missing || key.label != null) null else (key.icon ?: key.action.suggestedIcon())?.let { keyIcon(it, active) }
        if (icon != null) {
            KeyIcon(icon, null, (size.symbol + 3).dp, tint)
            return@Box
        }
        val label = if (missing) title else key.label ?: key.suggestedLabel(snippets)
        val font = if (label.length == 1) size.symbol.sp else size.font.sp
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = font, lineHeight = font,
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
