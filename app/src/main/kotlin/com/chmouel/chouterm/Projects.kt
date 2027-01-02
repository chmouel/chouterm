package com.chmouel.chouterm

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId

internal fun validProjectsDirectory(path: String) = path.isEmpty() || path == "~" ||
    ((path.startsWith('/') || path.startsWith("~/")) && directoryPath(path.removePrefix("~")) != null)

internal data class ProjectList(
    val projects: List<Project>? = null,
    val scanningSession: Long? = null,
    val failed: Boolean = false,
)

internal enum class ProjectSort(val label: String) {
    Recent("Recent"), Alphabetical("A–Z"), Git("Last commit");

    fun order(projects: List<Project>, recent: List<String>): List<Project> {
        val byPath = compareBy(String.CASE_INSENSITIVE_ORDER, Project::relative).thenBy { it.relative }
        val comparator = when (this) {
            Recent -> {
                val rank = recent.withIndex().associate { it.value to it.index }
                compareBy<Project> { rank[it.path] ?: Int.MAX_VALUE }.then(byPath)
            }
            Alphabetical -> byPath
            Git -> compareByDescending<Project> { it.committed }.then(byPath)
        }
        return projects.sortedWith(comparator)
    }
}

internal data class Project(val path: String, val relative: String, val remote: String, val committed: Long? = null) {
    val name = remote.ifEmpty { path }.substringAfterLast('/').trim()

    fun existing(layout: CoreLayout): CoreSpace? =
        layout.spaces.find { it.folder == path }
            ?: layout.spaces.find { space -> space.destinations.any { it.pane.cwd == path } }
            ?: layout.spaces.find { it.folder == null && it.title.equals(name, ignoreCase = true) }
}

internal fun decodeProjects(bytes: ByteArray): List<Project>? {
    val fields = bytes.decodeToString().split('\u0000')
    // A final empty record distinguishes an empty directory from an interrupted scan.
    if (fields.size < 3 || fields.size % 3 != 0 || fields.last().isNotEmpty() ||
        fields[fields.lastIndex - 1].isNotEmpty()) return null
    val root = fields.first()
    if (!root.startsWith('/') || directoryPath(root) == null || '\uFFFD' in root) return null
    return (1 until fields.size - 2 step 3).mapNotNull { i ->
        val dir = fields[i]
        val relative = dir.removePrefix("./")
        if (dir != "." && (!dir.startsWith("./") ||
            relative.split('/').any { it.isEmpty() || it == "." || it == ".." })) return@mapNotNull null
        val path = if (dir == ".") root else root.trimEnd('/') + "/" + relative
        if (directoryPath(path) == null || '\uFFFD' in path) return@mapNotNull null
        val remote = fields[i + 1].trimStart('/').takeIf {
            '/' in it && it.all { c -> c.isLetterOrDigit() || c in "-._/" }
        }.orEmpty()
        val committed = fields[i + 2].toLongOrNull()?.takeIf { it in 0..253402300799L }
        Project(path, if (dir == ".") root.substringAfterLast('/') else relative, remote, committed)
    }.distinctBy { it.path }
}

internal fun Set<String>.availableName(base: String, limit: Int, alreadyOpen: Boolean = false): String {
    val name = base.take(limit)
    if (!alreadyOpen && name.lowercase() !in this) return name
    var number = 2
    while (true) {
        val suffix = "-$number"
        val candidate = name.take(limit - suffix.length) + suffix
        if (candidate.lowercase() !in this) return candidate
        number++
    }
}

@Composable
internal fun NewWorkspace(model: TerminalModel, session: TerminalSession, layout: CoreLayout,
    dismiss: () -> Unit, done: () -> Unit = dismiss) {
    val host = session.host
    val limit = if (host.rex) 128 else 160
    var picking by remember { mutableStateOf(host.projectsDirectory.isNotEmpty()) }
    var project by remember { mutableStateOf<Project?>(null) }
    val cwd = if (host.rex) null else layout.current?.destinations?.find { it.focus == layout.focus }?.pane?.cwd
    val directoryName = cwd?.trimEnd('/')?.substringAfterLast('/')?.trim()?.ifEmpty { null }
    if (picking) {
        ProjectPicker(model, session, directoryName, dismiss) {
            project = it
            picking = false
        }
        return
    }

    val names = remember(layout.spaces, layout.version) { layout.workspaceNames() }
    val selected = project
    val existing = selected?.existing(layout)
    var name by remember {
        val suggestion = names.availableName(selected?.name ?: directoryName.orEmpty(), limit, existing != null)
        mutableStateOf(TextFieldValue(suggestion, TextRange(0, suggestion.length)))
    }
    val focus = remember { FocusRequester() }
    val requested = name.text.trim()
    val available = names.availableName(requested, limit)
    val match = existing ?: layout.spaces.find { it.title.equals(requested, ignoreCase = true) }
    fun current() = session === model.selected.value && session in model.tabs.value
    fun opened() {
        if (selected != null) model.usedProject(host.id, selected.path)
        done()
    }
    fun submit() {
        if (requested.isNotEmpty() && current() &&
            session.coreAction("new_workspace", layout, available, selected?.path)) opened()
    }
    AlertDialog(
        onDismissRequest = dismiss,
        icon = { KeyIcon(stack, null, 24.dp) },
        title = { Text("New workspace") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (host.projectsDirectory.isNotEmpty()) {
                    TextButton(onClick = { picking = true }) { Text(selected?.path ?: "Choose a Git project") }
                }
                if (selected == null) Text(if (layout.focus == null || host.rex) "Open a shell on ${host.name}."
                    else "Open a shell in the current directory on ${host.name}.")
                if (match != null) {
                    TextButton(onClick = {
                        val last = match.resume(session.lastFocus[match.id])
                        val target = if (selected == null || last.pane.cwd == selected.path) last
                            else match.destinations.find { it.pane.cwd == selected.path } ?: last
                        if (current() && session.selectPane(target.focus, layout)) {
                            if (existing != null) opened() else done()
                        }
                    }) { Text("Jump to ${match.title}") }
                }
                OutlinedTextField(name, { if (it.text.length <= limit && it.text.none(Char::isISOControl)) name = it },
                    Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    label = { Text("Workspace name") })
                if (requested != available) Text("Name taken. Create as $available.")
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = {
            Button(enabled = requested.isNotEmpty(), onClick = { submit() }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ProjectPicker(model: TerminalModel, session: TerminalSession, directoryName: String?,
    dismiss: () -> Unit, choose: (Project?) -> Unit) {
    val root = session.host.projectsDirectory
    val query = rememberTextFieldState()
    val filter = query.text.toString().trim()
    val list by model.projectList(session.host.id).collectAsState()
    val projects = list.projects
    val loading = list.scanningSession != null
    LaunchedEffect(session) { model.loadProjects(session) }
    val library by model.library.collectAsState()
    val host = library.hosts.find { it.id == session.host.id } ?: session.host
    val sort = host.projectSort
    val ordered = remember(projects, sort, host.recentProjects) {
        sort.order(projects.orEmpty(), host.recentProjects)
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(sort, filter) { scroll.scrollToItem(0) }
    val visible = remember(ordered, filter) {
        ordered.filter { it.relative.contains(filter, true) || it.remote.contains(filter, true) }
    }
    FullScreen(dismiss) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp).heightIn(min = 60.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) { Glyph(R.drawable.ic_close, "Close") }
                    Text("New workspace", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    IconButton(enabled = !loading, onClick = { model.loadProjects(session, refresh = true) }) {
                        KeyIcon(keyIcon("refresh")!!, "Refresh projects", 24.dp)
                    }
                }
                Text("${session.host.name} · $root", Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodyMedium)
                JumpSearch(query, "Search projects or owners")
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (order in ProjectSort.entries) {
                        FilterChip(selected = sort == order, onClick = { model.sortProjects(host.id, order) },
                            label = { Text(order.label) })
                    }
                }
                TextButton(onClick = { choose(null) }, Modifier.padding(horizontal = 8.dp)) {
                    Text(if (directoryName == null) "Continue without a project" else "Use current directory · $directoryName")
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (list.failed) {
                    Text(if (projects == null) "Couldn’t list projects. Check the directory and Git on this host."
                        else "Refresh failed. Showing the last project list.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error)
                }
                when {
                    projects == null -> Unit
                    visible.isEmpty() -> Text(if (projects.isEmpty()) "No Git projects found" else "No matches",
                        Modifier.padding(16.dp))
                    else -> LazyColumn(Modifier.weight(1f), state = scroll) {
                        items(visible, key = { it.path }) { project ->
                            ListItem(supportingContent = project.remote.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                                trailingContent = {
                                    if (sort == ProjectSort.Git && project.committed != null) {
                                        val date = Instant.ofEpochSecond(project.committed).atZone(ZoneId.systemDefault()).toLocalDate()
                                        Text(date.toString(), style = MaterialTheme.typography.labelSmall)
                                    } else Glyph(R.drawable.ic_chevron_right, null)
                                },
                                modifier = Modifier.clickable { choose(project) }) { Text(project.relative) }
                        }
                    }
                }
            }
        }
    }
}
