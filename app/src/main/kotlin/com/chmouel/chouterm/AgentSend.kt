package com.chmouel.chouterm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

// Line breaks and tabs are ordinary prompt text. Other controls can drive the agent's UI.
internal fun hasRiskyControl(text: String) = text.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }

private fun visibleControls(text: String) = buildString {
    for (c in text.take(4096)) {
        if (c.isISOControl() && c != '\n' && c != '\t') append("\\u").append(c.code.toString(16).padStart(4, '0'))
        else append(c)
    }
    if (text.length > 4096) append("…")
}

private data class AgentGroup(val session: TerminalSession, val agents: List<Destination>)

private data class AgentChoice(val sessionId: Long, val focus: CoreFocus)

private val Destination.blocked get() = pane.status == "blocked"

@Composable
internal fun AgentPicker(model: TerminalModel, current: TerminalSession?, text: String, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val sessions by model.tabs.collectAsState()
    val pending by model.agentSends.collectAsState()
    val candidates = remember(sessions, current) {
        sessions.filter { it.host.core && !it.host.rex }.sortedByDescending { it.host.id == current?.host?.id }
    }
    val flow = remember(candidates) {
        if (candidates.isEmpty()) flowOf(emptyList())
        else combine(candidates.map { session ->
            combine(session.layout, session.state) { _, _ ->
                AgentGroup(session, session.agentTargets().sortedBy { it.blocked })
            }
        }) { groups -> groups.filter { it.agents.isNotEmpty() } }
    }
    val groups by flow.collectAsState(emptyList())
    val query = rememberTextFieldState()
    val filter = query.text.toString().trim()
    val visible = remember(groups, filter) {
        groups.map { group ->
            group.copy(agents = group.agents.filter {
                filter.isEmpty() || it.matches(filter) || group.session.host.name.contains(filter, ignoreCase = true)
            })
        }.filter { it.agents.isNotEmpty() }
    }
    fun busy(session: TerminalSession, item: Destination) = pending.values.any {
        it.sessionId == session.id && it.terminal == item.focus.terminal && it.created == item.focus.created
    }
    val sendable = groups.flatMap { group -> group.agents.filter { !it.blocked && !busy(group.session, it) }.map { group to it } }
    var chosen by remember { mutableStateOf<AgentChoice?>(null) }
    val selection = groups.firstNotNullOfOrNull { group ->
        group.agents.find { AgentChoice(group.session.id, it.focus) == chosen }?.let { group to it }
    }?.takeIf { (group, item) -> !item.blocked && !busy(group.session, item) }
        ?: sendable.singleOrNull()
    val headers = candidates.size > 1 || groups.firstOrNull()?.session?.host?.id != current?.host?.id
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var expanded by remember { mutableStateOf(false) }

    FullScreen(dismiss) {
        BackHandler(query.text.isNotEmpty()) { query.clearText() }
        Surface(Modifier.fillMaxSize(), color = colors.surface) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp).heightIn(min = 60.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) { Glyph(R.drawable.ic_close, "Close") }
                    Text("Send to agent", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                }
                TextPreview(text, expanded = expanded && !keyboard, compact = keyboard) { expanded = !expanded }
                if (groups.size > 1 || groups.sumOf { it.agents.size } > 3) {
                    JumpSearch(query, "Search agents, workspaces, hosts")
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (groups.isEmpty() || visible.isEmpty()) {
                        item {
                            Column(Modifier.fillMaxWidth().padding(vertical = 44.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                KeyIcon(robot, null, 36.dp, colors.primary)
                                Spacer(Modifier.height(12.dp))
                                Text(if (groups.isEmpty()) "No live agents" else "No matches",
                                    style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    } else if (sendable.isEmpty()) {
                        item {
                            Text("Every agent is waiting on a prompt. Answer it before sending text.",
                                Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    }
                    for (group in visible) {
                        val session = group.session
                        if (headers) item(key = "host:${session.id}") {
                            Row(Modifier.padding(start = 6.dp, top = 10.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(10.dp).background(hostColors[session.host.color], CircleShape))
                                Spacer(Modifier.width(8.dp))
                                Text(session.host.name, style = MaterialTheme.typography.titleSmall,
                                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        val focus = if (session === current) session.layout.value?.focus else null
                        items(group.agents, key = { "${session.id}:${it.focus.encode()}" }) { item ->
                            val sending = busy(session, item)
                            AgentRow(item, selected = selection?.second == item && selection.first.session === session,
                                enabled = !item.blocked && !sending, sending = sending, here = item.focus == focus) {
                                chosen = AgentChoice(session.id, item.focus)
                            }
                        }
                    }
                }
                HorizontalDivider(color = colors.outlineVariant)
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Button(onClick = {
                        val (group, item) = selection ?: return@Button
                        model.sendToAgent(group.session, item, text)
                        dismiss()
                    }, enabled = selection != null, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text(selection?.let { "Send to " + agentLabel(it.second) } ?: "Choose an agent",
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text("Pastes the text and presses Enter", Modifier.fillMaxWidth().padding(top = 6.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun TextPreview(text: String, expanded: Boolean, compact: Boolean, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val lines = text.trimEnd('\n', '\r').count { it == '\n' } + 1
    val risky = remember(text) { hasRiskyControl(text) }
    val shown = remember(text) { visibleControls(text) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(16.dp))
        .background(colors.surfaceContainer)
        .clickable(onClickLabel = if (expanded) "Collapse text" else "Show all text", onClick = toggle)
        .padding(horizontal = 14.dp, vertical = 10.dp)) {
        val style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        if (expanded) {
            Box(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) { Text(shown, style = style) }
        } else {
            Text(shown, style = style, maxLines = if (compact) 1 else 3, overflow = TextOverflow.Ellipsis)
        }
        Text((if (lines == 1) "1 line" else "$lines lines") + "  ·  ${text.length} chars",
            Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        if (risky) Text("Contains control characters that can drive the agent's interface",
            Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelMedium, color = colors.error)
    }
}

@Composable
private fun AgentRow(item: Destination, selected: Boolean, enabled: Boolean, sending: Boolean, here: Boolean,
    choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pane = item.pane
    val place = listOfNotNull(item.workspace.takeIf { it.isNotBlank() }, item.tab.title,
        pane.title.takeIf { item.tab.panes.size > 1 && it != item.tab.title }).distinct().joinToString("  ·  ")
    val note = when {
        sending -> "Sending…"
        item.blocked -> "Waiting on prompt  ·  can't send"
        here -> "This pane"
        else -> null
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(if (selected) colors.secondaryContainer else colors.surfaceContainerLow)
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = choose)
        .heightIn(min = 60.dp).padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)
        .alpha(if (enabled) 1f else .55f),
        verticalAlignment = Alignment.CenterVertically) {
        val mark = agentMark(pane.agent)
        if (mark != null) AgentIcon(mark, Modifier.size(22.dp), describe = false)
        else KeyIcon(robot, null, 22.dp, colors.primary)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(pane.agent.orEmpty(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(place, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (note != null) Text(note, style = MaterialTheme.typography.labelMedium,
                color = if (item.blocked) colors.error else colors.primary)
        }
        if (pane.status != "unknown" && !item.blocked) {
            Text(pane.status.replaceFirstChar { it.uppercase() }, Modifier.background(colors.surfaceContainerHighest, CircleShape)
                .padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
        }
        RadioButton(selected = selected, onClick = null, enabled = enabled)
    }
}
