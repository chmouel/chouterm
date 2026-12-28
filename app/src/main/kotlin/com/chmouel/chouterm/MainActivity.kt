package com.chmouel.chouterm

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.onClick
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {
    private val model by viewModels<TerminalModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xff70debd),
                surface = Color(0xff151a21), background = Color(0xff101318))) {
                Workspace(model)
            }
        }
    }
}

@Composable
private fun Workspace(model: TerminalModel) {
    val library by model.library.collectAsState()
    val loaded by model.loaded.collectAsState()
    val tabs by model.tabs.collectAsState()
    val current = model.selected.collectAsState().value
    val status = current?.let { key(it.id) { it.state.collectAsState().value } }
    val error by model.error.collectAsState()
    var hosts by remember(current == null) { mutableStateOf(current == null) }
    var settings by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf<TerminalSession?>(null) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { hosts = true }, enabled = loaded, modifier = Modifier.padding(start = 4.dp)) {
                val mint = MaterialTheme.colorScheme.primary
                Icon(painterResource(R.drawable.ic_hosts), contentDescription = "Hosts",
                    modifier = Modifier.size(36.dp).background(mint.copy(alpha = .12f), RoundedCornerShape(11.dp))
                        .padding(7.dp), tint = mint.copy(alpha = if (loaded) 1f else .4f))
            }
            TabRail(Modifier.weight(1f), model, tabs, current) { closing = it }
        }
        if (current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (loaded) Button(onClick = { hosts = true }) { Text("Open SSH hosts") }
                else if (error == null) CircularProgressIndicator()
            }
        } else {
            when (val state = status) {
                ShellState.Connecting -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is ShellState.Ended -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.message, Modifier.weight(1f).padding(10.dp), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = {
                        val host = current.host
                        model.close(current)
                        model.open(host)
                    }) { Text("New shell") }
                }
                else -> Unit
            }
            key(current.id, library.appearance) {
                val session = current
                AndroidView(factory = { TerminalView(it, session, library.appearance) },
                    modifier = Modifier.fillMaxSize().clipToBounds())
            }
        }
    }
    if (hosts && loaded) HostPicker(model, library, { hosts = false }, { hosts = false; settings = true })
    if (settings) Settings(library.appearance, model::style) { settings = false }
    if (current != null && status == ShellState.Locked && !hosts && !settings) {
        val session = current
        val context = LocalContext.current
        LaunchedEffect(session) {
            val host = session.host
            try {
                val key = library.keys.single { it.id == host.keyId }
                session.unlock(KeyVault.unlock(context, key, host))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when {
                    e is VaultError -> e.message.orEmpty()
                    e.authenticationRejected() -> "Keystore rejected authentication. Try again."
                    else -> "Cannot unlock the key. Reimport it in SSH keys."
                }
                session.state.value = ShellState.Ended(message)
            }
        }
    }
    val trust = status as? ShellState.Trust
    if (trust != null && !hosts && !settings) {
        val session = current
        Confirm("Trust this SSH host?", "${session.host.endpoint}\n\n${trust.fingerprint}\n\nVerify this fingerprint with the server owner before connecting.",
            "Trust and connect", { model.close(session) }) { model.trust(session, trust.fingerprint) }
    }
    closing?.let { tab ->
        Confirm("Close tab ${tabs.indexOf(tab) + 1}?", "This ends the SSH session on ${tab.host.name}.", "Close",
            { closing = null }) {
            closing = null
            model.close(tab)
        }
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { model.error.value = null }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { model.error.value = null }) { Text("OK") } })
    }
}

@Composable
internal fun Confirm(title: String, text: String, label: String, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onClick = confirm) { Text(label) } },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } })
}

private data class TabDrag(val index: Int, val left: Float, val width: Int, val start: Float,
    val pointer: Float = start, val moved: Boolean = false) {
    val x get() = left + pointer - start

    fun destination(layout: LazyListLayoutInfo): Int {
        if (!moved) return index
        val items = layout.visibleItemsInfo
        val center = x + width / 2
        val next = items.firstOrNull { center < it.offset + it.size / 2 }
            ?: return items.lastOrNull()?.index ?: index
        return if (next.index > index) next.index - 1 else next.index
    }
}

@Composable
private fun TabRail(modifier: Modifier, model: TerminalModel, tabs: List<TerminalSession>,
    current: TerminalSession?, close: (TerminalSession) -> Unit) {
    val rail = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf<TerminalSession?>(null) }
    var drag by remember(tabs) { mutableStateOf<TabDrag?>(null) }
    LaunchedEffect(current) {
        if (current != null) rail.scrollToItem(tabs.indexOf(current).coerceAtLeast(0))
    }
    val held = drag
    val target = remember(tabs) { derivedStateOf { drag?.destination(rail.layoutInfo) } }.value
    val rightEdge by remember { derivedStateOf { rail.layoutInfo.viewportEndOffset } }
    val scroll = if (held?.moved == true) {
        val edge = held.width / 4f
        when {
            held.pointer < edge -> -1
            held.pointer > rightEdge - edge -> 1
            else -> 0
        }
    } else 0
    LaunchedEffect(scroll) {
        if (scroll != 0) while (true) {
            withFrameNanos { }
            if (rail.scrollBy(scroll * 10f) == 0f) break
        }
    }
    Box(modifier.clipToBounds()) {
        fun tabAt(x: Float) = rail.layoutInfo.visibleItemsInfo.firstOrNull {
            x >= it.offset && x < it.offset + it.size
        }
        LazyRow(Modifier.fillMaxWidth().pointerInput(tabs) {
            detectTapGestures { point -> tabAt(point.x)?.let { model.select(tabs[it.index]) } }
        }.pointerInput(tabs) {
            detectDragGesturesAfterLongPress(
                onDragStart = { point ->
                    tabAt(point.x)?.let {
                        drag = TabDrag(it.index, it.offset.toFloat(), it.size, point.x)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                },
                onDrag = { change, _ ->
                    drag?.let {
                        val moved = it.moved || abs(change.position.x - it.start) > viewConfiguration.touchSlop
                        drag = it.copy(pointer = change.position.x, moved = moved)
                    }
                },
                onDragCancel = { drag = null },
                onDragEnd = {
                    drag?.let {
                        val tab = tabs[it.index]
                        if (it.moved) {
                            // Keep the viewport fixed when the first visible tab changes position.
                            val to = it.destination(rail.layoutInfo)
                            rail.requestScrollToItem(rail.firstVisibleItemIndex, rail.firstVisibleItemScrollOffset)
                            model.move(tab, to)
                        } else menu = tab
                    }
                    drag = null
                },
            )
        }, state = rail, userScrollEnabled = held == null) {
            itemsIndexed(tabs, key = { _, tab -> tab.id }) { index, tab ->
                val shift = when {
                    held == null || target == null -> 0
                    index > held.index && index <= target -> -held.width
                    index < held.index && index >= target -> held.width
                    else -> 0
                }
                Box(Modifier.graphicsLayer {
                    translationX = shift.toFloat()
                    alpha = if (index == held?.index) 0f else 1f
                }.semantics {
                    onClick { model.select(tab); true }
                    onLongClick("Tab actions") { menu = tab; true }
                }) {
                    TabLabel(index, tab, current == tab)
                    DropdownMenu(expanded = menu == tab, onDismissRequest = { menu = null }) {
                        DropdownMenuItem(text = { Text("New shell") }, onClick = {
                            menu = null
                            model.open(tab.host)
                        })
                        DropdownMenuItem(text = { Text("Close tab", color = MaterialTheme.colorScheme.error) },
                            onClick = { menu = null; close(tab) })
                    }
                }
            }
        }
        if (held != null) {
            Box(Modifier.offset { IntOffset(held.x.roundToInt(), 0) }
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))) {
                TabLabel(held.index, tabs[held.index], true)
            }
        }
    }
}

@Composable
private fun TabLabel(index: Int, tab: TerminalSession, selected: Boolean) {
    val color = hostColors[tab.host.color]
    Column(Modifier.height(48.dp).widthIn(64.dp, 150.dp), verticalArrangement = Arrangement.Center) {
        Text("${index + 1}  ${tab.host.name}", Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            color = if (selected) color else color.copy(alpha = .65f), maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        if (selected) Box(Modifier.padding(start = 10.dp).size(28.dp, 2.dp).background(color))
    }
}
