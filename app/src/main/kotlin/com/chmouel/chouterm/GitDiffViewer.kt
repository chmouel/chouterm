package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
internal fun GitDiffViewer(repo: GitChanges, initial: Int, resumed: Boolean,
    load: suspend (String, GitFile) -> GitDiff, back: () -> Unit) {
    val pager = rememberPagerState(initialPage = initial) { repo.files.size }
    var wrap by remember { mutableStateOf(true) }
    val colors = MaterialTheme.colorScheme
    val current = pager.settledPage
    val file = repo.files[current]
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(back) { Glyph(R.drawable.ic_arrow_back, "Back to changes") }
                Column(Modifier.weight(1f)) {
                    Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOf(file.group.name, file.folder).filter { it.isNotEmpty() }.joinToString(" · "),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ChangeCounts(file.counts)
                IconToggleButton(checked = wrap, onCheckedChange = { wrap = it }) {
                    KeyIcon("M3 5H21 M3 11H17A4 4 0 0 1 17 19H12 M15 16L12 19L15 22 M3 17H7",
                        "Wrap lines", 21.dp, if (wrap) colors.primary else colors.onSurfaceVariant)
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            HorizontalPager(pager, Modifier.weight(1f), userScrollEnabled = wrap) { page ->
                var diff by remember { mutableStateOf<GitDiff?>(null) }
                var error by remember { mutableStateOf<String?>(null) }
                var retry by remember { mutableIntStateOf(0) }
                LaunchedEffect(current, resumed, retry) {
                    if (page != current || !resumed || diff != null) return@LaunchedEffect
                    error = null
                    try {
                        diff = load(repo.root, repo.files[page])
                    } catch (e: GitFailure) {
                        error = e.message
                    }
                }
                Column(Modifier.fillMaxSize()) {
                    val patch = diff
                    if (patch != null) DiffBody(patch, wrap, page + 1, repo.files.size)
                    else {
                        Text(error ?: "Reading diff…", Modifier.padding(16.dp), color = colors.onSurfaceVariant)
                        if (error != null) TextButton({ retry++ }) { Text("Retry") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.DiffBody(diff: GitDiff, wrap: Boolean, number: Int, total: Int) {
    val colors = MaterialTheme.colorScheme
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val hunks = diff.hunks
    // A short final hunk may be visible without being able to reach the top.
    var jumped by remember(diff) { mutableStateOf<Int?>(null) }
    val dragging by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if (dragging) jumped = null }
    fun jump(index: Int) {
        scope.launch {
            state.scrollToItem(hunks[index])
            jumped = index
        }
    }
    val current by remember(diff) {
        derivedStateOf {
            val first = state.firstVisibleItemIndex
            jumped ?: hunks.indexOfLast { it <= first }.coerceAtLeast(0)
        }
    }
    val digits = remember(diff) { diff.lines.maxOfOrNull { maxOf(it.old ?: 0, it.new ?: 0) }.toString().length.coerceAtLeast(2) }
    val columns = remember(diff) {
        diff.lines.maxOfOrNull { line ->
            line.text.sumOf { c -> when { c == '\t' -> 8L; c.code > 255 -> 2L; else -> 1L } }
        } ?: 0L
    }
    val width = with(LocalDensity.current) { (7.3f * (columns.coerceAtMost(2048) + digits * 2 + 8)).sp.toDp() }
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val viewport = maxWidth
        val sizing = if (wrap) Modifier.fillMaxWidth()
            else Modifier.horizontalScroll(scroll).width(maxOf(viewport, width))
        SelectionContainer(Modifier.fillMaxSize()) {
            LazyColumn(sizing.fillMaxHeight(), state = state) {
                if (diff.lines.isEmpty()) item {
                    Text("No text changes", Modifier.padding(16.dp), color = colors.onSurfaceVariant)
                }
                items(diff.lines.size) { i -> DiffRow(diff.lines[i], digits, wrap, jumped?.let { hunks[it] } == i) }
            }
        }
    }
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("$number / $total", style = MaterialTheme.typography.labelLarge)
        if (diff.truncated) Text("Truncated", Modifier.padding(start = 12.dp),
            color = colors.error, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.weight(1f))
        if (hunks.isNotEmpty()) Text("Hunk ${current + 1} / ${hunks.size}", style = MaterialTheme.typography.labelMedium)
        IconButton({ jump(current - 1) }, enabled = current > 0) {
            KeyIcon(keyIcon("arrow_up")!!, "Previous hunk", 20.dp)
        }
        IconButton({ jump(current + 1) }, enabled = current + 1 < hunks.size) {
            KeyIcon(keyIcon("arrow_down")!!, "Next hunk", 20.dp)
        }
    }
}

@Composable
private fun DiffRow(line: DiffLine, digits: Int, wrap: Boolean, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = gitMono, fontSize = 12.sp,
        lineHeight = 19.sp, letterSpacing = 0.sp)
    if (line.marker == '@' || line.marker == '!') {
        val hunk = line.marker == '@'
        Text(line.text, Modifier.fillMaxWidth().background(if (hunk) colors.tertiaryContainer.copy(alpha = if (active) 1f else .55f)
            else colors.surfaceContainer).padding(horizontal = 10.dp, vertical = 6.dp),
            color = if (hunk) colors.onTertiaryContainer else colors.onSurfaceVariant, style = style, softWrap = wrap)
        return
    }
    val tint = when (line.marker) {
        '+' -> colors.addition
        '-' -> colors.deletion
        else -> colors.onSurfaceVariant
    }
    val background = if (line.marker == ' ') colors.surface else tint.copy(alpha = .12f)
    Row(Modifier.fillMaxWidth().background(background).padding(horizontal = 6.dp)) {
        DisableSelection {
            Text((line.old?.toString() ?: "").padStart(digits) + " " +
                (line.new?.toString() ?: "").padStart(digits), style = style,
                color = colors.onSurfaceVariant.copy(alpha = .72f))
            Text(" ${line.marker} ", style = style, color = tint)
        }
        Text(remember(line, colors) { highlight(line.text, colors) }, style = style, softWrap = wrap)
    }
}

private val tokens = Regex("""//.*|^\s*#.*|"[^"]*"|'[^']*'|\b(?:as|async|await|break|case|class|const|data|def|else|enum|export|false|fn|for|fun|func|function|if|import|in|let|mut|new|null|object|package|private|pub|public|return|suspend|true|try|val|var|when|while|\d+)\b""")

private fun highlight(text: String, colors: ColorScheme) = buildAnnotatedString {
    append(text)
    for (match in tokens.findAll(text)) {
        val color = when (match.value.trimStart().first()) {
            '/', '#' -> colors.onSurfaceVariant
            '"', '\'' -> colors.tertiary
            else -> colors.primary
        }
        addStyle(SpanStyle(color), match.range.first, match.range.last + 1)
    }
}
