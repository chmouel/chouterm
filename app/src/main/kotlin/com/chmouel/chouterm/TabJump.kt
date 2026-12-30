package com.chmouel.chouterm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal const val stack = "M2 7L12 2L22 7L12 12Z M2 12L12 17L22 12 M2 17L12 22L22 17"
internal const val search = "M17 10A7 7 0 1 1 3 10A7 7 0 1 1 17 10 M15 15L21 21"
internal const val robot = "M4 7H20V20H4Z M12 3V7 M9 12V14 M15 12V14 M2 12V15 M22 12V15"
private const val terminal = "M4 5L11 12L4 19 M12 19H21"

private data class RenameTarget(val spaceId: String, val tabId: String?, val current: String)

@Composable
internal fun TabJump(model: TerminalModel, tabs: List<TerminalSession>, session: TerminalSession, dismiss: () -> Unit) {
    val layout = session.layout.collectAsState().value
    val shells = if (session.host.core) emptyList() else tabs.sortedByDescending { it === session }
    val colors = MaterialTheme.colorScheme
    val list = rememberLazyListState()
    val query = rememberTextFieldState()
    val filter = query.text.toString().trim()
    var agents by remember { mutableStateOf(false) }
    var renaming by remember(session, layout?.channel, layout?.version) { mutableStateOf<RenameTarget?>(null) }
    val library by model.library.collectAsState()
    val collapsed = library.hosts.find { it.id == session.host.id }?.collapsedWorkspaces.orEmpty()
    val spaces = remember(layout) { layout?.spaces.orEmpty().sortedByDescending { it.id == layout?.space } }
    val sharedSpaces = remember(spaces) { spaces.filter { it.shared }.mapTo(mutableSetOf()) { it.id } }
    val all = remember(spaces) { spaces.flatMap { it.destinations } }
    val workers = remember(all) { all.filter { it.pane.agent != null }.sortedByDescending { it.pane.status == "blocked" } }
    LaunchedEffect(filter, agents) { list.scrollToItem(0) }

    fun open(shell: TerminalSession) {
        if (session !== model.selected.value || shell !in model.tabs.value) return
        dismiss()
        model.select(shell)
    }

    fun jump(item: Destination) {
        if (layout == null || session !in model.tabs.value || session !== model.selected.value) return
        if (!session.selectPane(item.focus, layout)) return
        dismiss()
    }

    FullScreen(dismiss) {
        BackHandler(query.text.isNotEmpty()) { query.clearText() }
        Surface(Modifier.fillMaxSize(), color = colors.surface) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp).heightIn(min = 60.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) { Glyph(R.drawable.ic_close, "Close") }
                    Text("Workspaces", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold)
                    Row(Modifier.widthIn(max = 144.dp).background(colors.surfaceContainerHigh, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(9.dp).background(hostColors[session.host.color], CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text(session.host.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (layout?.canCreateWorkspace == true) {
                        Spacer(Modifier.width(4.dp))
                        CreateMenu(session, layout) { action, name ->
                            if (session === model.selected.value && session in model.tabs.value &&
                                session.coreAction(action, layout, name)) dismiss()
                        }
                    } else if (!session.host.core && session.canInput) {
                        IconButton(onClick = {
                            if (session === model.selected.value && session.canInput) {
                                dismiss()
                                model.navigate(session, "new_tab")
                            }
                        }) { Glyph(R.drawable.ic_add, "New SSH shell") }
                    }
                }
                JumpSearch(query, if (layout == null) "Search shells" else "Search workspaces, tabs, agents")
                if (layout != null && filter.isEmpty()) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        .background(colors.surfaceContainer, CircleShape).padding(4.dp)) {
                        Segment("Workspaces", !agents, false) { agents = false }
                        Segment("Agents  ·  ${workers.size}", agents, workers.any { it.pane.status == "blocked" }) { agents = true }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val current = layout?.focus
                    val searching = filter.isNotEmpty()
                    val showAgents = agents && !searching && layout != null
                    val visibleShells = shells.filter {
                        tabs.shellTitle(it).contains(filter, true) || it.host.name.contains(filter, true) ||
                            it.host.endpoint.contains(filter, true)
                    }
                    if (searching || showAgents) {
                        if (searching && layout != null) {
                            for (space in spaces.filter { it.title.contains(filter, ignoreCase = true) }) {
                                val active = layout.space == space.id
                                val resume = space.resume(if (active) current else session.lastFocus[space.id])
                                val canRename = session.canInput && space.shared
                                item(key = "match:" + space.id) {
                                    WorkspaceRow(space, resume, active, false, { jump(resume) },
                                        rename = if (canRename) ({ renaming = RenameTarget(space.id, null, space.title) }) else null)
                                }
                            }
                        }
                        val results = if (showAgents) workers else all.filter { it.matches(filter) }
                        if (results.isEmpty() && (showAgents || visibleShells.isEmpty())) {
                            item {
                                Column(Modifier.fillMaxWidth().padding(vertical = 44.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally) {
                                    KeyIcon(if (showAgents) robot else search, null, 36.dp, colors.primary)
                                    Spacer(Modifier.height(12.dp))
                                    Text(if (showAgents) "No live agents" else "No matches", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                        items(results, key = { "pane:" + it.focus.encode() }) { item ->
                            val canRename = session.canInput && item.focus.space in sharedSpaces
                            DestinationRow(item, current == item.focus, true,
                                rename = if (canRename) ({ renaming = RenameTarget(item.focus.space, item.tab.id, item.tab.title) }) else null) {
                                jump(item)
                            }
                        }
                    } else if (layout != null) {
                        if (spaces.isEmpty() && visibleShells.isEmpty()) {
                            item { Text("No live workspaces", Modifier.padding(16.dp), color = colors.onSurfaceVariant) }
                        }
                        for (space in spaces) {
                            val active = layout.space == space.id
                            val resume = space.resume(if (active) current else session.lastFocus[space.id])
                            val show = space.id !in collapsed
                            val canRename = session.canInput && space.shared
                            item(key = "space:" + space.id) {
                                WorkspaceRow(space, resume, active, show, { jump(resume) },
                                    toggle = { model.toggleWorkspace(session.host.id, space.id) },
                                    rename = if (canRename) ({ renaming = RenameTarget(space.id, null, space.title) }) else null)
                            }
                            if (show) {
                                items(space.destinations, key = { "pane:" + it.focus.encode() }) { item ->
                                    Column(Modifier.padding(start = 16.dp)) {
                                        if (item.tab.panes.size > 1 && item.pane == item.tab.panes.first()) {
                                            Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically) {
                                                Text(item.tab.title, Modifier.weight(1f),
                                                    style = MaterialTheme.typography.labelLarge, color = colors.primary,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                if (canRename) IconButton(
                                                    onClick = { renaming = RenameTarget(space.id, item.tab.id, item.tab.title) },
                                                    modifier = Modifier.size(36.dp),
                                                ) {
                                                    Glyph(R.drawable.ic_edit, "Rename ${item.tab.title}", Modifier.size(18.dp))
                                                }
                                            }
                                        }
                                        DestinationRow(item, current == item.focus, false,
                                            rename = if (canRename && item.tab.panes.size == 1) ({
                                                renaming = RenameTarget(space.id, item.tab.id, item.tab.title)
                                            }) else null) { jump(item) }
                                    }
                                }
                            }
                        }
                    }
                    if (!showAgents && visibleShells.isNotEmpty()) {
                        item {
                            Text("SSH shells", Modifier.padding(start = 6.dp, top = 10.dp), style = MaterialTheme.typography.titleSmall,
                                color = colors.onSurfaceVariant)
                        }
                        items(visibleShells, key = { it.id }) { shell ->
                            val status by shell.state.collectAsState()
                            JumpRow(tabs.shellTitle(shell), if (status is ShellState.Ended) "Disconnected" else shell.host.endpoint,
                                terminal, shell === session, null, hostColors[shell.host.color], { open(shell) })
                        }
                    }
                }
            }
        }
        val target = renaming
        if (target != null && layout != null) {
            RenameDialog(
                title = if (target.tabId == null) "Rename workspace" else "Rename tab",
                label = if (target.tabId == null) "Workspace name" else "Tab name",
                initial = target.current,
                dismiss = { renaming = null },
            ) { next ->
                renaming = null
                if (session === model.selected.value && session in model.tabs.value) {
                    session.rename(layout, target.spaceId, next, target.tabId)
                }
            }
        }
    }
}

@Composable
private fun RenameDialog(title: String, label: String, initial: String, dismiss: () -> Unit, save: (String) -> Unit) {
    var name by remember(initial) { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val trimmed = name.trim()
    val ready = trimmed.isNotEmpty() && trimmed != initial
    fun submit() {
        if (ready) save(trimmed)
    }
    AlertDialog(
        onDismissRequest = dismiss,
        icon = { Glyph(R.drawable.ic_edit, null, Modifier.size(24.dp)) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { if (it.length <= 160 && it.none(Char::isISOControl)) name = it },
                    Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    label = { Text(label) })
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = {
            Button(enabled = ready, onClick = { submit() }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun CreateMenu(session: TerminalSession, layout: CoreLayout, create: (String, String?) -> Unit) {
    var menu by remember(session, layout.channel, layout.version) { mutableStateOf(false) }
    var naming by remember(session, layout.channel, layout.version) { mutableStateOf(false) }
    val canAddTab = layout.shared && layout.focus != null
    Box {
        FilledTonalIconButton(onClick = { if (canAddTab) menu = true else naming = true }) {
            Glyph(R.drawable.ic_add, if (canAddTab) "Create" else "New workspace")
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("New tab") }, leadingIcon = { KeyIcon(terminal, null) },
                onClick = {
                    menu = false
                    create("new_tab", null)
                })
            DropdownMenuItem(text = { Text("New workspace") }, leadingIcon = { KeyIcon(stack, null) },
                onClick = {
                    menu = false
                    naming = true
                })
        }
    }
    if (naming) NewWorkspace(session.host.name, layout, { naming = false }) { create("new_workspace", it) }
}

@Composable
internal fun NewWorkspace(host: String, layout: CoreLayout, dismiss: () -> Unit, create: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    fun submit() {
        if (name.isNotBlank()) create(name.trim())
    }
    AlertDialog(
        onDismissRequest = dismiss,
        icon = { KeyIcon(stack, null, 24.dp) },
        title = { Text("New workspace") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (layout.focus == null) "Open a shell on $host."
                    else "Open a shell in the current directory on $host.")
                OutlinedTextField(name, { if (it.length <= 160 && it.none(Char::isISOControl)) name = it },
                    Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    label = { Text("Workspace name") })
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = {
            Button(enabled = name.isNotBlank(), onClick = { submit() }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun JumpSearch(query: TextFieldState, hint: String) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(query, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .semantics { contentDescription = "Search" }.background(colors.surfaceContainerHigh, CircleShape),
        lineLimits = TextFieldLineLimits.SingleLine, cursorBrush = SolidColor(colors.primary),
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface), decorator = { field ->
        Row(Modifier.heightIn(min = 54.dp).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            KeyIcon(search, null, 22.dp, colors.onSurfaceVariant)
            Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                if (query.text.isEmpty()) Text(hint, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
            if (query.text.isNotEmpty()) IconButton(onClick = { query.clearText() }) { Glyph(R.drawable.ic_close, "Clear search") }
        }
    })
}

@Composable
private fun RowScope.Segment(label: String, active: Boolean, attention: Boolean, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.weight(1f).clip(CircleShape).background(if (active) colors.primary else Color.Transparent)
        .semantics { selected = active }.clickable(onClick = click).heightIn(min = 42.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (active) colors.onPrimary else colors.onSurfaceVariant)
        if (attention && !active) Box(Modifier.padding(start = 6.dp).size(7.dp).background(colors.error, CircleShape))
    }
}

@Composable
private fun WorkspaceRow(space: CoreSpace, resume: Destination, active: Boolean, expanded: Boolean,
    open: () -> Unit, toggle: (() -> Unit)? = null, rename: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val count = space.tabs.size
    val attention = space.destinations.count { it.pane.attention }
    val subtitle = "$count " + (if (count == 1) "tab" else "tabs") + "  ·  " + resume.tab.title
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
        .background(if (active) colors.primaryContainer else colors.surfaceContainer),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics { selected = active }.clickable(onClick = open)
            .padding(start = 14.dp, end = 8.dp, top = 16.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).background(if (active) colors.primary else colors.surfaceContainerHighest, CircleShape),
                contentAlignment = Alignment.Center) {
                KeyIcon(stack, null, 24.dp, if (active) colors.onPrimary else colors.primary)
            }
            Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(space.title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (active) Glyph(R.drawable.ic_check, "Current workspace", Modifier.padding(start = 6.dp).size(18.dp))
                }
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val marks = remember(space) {
                space.destinations.mapNotNull { agentMark(it.pane.agent) }.distinct().take(3)
            }
            marks.forEach { AgentIcon(it, Modifier.padding(start = 6.dp).size(18.dp)) }
            if (attention > 0) Text(attention.toString(), Modifier.background(colors.errorContainer, CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp).semantics { contentDescription = "$attention need attention" },
                style = MaterialTheme.typography.labelMedium, color = colors.onErrorContainer)
        }
        if (rename != null) {
            IconButton(onClick = rename, modifier = Modifier.size(40.dp)) {
                Glyph(R.drawable.ic_edit, "Rename ${space.title}", Modifier.size(18.dp))
            }
        }
        if (toggle != null) {
            VerticalDivider(Modifier.height(26.dp), color = colors.outline.copy(alpha = .3f))
            IconButton(onClick = toggle, modifier = Modifier.padding(end = 4.dp).size(48.dp)) {
                Glyph(R.drawable.ic_chevron_right, (if (expanded) "Collapse " else "Expand ") + space.title,
                    Modifier.rotate(if (expanded) 270f else 90f))
            }
        }
    }
}

@Composable
private fun DestinationRow(item: Destination, active: Boolean, context: Boolean,
    rename: (() -> Unit)? = null, open: () -> Unit) {
    val pane = item.pane
    val title = if (item.tab.panes.size > 1) pane.title else item.tab.title
    val subtitle = listOfNotNull(item.workspace.takeIf { context }, item.tab.title.takeIf { context && it != title },
        pane.agent ?: pane.title.takeIf { it != title },
        pane.terminal.takeIf { item.tab.panes.count { it.title == pane.title } > 1 }).distinct().joinToString("  ·  ")
    JumpRow(title, subtitle, if (pane.agent == null) terminal else robot, active, pane.status, null, open,
        agentMark(pane.agent), rename)
}

@Composable
private fun JumpRow(title: String, subtitle: String, icon: String, active: Boolean, status: String?,
    hostColor: Color?, open: () -> Unit, mark: AgentMark? = null, rename: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(if (active) colors.secondaryContainer else colors.surfaceContainerLow)
        .semantics { selected = active }.clickable(onClick = open).heightIn(min = 56.dp)
        .padding(start = 14.dp, end = if (rename != null) 4.dp else 14.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (hostColor != null) Box(Modifier.size(10.dp).background(hostColor, CircleShape))
        else if (mark != null) AgentIcon(mark, Modifier.size(20.dp), describe = false)
        else KeyIcon(icon, null, 20.dp, colors.primary)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (status != null && status != "unknown") {
            val blocked = status == "blocked"
            Text(status.replaceFirstChar { it.uppercase() }, Modifier.background(
                if (blocked) colors.errorContainer else colors.surfaceContainerHighest, CircleShape)
                .padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
                color = if (blocked) colors.onErrorContainer else colors.onSurfaceVariant)
        }
        if (active) Glyph(R.drawable.ic_check, "Current terminal", Modifier.padding(start = 6.dp).size(18.dp))
        if (rename != null) {
            IconButton(onClick = rename, modifier = Modifier.size(40.dp)) {
                Glyph(R.drawable.ic_edit, "Rename $title", Modifier.size(18.dp))
            }
        }
    }
}
