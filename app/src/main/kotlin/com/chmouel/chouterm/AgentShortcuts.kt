package com.chmouel.chouterm

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val CoreLayout.focusedAgent: AgentMark?
    get() = agentMark(current?.destinations?.firstOrNull { it.focus == focus }?.pane?.agent)

internal data class AgentShortcutCommand(val command: String, val sendEnter: Boolean = false)
internal data class AgentShortcutSnippet(val id: String, val sendEnter: Boolean? = null)
internal data class AgentShortcutKey(val label: String, val steps: List<String>)
internal data class AgentShortcutConfig(
    val commands: List<AgentShortcutCommand>,
    val snippets: List<AgentShortcutSnippet> = emptyList(),
    val keys: List<AgentShortcutKey>,
)

internal fun AgentMark.defaultShortcuts() = when (this) {
    AgentMark.Codex -> AgentShortcutConfig(
        listOf("/model", "/plan", "/review", "/diff", "/status", "/compact").map(::AgentShortcutCommand),
        keys = listOf(
            AgentShortcutKey("Question or queued edit", listOf("shift+arrow_left")),
            AgentShortcutKey("Back toward prompt", listOf("shift+arrow_right")),
            AgentShortcutKey("Increase effort", listOf("shift+arrow_up")),
            AgentShortcutKey("Decrease effort", listOf("shift+arrow_down")),
            AgentShortcutKey("Transcript", listOf("ctrl+t")),
            AgentShortcutKey("Search history", listOf("ctrl+r")),
        ),
    )
    AgentMark.Claude -> AgentShortcutConfig(
        listOf("/model", "/plan", "/context", "/compact", "/diff", "/resume").map(::AgentShortcutCommand),
        keys = listOf(
            AgentShortcutKey("Cycle permissions", listOf("shift+tab")),
            AgentShortcutKey("Transcript", listOf("ctrl+o")),
            AgentShortcutKey("Task list", listOf("ctrl+t")),
            AgentShortcutKey("Search history", listOf("ctrl+r")),
            AgentShortcutKey("Earlier /btw answer", listOf("shift+arrow_left")),
            AgentShortcutKey("Later /btw answer", listOf("shift+arrow_right")),
        ),
    )
    AgentMark.OpenCode -> AgentShortcutConfig(
        listOf("/models", "/agents", "/sessions", "/new", "/editor", "/btw").map(::AgentShortcutCommand),
        keys = listOf(
            AgentShortcutKey("Commands", listOf("ctrl+p")),
            AgentShortcutKey("Cycle agents", listOf("shift+tab")),
            AgentShortcutKey("Cycle recent models", listOf("f2")),
            AgentShortcutKey("Recent sessions", listOf("ctrl+o")),
        ),
    )
    AgentMark.Pi -> AgentShortcutConfig(
        listOf("/model", "/settings", "/tree", "/compact", "/resume", "/new").map(::AgentShortcutCommand),
        keys = listOf(
            AgentShortcutKey("Cycle thinking level", listOf("shift+tab")),
            AgentShortcutKey("Next model", listOf("ctrl+p")),
            AgentShortcutKey("Toggle thinking", listOf("ctrl+t")),
            AgentShortcutKey("Toggle tool output", listOf("ctrl+o")),
        ),
    )
    AgentMark.Antigravity -> AgentShortcutConfig(
        listOf("/model", "/plan", "/context", "/compact", "/tasks", "/resume").map(::AgentShortcutCommand),
        keys = listOf(
            AgentShortcutKey("Cycle modes", listOf("shift+tab")),
            AgentShortcutKey("Toggle steps", listOf("ctrl+o")),
            AgentShortcutKey("Review artifact", listOf("ctrl+r")),
            AgentShortcutKey("Open editor", listOf("ctrl+g")),
        ),
    )
}

@Composable
internal fun AgentShortcutButton(agent: AgentMark?, action: (KeyAction) -> Unit,
    button: @Composable (() -> Unit, () -> Unit) -> Unit, config: AgentShortcutConfig? = null,
    snippets: List<Snippet> = emptyList(), customize: () -> Unit = {}, identity: Any? = null) {
    key(agent, identity) {
        var open by remember { mutableStateOf(false) }
        Box {
            button({ open = true }, customize)
            if (agent != null) AgentShortcutMenu(agent, open, { open = false }, action,
                config ?: agent.defaultShortcuts(), snippets, customize)
        }
    }
}

@Composable
internal fun AgentShortcutMenu(agent: AgentMark, open: Boolean, dismiss: () -> Unit, action: (KeyAction) -> Unit,
    shortcuts: AgentShortcutConfig = agent.defaultShortcuts(), snippets: List<Snippet> = emptyList(), customize: () -> Unit = {}) {
    fun choose(event: KeyAction) {
        dismiss()
        action(event)
    }
    DropdownMenu(expanded = open, onDismissRequest = dismiss, modifier = Modifier.width(280.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            AgentIcon(agent, Modifier.size(20.dp))
            Text(agent.label, Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.titleSmall)
            val customizeShape = RoundedCornerShape(12.dp)
            OutlinedIconButton(onClick = { dismiss(); customize() },
                modifier = Modifier.semantics { contentDescription = "Customize ${agent.label} shortcuts" },
                shape = customizeShape,
                colors = IconButtonDefaults.outlinedIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                val outline = MaterialTheme.colorScheme.onSurfaceVariant
                val active = MaterialTheme.colorScheme.primary
                val keyFill = MaterialTheme.colorScheme.surfaceContainerHighest
                Canvas(Modifier.size(24.dp)) {
                    val edge = 6.5.dp.toPx()
                    val gap = 2.5.dp.toPx()
                    val grid = edge * 2 + gap
                    val x = (size.width - grid) / 2
                    val y = (size.height - grid) / 2
                    val radius = CornerRadius(1.5.dp.toPx())
                    for (row in 0..1) for (column in 0..1) {
                        if (row == 1 && column == 1) continue
                        val topLeft = Offset(x + column * (edge + gap), y + row * (edge + gap))
                        drawRoundRect(keyFill, topLeft, Size(edge, edge), radius)
                        val inset = 0.5.dp.toPx()
                        drawRoundRect(outline, topLeft + Offset(inset, inset),
                            Size(edge - inset * 2, edge - inset * 2), radius,
                            style = Stroke(1.dp.toPx()))
                    }

                    val pencilStart = Offset(x + edge + gap + 0.6.dp.toPx(), y + edge * 2 + gap - 0.5.dp.toPx())
                    val pencilEnd = Offset(x + edge * 2 + gap - 0.6.dp.toPx(), y + edge + gap + 0.5.dp.toPx())
                    drawLine(keyFill, pencilStart, pencilEnd, strokeWidth = 3.5.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(active, pencilStart, pencilEnd, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                }
            }
        }
        if (shortcuts.commands.isNotEmpty()) {
            Text("Commands", Modifier.padding(start = 16.dp, top = 4.dp, bottom = 2.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            var index = 0
            while (index < shortcuts.commands.size) {
                val item = shortcuts.commands[index]
                val fullWidth = item.command.length > 18 || item.command.any(Char::isWhitespace)
                val next = shortcuts.commands.getOrNull(index + 1)
                    ?.takeUnless { it.command.length > 18 || it.command.any(Char::isWhitespace) }
                if (fullWidth || next == null) {
                    DropdownMenuItem(text = { Text(item.command, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { if (item.sendEnter) Text("↵", color = MaterialTheme.colorScheme.primary) },
                        onClick = { choose(KeyAction.Literal(if (item.sendEnter) "${item.command}\r" else "${item.command} ")) })
                    index++
                } else {
                    Row(Modifier.fillMaxWidth()) {
                        for (command in listOf(item, next)) {
                            DropdownMenuItem(text = {
                                Text(command.command, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }, modifier = Modifier.weight(1f),
                                trailingIcon = { if (command.sendEnter) Text("↵", color = MaterialTheme.colorScheme.primary) },
                                onClick = { choose(KeyAction.Literal(if (command.sendEnter) "${command.command}\r"
                                    else "${command.command} ")) })
                        }
                    }
                    index += 2
                }
            }
        }
        if (shortcuts.snippets.isNotEmpty()) {
            Text("Snippets", Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (item in shortcuts.snippets) {
                val snippet = snippets.find { it.id == item.id }
                val runs = snippet?.copy(sendEnter = item.sendEnter ?: snippet.sendEnter)?.payload()?.contains('\r') == true
                DropdownMenuItem(enabled = snippet != null, text = {
                    Text(snippet?.title ?: "Unlinked snippet", maxLines = 1)
                }, trailingIcon = { if (runs) Text("↵", color = MaterialTheme.colorScheme.primary) else Text("▏") },
                    onClick = { if (snippet != null) choose(KeyAction.LinkedSnippet(item.id, item.sendEnter)) })
            }
        }
        if (shortcuts.keys.isNotEmpty()) {
            Text("Shortcuts", Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (item in shortcuts.keys) {
                val steps = item.steps.map(KeyStep::parse)
                DropdownMenuItem(text = { Text(item.label, maxLines = 1) },
                    trailingIcon = { Text(steps.joinToString(" › ") { it.label }, maxLines = 1) },
                    onClick = { choose(KeyAction.Shortcut(steps)) })
            }
        }
        if (shortcuts.commands.isEmpty() && shortcuts.snippets.isEmpty() && shortcuts.keys.isEmpty()) {
            Text("Add commands, snippets or shortcuts in Customize.",
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}
