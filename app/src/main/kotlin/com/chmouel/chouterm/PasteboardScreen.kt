package com.chmouel.chouterm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val pinIcon = "M8 3H16L15 10L19 14V16H5V14L9 10Z M12 16V22"

@Composable
internal fun PasteboardScreen(board: Pasteboard, canPaste: Boolean, dismiss: () -> Unit,
    sendToAgent: ((String) -> Unit)?,
    paste: (String, (() -> Unit) -> Unit) -> Unit) {
    val entries by board.entries.collectAsState()
    val loading by board.loading.collectAsState()
    val error by board.error.collectAsState()
    var query by remember { mutableStateOf("") }
    var opened by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<PasteboardEntry?>(null) }
    var results by remember { mutableStateOf<List<PasteboardResult>>(emptyList()) }
    var searchedQuery by remember { mutableStateOf<String?>(null) }
    var searching by remember(entries, query) { mutableStateOf(true) }
    LaunchedEffect(entries, query) {
        if (query.isNotEmpty() && query != searchedQuery) delay(100)
        results = withContext(Dispatchers.Default) { pasteboardResults(entries, query) }
        searchedQuery = query
        searching = false
    }
    var confirming by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    fun requestPaste(entry: PasteboardEntry) {
        if (canPaste) paste(entry.text) { send -> confirming = entry.text to send }
        else opened = entry.id
    }
    LaunchedEffect(canPaste) { if (!canPaste) confirming = null }
    val context = LocalContext.current
    val selected = entries.firstOrNull { it.id == opened }
    val colors = MaterialTheme.colorScheme
    val list = rememberLazyListState()
    LaunchedEffect(query) { list.scrollToItem(0) }

    FullScreen(dismiss, secure = true) {
        val focus = LocalFocusManager.current
        LaunchedEffect(list.isScrollInProgress) { if (list.isScrollInProgress) focus.clearFocus() }
        BackHandler(query.isNotEmpty() && selected == null) { query = "" }
        BackHandler(selected != null) { opened = null }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { if (selected != null) opened = null else dismiss() }) {
                        Glyph(if (selected != null) R.drawable.ic_arrow_back else R.drawable.ic_close,
                            if (selected != null) "Back to pasteboard" else "Close pasteboard")
                    }
                    Text(if (selected == null) "Pasteboard" else "Clipboard entry", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    if (selected != null) {
                        PasteboardPin(selected) { board.pin(selected.id, !selected.pinned) }
                        EntryMenu(selected, copy = { context.copyToClipboard(selected.text, board = board) },
                            inspect = null, delete = { deleting = selected })
                    }
                }
                if (error != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(error!!, Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = board::retry) { Text("Retry") }
                    }
                }
                if (!canPaste) Text("The original pane changed or disconnected. Reopen Pasteboard from a connected pane to paste.",
                    Modifier.padding(16.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                if (selected != null) {
                    Text(remember(selected.text) { pasteboardSize(selected.text) }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    PasteboardText(selected.text, query, Modifier.weight(1f).fillMaxWidth())
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (sendToAgent != null) OutlinedButton(onClick = { sendToAgent(selected.text) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("Send to agent")
                        }
                        Button(onClick = { requestPaste(selected) }, enabled = canPaste, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("Paste into terminal")
                        }
                    }
                } else {
                    OutlinedTextField(query, { query = it.take(4096) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        label = { Text("Search pasteboard") }, placeholder = { Text("Text, commands, or multiple lines") },
                        minLines = 1, maxLines = 3,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                        leadingIcon = { KeyIcon(search, null, 22.dp) },
                        trailingIcon = if (query.isNotEmpty()) {
                            { IconButton(onClick = { query = "" }) { Glyph(R.drawable.ic_close, "Clear search") } }
                        } else null)
                    Text(when {
                        loading -> "Loading pasteboard…"
                        searching -> "Searching…"
                        query.isNotEmpty() -> "${results.size} matching ${if (results.size == 1) "entry" else "entries"}"
                        else -> "Tap to paste · Saved encrypted on this device"
                    }, Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (!loading && !searching && results.isEmpty()) {
                        Column(Modifier.fillMaxWidth().weight(1f).padding(32.dp),
                            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                            KeyIcon(keyIcon("pasteboard")!!, null, 36.dp, colors.onSurfaceVariant)
                            Text(if (query.isEmpty()) "Your copied text, kept here" else "No matching entries",
                                Modifier.padding(top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
                            Text(if (query.isEmpty()) "Copy text in ChouTerm to save it. Pin entries to keep them beyond the latest 100 copies."
                                else "Search checks the full text, including line breaks.",
                                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list,
                            contentPadding = PaddingValues(bottom = 16.dp)) {
                            for ((pinned, group) in results.groupBy { it.entry.pinned }) {
                                item(key = if (pinned) "pinned" else "recent") {
                                    Text("${if (pinned) "Pinned" else "Recent"} · ${group.size}",
                                        Modifier.fillMaxWidth().semantics { heading() }.background(colors.surfaceContainerLow)
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                                }
                                items(group, key = { it.entry.id }) { result ->
                                    val entry = result.entry
                                    Column(Modifier.fillMaxWidth().background(if (entry.pinned) colors.surfaceContainerLow else colors.surface)) {
                                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Text(result.summary, Modifier.weight(1f),
                                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                            PasteboardPin(entry) { board.pin(entry.id, !entry.pinned) }
                                        EntryMenu(entry, copy = { context.copyToClipboard(entry.text, board = board) },
                                                inspect = { opened = entry.id }, delete = { deleting = entry })
                                        }
                                        val snippet = result.snippet
                                        val highlight = SpanStyle(background = colors.secondaryContainer, color = colors.onSecondaryContainer)
                                        val content = remember(result, highlight) {
                                            buildAnnotatedString {
                                                append(snippet)
                                                for (range in result.highlights) addStyle(highlight, range.first, range.last + 1)
                                            }
                                        }
                                        Text(content, Modifier.fillMaxWidth().clickable(onClickLabel = if (canPaste) "Paste entry" else "View full text") { requestPaste(entry) }
                                            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 5, overflow = TextOverflow.Ellipsis)
                                        Row(Modifier.padding(start = 4.dp)) {
                                            TextButton(onClick = { opened = entry.id }) { Text("View full text") }
                                            if (sendToAgent != null) TextButton(onClick = { sendToAgent(entry.text) }) {
                                                Text("Send to agent")
                                            }
                                        }
                                        HorizontalDivider(color = colors.outlineVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        confirming?.let { (text, send) ->
            AlertDialog(onDismissRequest = { confirming = null }, title = { Text(remember(text) { requireNotNull(pasteConfirmation(text, always = true)) }) },
                text = {
                    Column {
                        Text(remember(text) { pasteboardSize(text) }, style = MaterialTheme.typography.labelMedium)
                        PasteboardText(text, "", Modifier.fillMaxWidth().height(280.dp))
                    }
                },
                confirmButton = { TextButton(enabled = canPaste, onClick = { confirming = null; send() }) { Text("Paste") } },
                dismissButton = { TextButton(onClick = { confirming = null }) { Text("Cancel") } })
        }
        deleting?.let { entry ->
            AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete clipboard entry?") },
                text = { Text(if (entry.pinned) "This pinned entry will be removed from the pasteboard."
                    else "This entry will be removed from the pasteboard.") },
                confirmButton = { TextButton(onClick = {
                    board.delete(entry.id)
                    if (opened == entry.id) opened = null
                    deleting = null
                }) { Text("Delete", color = colors.error) } },
                dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } })
        }
    }
}

@Composable
private fun PasteboardPin(entry: PasteboardEntry, click: () -> Unit) {
    IconToggleButton(checked = entry.pinned, onCheckedChange = { click() },
        modifier = Modifier.size(48.dp).semantics { stateDescription = if (entry.pinned) "Pinned" else "Not pinned" }) {
        KeyIcon(pinIcon, if (entry.pinned) "Unpin entry" else "Pin entry", 22.dp,
            if (entry.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EntryMenu(entry: PasteboardEntry, copy: () -> Unit, inspect: (() -> Unit)?, delete: () -> Unit) {
    var expanded by remember(entry.id) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Glyph(R.drawable.ic_more_vert, "Entry actions") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Copy to clipboard") }, leadingIcon = { Glyph(R.drawable.ic_copy, null) },
                onClick = { expanded = false; copy() })
            if (inspect != null) DropdownMenuItem(text = { Text("View full text") },
                onClick = { expanded = false; inspect() })
            DropdownMenuItem(text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Glyph(R.drawable.ic_delete, null) }, onClick = { expanded = false; delete() })
        }
    }
}
