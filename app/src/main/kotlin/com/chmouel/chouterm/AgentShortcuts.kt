package com.chmouel.chouterm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal val CoreLayout.focusedAgent: AgentMark?
    get() = agentMark(current?.destinations?.firstOrNull { it.focus == focus }?.pane?.agent)

private class AgentShortcuts(val commands: List<String>, val keys: List<Pair<String, KeyStep>>)

private fun AgentMark.shortcuts() = when (this) {
    AgentMark.Codex -> AgentShortcuts(
        listOf("/model", "/plan", "/review", "/diff", "/status", "/compact"),
        listOf(
            "Question or queued edit" to KeyStep.parse("shift+arrow_left"),
            "Back toward prompt" to KeyStep.parse("shift+arrow_right"),
            "Increase effort" to KeyStep.parse("shift+arrow_up"),
            "Decrease effort" to KeyStep.parse("shift+arrow_down"),
            "Transcript" to KeyStep.parse("ctrl+t"),
            "Search history" to KeyStep.parse("ctrl+r"),
        ),
    )
    AgentMark.Claude -> AgentShortcuts(
        listOf("/model", "/plan", "/context", "/compact", "/diff", "/resume"),
        listOf(
            "Cycle permissions" to KeyStep.parse("shift+tab"),
            "Transcript" to KeyStep.parse("ctrl+o"),
            "Task list" to KeyStep.parse("ctrl+t"),
            "Search history" to KeyStep.parse("ctrl+r"),
            "Earlier /btw answer" to KeyStep.parse("shift+arrow_left"),
            "Later /btw answer" to KeyStep.parse("shift+arrow_right"),
        ),
    )
    AgentMark.OpenCode -> AgentShortcuts(
        listOf("/models", "/agents", "/sessions", "/new", "/editor", "/btw"),
        listOf(
            "Commands" to KeyStep.parse("ctrl+p"),
            "Cycle agents" to KeyStep.parse("shift+tab"),
            "Cycle recent models" to KeyStep.parse("f2"),
            "Recent sessions" to KeyStep.parse("ctrl+o"),
        ),
    )
    AgentMark.Pi -> AgentShortcuts(
        listOf("/model", "/settings", "/tree", "/compact", "/resume", "/new"),
        listOf(
            "Cycle thinking level" to KeyStep.parse("shift+tab"),
            "Next model" to KeyStep.parse("ctrl+p"),
            "Toggle thinking" to KeyStep.parse("ctrl+t"),
            "Toggle tool output" to KeyStep.parse("ctrl+o"),
        ),
    )
    AgentMark.Antigravity -> AgentShortcuts(
        listOf("/model", "/plan", "/context", "/compact", "/tasks", "/resume"),
        listOf(
            "Cycle modes" to KeyStep.parse("shift+tab"),
            "Toggle steps" to KeyStep.parse("ctrl+o"),
            "Review artifact" to KeyStep.parse("ctrl+r"),
            "Open editor" to KeyStep.parse("ctrl+g"),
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
        val shortcuts = remember(agent) { agent.shortcuts() }
        Text("Insert command", Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (row in shortcuts.commands.chunked(2)) {
            Row(Modifier.fillMaxWidth()) {
                for (command in row) {
                    DropdownMenuItem(text = { Text(command) }, modifier = Modifier.weight(1f),
                        onClick = { choose(KeyAction.Literal("$command ")) })
                }
            }
        }
        HorizontalDivider()
        for ((label, step) in shortcuts.keys) {
            DropdownMenuItem(text = { Text(label) }, trailingIcon = { Text(step.label) },
                onClick = { choose(KeyAction.Shortcut(listOf(step))) })
        }
    }
}
