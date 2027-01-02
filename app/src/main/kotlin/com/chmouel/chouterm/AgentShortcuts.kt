package com.chmouel.chouterm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    button: @Composable (() -> Unit) -> Unit) {
    key(agent) {
        var open by remember { mutableStateOf(false) }
        Box {
            button { open = true }
            if (agent != null) AgentShortcutMenu(agent, open, { open = false }, action)
        }
    }
}

@Composable
internal fun AgentShortcutMenu(agent: AgentMark, open: Boolean, dismiss: () -> Unit, action: (KeyAction) -> Unit) {
    fun choose(event: KeyAction) {
        dismiss()
        action(event)
    }
    DropdownMenu(expanded = open, onDismissRequest = dismiss, modifier = Modifier.width(280.dp)) {
        val shortcuts = remember(agent) { agent.defaultShortcuts() }
        Text("Insert command", Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (row in shortcuts.commands.chunked(2)) {
            Row(Modifier.fillMaxWidth()) {
                for (item in row) {
                    val command = item.command
                    DropdownMenuItem(text = { Text(command) }, modifier = Modifier.weight(1f),
                        onClick = { choose(KeyAction.Literal(if (item.sendEnter) "$command\r" else "$command ")) })
                }
            }
        }
        HorizontalDivider()
        for (item in shortcuts.keys) {
            val steps = item.steps.map(KeyStep::parse)
            DropdownMenuItem(text = { Text(item.label) }, trailingIcon = { Text(steps.joinToString(" › ") { it.label }) },
                onClick = { choose(KeyAction.Shortcut(steps)) })
        }
    }
}
