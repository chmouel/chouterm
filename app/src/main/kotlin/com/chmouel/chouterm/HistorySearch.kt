package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val MAX_RESULTS = 1000

// Newest first. Keep offsets into the snapshot so repeated matches on a long line stay cheap.
internal fun historyMatches(text: String, query: String): List<Int> = buildList {
    if (query.isEmpty()) return@buildList
    var end = text.length
    while (end >= query.length && size <= MAX_RESULTS) {
        end = text.lastIndexOf(query, end - query.length, ignoreCase = true)
        if (end < 0) break
        add(end)
    }
}

internal fun String.historySlice(start: Int, end: Int): String {
    val first = if (getOrNull(start)?.isLowSurrogate() == true) start + 1 else start
    val last = if (getOrNull(end - 1)?.isHighSurrogate() == true) end - 1 else end
    return substring(first.coerceAtMost(last), last)
}

@Composable
internal fun HistorySearch(session: TerminalSession, dismiss: () -> Unit) {
    var history by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(session) {
        session.query({ history() }) {
            history = it
            loaded = true
        }
    }
    FullScreen(dismiss) {
        val focus = remember { FocusRequester() }
        var input by remember { mutableStateOf("") }
        val query = input
        val text = history.orEmpty()
        var results by remember(text, query) { mutableStateOf<List<Int>?>(null) }
        var current by remember(text, query) { mutableIntStateOf(0) }
        val list = rememberLazyListState()
        LaunchedEffect(Unit) { focus.requestFocus() }
        LaunchedEffect(query, text) {
            if (query.isEmpty() || text.isEmpty()) return@LaunchedEffect
            delay(150)
            results = withContext(Dispatchers.Default) { historyMatches(text, query) }
        }
        val matches = results.orEmpty()
        val count = minOf(matches.size, MAX_RESULTS)
        LaunchedEffect(current, count, query) {
            if (count > 0 && list.layoutInfo.visibleItemsInfo.none { item ->
                    item.index == current && item.offset >= 0 &&
                        item.offset + item.size <= list.layoutInfo.viewportEndOffset
                }) list.scrollToItem(current)
        }
        val colors = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) { Glyph(R.drawable.ic_arrow_back, "Back") }
                    OutlinedTextField(query, { input = it.historySlice(0, minOf(it.length, 128)) }, singleLine = true,
                        label = { Text("Search history") },
                        modifier = Modifier.weight(1f).padding(end = 16.dp).focusRequester(focus))
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        !loaded -> "Loading…"
                        history == null -> "History unavailable"
                        text.isEmpty() -> "No history"
                        query.isEmpty() -> "Current pane · up to 8 MiB"
                        results == null -> "Searching…"
                        count == 0 -> "No matches"
                        matches.size > count -> "${current + 1} of latest $count"
                        else -> "${current + 1} of $count"
                    }, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    TextButton({ current = (current + count - 1) % count }, enabled = count > 1) { Text("Previous") }
                    TextButton({ current = (current + 1) % count }, enabled = count > 1) { Text("Next") }
                }
                val mono = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_regular)) }
                LazyColumn(state = list) {
                    itemsIndexed(matches.take(count)) { index, start ->
                        val end = start + query.length
                        val left = text.historySlice(maxOf(start - 90, 0), start).substringAfterLast('\n')
                        val right = text.historySlice(end, minOf(end + 90, text.length)).substringBefore('\n')
                        SelectionContainer {
                            Text(buildAnnotatedString {
                                append(left)
                                append(text, start, end)
                                addStyle(SpanStyle(color = colors.onPrimary, background = colors.primary),
                                    left.length, length)
                                append(right)
                            }, fontFamily = mono, style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.fillMaxWidth()
                                    .background(if (index == current) colors.surfaceContainerHigh else colors.surface)
                                    .clickable { current = index }.padding(16.dp))
                        }
                    }
                }
            }
        }
    }
}
