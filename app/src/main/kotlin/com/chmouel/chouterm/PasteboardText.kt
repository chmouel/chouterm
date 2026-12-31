package com.chmouel.chouterm

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun pasteboardMatches(text: String, query: String): List<Int> = buildList {
    if (query.isEmpty()) return@buildList
    var start = text.indexOf(query, ignoreCase = true)
    while (start >= 0) {
        add(start)
        start = text.indexOf(query, start + query.length, ignoreCase = true)
    }
}

internal fun pasteboardSize(text: String): String {
    val lines = text.count { it == '\n' } + 1
    return "$lines ${if (lines == 1) "line" else "lines"} · ${text.toByteArray().size} bytes"
}

internal data class PasteboardResult(val entry: PasteboardEntry, val snippet: String,
    val highlights: List<IntRange>, val summary: String)

internal fun pasteboardResults(entries: List<PasteboardEntry>, query: String) = entries.searchPasteboard(query).map { entry ->
    val matches = pasteboardMatches(entry.text, query)
    val line = if (matches.isEmpty()) 1 else entry.text.take(matches.first()).count { it == '\n' } + 1
    val start = pasteboardSnippetStart(entry.text, query)
    val end = minOf(entry.text.length, start + 800)
    val highlights = matches.asSequence().dropWhile { it + query.length <= start }.takeWhile { it < end }.map { match ->
        val left = pasteboardDisplay(entry.text.historySlice(start, maxOf(start, match))).length + if (start > 0) 2 else 0
        val right = pasteboardDisplay(entry.text.historySlice(start, minOf(end, match + query.length))).length + if (start > 0) 2 else 0
        left until right
    }.toList()
    PasteboardResult(entry, pasteboardSnippet(entry.text, query), highlights, pasteboardSize(entry.text) +
        if (matches.isEmpty()) "" else " · L$line · ${matches.size} ${if (matches.size == 1) "match" else "matches"}")
}

internal data class PasteboardChunk(val start: Int, val end: Int, val line: Int, val continued: Boolean)

// Bound text layout work even when a command contains one very long line.
internal fun pasteboardChunks(text: String): List<PasteboardChunk> = buildList {
    var start = 0
    var line = 1
    var continued = false
    while (start < text.length) {
        val newline = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        var end = minOf(newline, start + 1024)
        if (end < text.length && text[end].isLowSurrogate()) end--
        add(PasteboardChunk(start, end, line, continued))
        continued = end < newline
        start = if (continued) end else end + 1
        if (!continued) line++
    }
    if (text.endsWith('\n')) add(PasteboardChunk(text.length, text.length, line, false))
}

@Composable
internal fun PasteboardText(text: String, query: String, modifier: Modifier = Modifier) {
    var document by remember(text, query) { mutableStateOf<Pair<List<PasteboardChunk>, List<Int>>?>(null) }
    var current by remember(text, query) { mutableIntStateOf(0) }
    var wrap by remember { mutableStateOf(true) }
    val list = rememberLazyListState()
    LaunchedEffect(text, query) {
        document = withContext(Dispatchers.Default) { pasteboardChunks(text) to pasteboardMatches(text, query) }
    }
    val chunks = document?.first.orEmpty()
    val matches = document?.second.orEmpty()
    LaunchedEffect(document, current) {
        if (matches.isNotEmpty()) {
            val offset = matches[current]
            val index = chunks.indexOfLast { it.start <= offset }.coerceAtLeast(0)
            list.scrollToItem(index)
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (query.isNotEmpty()) {
                Text(if (matches.isEmpty()) "No matches" else "${current + 1} of ${matches.size}",
                    Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = { current = (current + matches.size - 1) % matches.size }, enabled = matches.size > 1) { Text("Previous") }
                TextButton(onClick = { current = (current + 1) % matches.size }, enabled = matches.size > 1) { Text("Next") }
            } else Spacer(Modifier.weight(1f))
            FilterChip(selected = wrap, onClick = { wrap = !wrap }, label = { Text("Wrap") })
        }
        if (document == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
            itemsIndexed(chunks) { _, chunk ->
                val content = remember(chunk, text, query, matches, current, colors) {
                    buildAnnotatedString {
                        var matchIndex = matches.binarySearch(chunk.start).let { if (it < 0) (-it - 2).coerceAtLeast(0) else it }
                        var offset = chunk.start
                        while (offset < chunk.end) {
                            while (matchIndex < matches.lastIndex && matches[matchIndex] + query.length <= offset) matchIndex++
                            val match = matches.getOrNull(matchIndex)
                            val highlighted = match != null && offset >= match && offset < match + query.length
                            if (highlighted) pushStyle(SpanStyle(
                                color = if (matchIndex == current) colors.onPrimary else colors.onSecondaryContainer,
                                background = if (matchIndex == current) colors.primary else colors.secondaryContainer))
                            val end = offset + Character.charCount(text.codePointAt(offset))
                            append(pasteboardDisplay(text.substring(offset, end)))
                            if (highlighted) pop()
                            offset = end
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
                    Text(if (chunk.continued) "↳" else chunk.line.toString(), Modifier.width(48.dp),
                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    SelectionContainer(Modifier.weight(1f).then(if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState()))) {
                        Text(content.ifEmpty { buildAnnotatedString { append(" ") } },
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium, softWrap = wrap)
                    }
                }
            }
        }
    }
}
