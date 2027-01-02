package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal val gitMono = FontFamily(Font(R.font.jetbrains_mono_nerd_regular))
internal val ColorScheme.addition get() = if (surface.luminance() > .5f) Color(0xff176c42) else Color(0xff82dca7)
internal val ColorScheme.deletion get() = if (surface.luminance() > .5f) Color(0xffaf313c) else Color(0xffff9898)

@Composable
internal fun GitChangesSheet(session: TerminalSession, directory: String?, resumed: Boolean,
    summary: (String?) -> Unit, dismiss: () -> Unit) {
    var manual by remember { mutableStateOf<String?>(null) }
    val cwd = directory ?: manual
    val reader = remember(cwd) { cwd?.let { GitReader(it, session.inputTarget()) } }
    var changes by remember(reader) { mutableStateOf<GitChanges?>(null) }
    var error by remember(reader) { mutableStateOf<String?>(null) }
    var selected by remember(reader) { mutableStateOf<Int?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(reader, selected, resumed, refresh) {
        if (reader == null || !resumed || selected != null) return@LaunchedEffect
        while (true) {
            try {
                val result = reader.changes()
                changes = result
                error = null
                summary(if (manual == null) "${result.branch} · ${fileCount(result.count)}" else null)
            } catch (e: GitFailure) {
                changes = null
                error = e.message
                summary(null)
            }
            refreshing = false
            delay(10_000)
        }
    }
    ChangesSheet(changes, error, refreshing, { refreshing = true; refresh++ }, dismiss,
        if (directory == null) { path -> manual = path } else null, { selected = it })
    val repo = changes
    val index = selected
    if (repo != null && reader != null && index != null) {
        FullScreen({ selected = null }) {
            GitDiffViewer(repo, index, resumed, reader::diff) { selected = null }
        }
    }
}

private fun fileCount(count: Int) = if (count == 1) "1 file" else "$count files"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChangesSheet(changes: GitChanges?, error: String?, refreshing: Boolean, refresh: () -> Unit,
    dismiss: () -> Unit, setDirectory: ((String) -> Unit)?, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = sheet, containerColor = colors.surfaceContainerLow,
        dragHandle = null) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(if (expanded) 1f else .86f)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(top = 12.dp)) {
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(changes?.name ?: "Git Changes", style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (changes != null) Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        KeyIcon(keyIcon("branch")!!, null, 14.dp, colors.primary)
                        Text(changes.branch, color = colors.primary, fontFamily = gitMono,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                }
                IconButton(refresh, enabled = !refreshing && (changes != null || error != null)) {
                    KeyIcon(keyIcon("refresh")!!, "Refresh changes", 20.dp)
                }
                IconButton({ expanded = !expanded }) {
                    KeyIcon(if (expanded) "M5 9L12 16L19 9" else "M5 15L12 8L19 15",
                        if (expanded) "Collapse" else "Expand", 20.dp)
                }
                IconButton(dismiss) { Glyph(R.drawable.ic_close, "Close") }
            }
            if (changes != null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(fileCount(changes.count) + " changed", Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge)
                    if (changes.partial) Text("Partial totals  ", style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                    ChangeCounts(changes.totals)
                }
            }
            if (setDirectory != null && changes == null) {
                var path by remember { mutableStateOf("") }
                Column(Modifier.padding(16.dp)) {
                    Text("This shell hasn’t reported its working directory. Enter a path on the host.",
                        style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(path, { path = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                        label = { Text("Working directory") }, singleLine = true,
                        trailingIcon = {
                            TextButton({ directoryPath(path)?.let(setDirectory) },
                                enabled = directoryPath(path) != null) { Text("Open") }
                        })
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            PullToRefreshBox(refreshing, refresh, Modifier.fillMaxSize(), enabled = changes != null || error != null) {
                LazyColumn(Modifier.fillMaxSize()) {
                    if (changes == null || changes.files.isEmpty()) {
                        item {
                            val message = error ?: when {
                                changes != null -> "Working tree clean"
                                setDirectory == null -> "Reading changes…"
                                else -> ""
                            }
                            Text(message, Modifier.padding(16.dp), color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        var offset = 0
                        for ((group, files) in changes.files.groupBy { it.group }) {
                            val first = offset
                            item(key = group) {
                                Row(Modifier.fillMaxWidth().background(colors.surfaceContainer)
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(group.name, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                                    Text(files.size.toString(), style = MaterialTheme.typography.labelLarge,
                                        color = colors.onSurfaceVariant)
                                }
                            }
                            itemsIndexed(files, key = { _, file -> "$group/${file.path}" }) { index, file ->
                                ChangeRow(file) { select(first + index) }
                            }
                            offset += files.size
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChangeRow(file: GitFile, select: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        file.group == GitGroup.Conflicts || file.status == "D" -> colors.deletion
        file.status == "A" || file.status == "?" -> colors.addition
        else -> colors.tertiary
    }
    Row(Modifier.fillMaxWidth().clickable(onClick = select).heightIn(min = 48.dp)
        .padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(file.status, Modifier.width(28.dp), fontFamily = gitMono, color = tint,
            style = MaterialTheme.typography.labelLarge)
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val detail = file.from?.let { old ->
                if (old.substringBeforeLast('/', "") == file.folder) "From $old"
                else "$old → ${file.folder.ifEmpty { "." }}"
            } ?: file.folder
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        ChangeCounts(file.counts)
    }
}

@Composable
internal fun ChangeCounts(counts: GitCounts?) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium.copy(fontFamily = gitMono)
    if (counts == null || counts.binary) {
        Text(if (counts == null) "—" else "Binary", style = style, color = colors.onSurfaceVariant)
    } else {
        Text("+${counts.added}", style = style, color = colors.addition)
        Text("−${counts.removed}", Modifier.padding(start = 10.dp), style = style, color = colors.deletion)
    }
}
