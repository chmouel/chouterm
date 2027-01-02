package com.chmouel.chouterm

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalDensity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.zIndex
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {
    private val app get() = application as ChouTermApp
    private val model get() = app.model
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) app.sessions.sync()
    }

    override fun onStart() {
        super.onStart()
        app.sessions.activityStarted()
    }

    override fun onStop() {
        app.sessions.activityStopped(isChangingConfigurations)
        super.onStop()
    }

    private fun requestNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        val preferences = getPreferences(MODE_PRIVATE)
        if (checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            preferences.getBoolean("askedNotifications", false)) return
        preferences.edit().putBoolean("askedNotifications", true).apply()
        notificationPermission.launch(permission)
    }

    private var resumed by mutableStateOf(false)

    override fun onResume() {
        super.onResume()
        resumed = true
        model.setForeground(true)
    }

    override fun onPause() {
        resumed = false
        model.setForeground(false)
        super.onPause()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) model.setOverlayOpen(false)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        model.openAlert(intent)
        model.transfers.receive(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            model.openAlert(intent)
            model.transfers.receive(intent)
        }
        setContent {
            val light = model.library.collectAsState().value.appearance.light
            LaunchedEffect(light) {
                val transparent = android.graphics.Color.TRANSPARENT
                val bars = if (light) SystemBarStyle.light(transparent, transparent) else SystemBarStyle.dark(transparent)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            ChouTheme(light) {
                Workspace(model, resumed, ::requestNotifications)
            }
        }
    }
}

internal fun List<TerminalSession>.shellTitle(shell: TerminalSession) =
    if (size > 1) "Shell ${indexOf(shell) + 1}" else shell.host.name

private val tabHeight = 40.dp
private const val uploadIcon = "M12 16V3 M6 9L12 3L18 9 M3 15V21H21V15"

@Composable
private fun Workspace(model: TerminalModel, resumed: Boolean, requestNotifications: () -> Unit) {
    val library by model.library.collectAsState()
    val loaded by model.loaded.collectAsState()
    val sessions by model.tabs.collectAsState()
    val current = model.selected.collectAsState().value
    val tabs = remember(sessions, current) { current?.let { sessions.onHost(it.host.id) }.orEmpty() }
    val status = current?.let { key(it.id) { it.state.collectAsState().value } }
    LaunchedEffect(current, status, resumed, library.backgroundMinutes) {
        if (resumed && status == ShellState.Active && library.backgroundMinutes != BackgroundSessions.OFF) requestNotifications()
    }
    val live = current?.let { key(it.id) { it.layout.collectAsState().value } }
    val core = current?.let { live ?: it.restoring }
    val error by model.error.collectAsState()
    val popup by model.notifications.popup.collectAsState()
    val alertOpened by model.alertOpened.collectAsState()
    val uploadStatus by model.transfers.status.collectAsState()
    val agentText by model.agentText.collectAsState()
    val pickFile = uploadControls(model, current, status, core)
    var jump by remember(current, core?.channel, status) { mutableStateOf(false) }
    var jumpToAgents by remember(current, core?.channel, status) { mutableStateOf(false) }
    fun openJump(agents: Boolean = false) {
        jumpToAgents = agents
        jump = true
    }
    var searching by remember(current, core?.channel, status) { mutableStateOf(false) }
    var picking by remember(current, core?.channel) { mutableStateOf(false) }
    var palette by remember(current, core?.channel, status) { mutableStateOf(false) }
    var snippets by remember(current, core?.channel, status) { mutableStateOf(false) }
    val focused = core?.focus
    var gitOpen by remember(current, core?.channel, focused, status) { mutableStateOf(false) }
    val gitDirectory = if (current != null && !current.host.core) {
        key(current.id) { current.shellCwd.collectAsState().value }
    } else live?.current?.destinations?.find { it.focus == focused }?.pane?.cwd
    var gitSummary by remember(current, focused, gitDirectory, status) { mutableStateOf<String?>(null) }
    val split = core?.tabs?.find { it.id == focused?.tab && it.panes.size > 1 }
    val showing = picking && split != null && status == ShellState.Active
    var closingTab by remember(current, core?.channel, core?.version, status) { mutableStateOf<CoreTab?>(null) }
    var naming by remember(current, core?.channel, core?.version, status) { mutableStateOf(false) }
    var moving by remember(current, core?.channel, core?.version, status) { mutableStateOf<CoreFocus?>(null) }
    var hosts by remember(current == null) { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var keyboardSettings by rememberSaveable { mutableStateOf(false) }
    var agentShortcutEdit by rememberSaveable { mutableStateOf<String?>(null) }
    var terminalView by remember { mutableStateOf<TerminalView?>(null) }
    val fullScreenOpen = (hosts && loaded && current != null) ||
        settings ||
        (keyboardSettings && loaded) ||
        (agentShortcutEdit != null && loaded) ||
        (jump && current != null) ||
        gitOpen || (searching && current != null) ||
        (palette && core != null && status == ShellState.Active) ||
        (snippets && current != null && status == ShellState.Active) ||
        agentText != null
    val overlayOpen = current == null || fullScreenOpen || showing || terminalView?.pasteboardTarget != null
    SideEffect { model.setOverlayOpen(overlayOpen) }
    LaunchedEffect(current, focused, overlayOpen) {
        if (current != null && focused != null) {
            current.lastFocus[focused.space] = focused
            current.lastPane[focused.space to focused.tab] = focused
            model.rememberFocus(current, focused)
            if (resumed && !overlayOpen) {
                model.notifications.clearTarget(AlertTarget.HerdrPane(current.id, focused.terminal, focused.created))
            }
        }
    }
    var closing by remember { mutableStateOf<TerminalSession?>(null) }
    var wheelKeyHandler: ((KeyAction) -> Unit)? = null
    var handledAlert by rememberSaveable { mutableLongStateOf(alertOpened) }
    LaunchedEffect(alertOpened) {
        if (alertOpened < handledAlert) {
            handledAlert = alertOpened
        } else if (alertOpened > handledAlert) {
            handledAlert = alertOpened
            hosts = false
            settings = false
            keyboardSettings = false
            agentShortcutEdit = null
            jump = false
            gitOpen = false
            searching = false
            picking = false
            palette = false
            snippets = false
            model.clearAgentSend()
            terminalView?.closeHints()
            terminalView?.closePasteboard()
        }
    }
    val primary = library.primaryKeyboard
    val keyboardLayout = if (current?.host?.core == false && library.keyboard == KeyboardLayout.default)
        KeyboardLayout.sshDefault else library.keyboard
    val wheelActions = current?.let { wheelFor(it.host, library.wheel) } ?: library.wheel
    val hasCustomKeys = keyboardLayout.rows.any { it.isNotEmpty() }
    val canSwitch = library.secondaryEnabled && hasCustomKeys
    var activeBar by rememberSaveable(primary, canSwitch) { mutableStateOf(primary) }
    val herdrBar = when {
        canSwitch -> activeBar == KeyboardBar.Herdr
        !hasCustomKeys && library.secondaryEnabled -> true
        else -> primary == KeyboardBar.Herdr
    }
    CompositionLocalProvider(
        LocalAlertOverlay provides {
            if (resumed) {
                popup?.let { alert ->
                    AlertPopup(
                        alert = alert,
                        light = library.appearance.light,
                        onOpen = { model.openAlert(alert) },
                        onDismiss = { model.dismissPopup(alert.id) },
                    )
                }
            }
        },
    ) {
        if (jump && current != null) key(current, core?.channel) {
            TabJump(model, tabs, current, jumpToAgents) { jump = false; jumpToAgents = false }
        }
        if (gitOpen && current != null && status == ShellState.Active) key(current, focused, gitDirectory) {
            GitChangesSheet(current, gitDirectory, resumed, { gitSummary = it }) { gitOpen = false }
        }
        if (searching && current != null) key(current, core?.channel) {
            HistorySearch(current) { searching = false }
        }
        agentText?.let { text -> AgentPicker(model, current, text, model::clearAgentSend) }
        if (current == null && loaded) HostPicker(model, library, true, {}) { settings = true }
    else Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().height(tabHeight), verticalAlignment = Alignment.CenterVertically) {
            if (current != null && sessions.connectedHostIds().size > 1) {
                val host = library.hosts.find { it.id == current.host.id } ?: current.host
                val initials = remember(library.hosts) { hostInitials(library.hosts) }
                IconButton(onClick = { hosts = true }, modifier = Modifier.size(tabHeight)) {
                    Box(Modifier.clearAndSetSemantics { contentDescription = "Switch host, currently ${host.name}" }) {
                        HostAvatar(host, initials[host.id], tabHeight - 8.dp)
                    }
                }
            }
            if (current != null && core != null && core.tabs.isNotEmpty()) {
                val session = current
                val selected = core.tabs.find { it.id == focused?.tab }
                TabRail(Modifier.weight(1f), core.tabs, selected, { "${session.id}/${core.space}/${it.id}" }, { tab ->
                    if (status != ShellState.Active) return@TabRail
                    if (tab == split) picking = true else {
                        if (tab != selected) session.selectPane(session.target(core, tab), core)
                    }
                }, { tab, to ->
                    if (status == ShellState.Active && core.shared && tab.id != core.tabs[to].id) {
                        session.reorder(core, tab.id, core.tabs[to].id)
                    }
                }, { tab, active ->
                    val pane = session.tabPane(core, tab)
                    TabLabel(tab.title, session.host.color, active, tab.panes.size > 1,
                        pane.title.takeIf { active }, agentMark(pane.agent))
                }) { tab, dismiss ->
                    Text(tab.title, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    HorizontalDivider()
                    val pane = session.tabPane(core, tab)
                    CopyPathItem(pane.cwd, dismiss)
                    if (status == ShellState.Active && focused != null && core.shared) {
                        if (core.moveTargets.isNotEmpty()) DropdownMenuItem(
                            text = { Text("Move to workspace…") },
                            leadingIcon = { Glyph(R.drawable.ic_move_tab, null) },
                            onClick = {
                                dismiss()
                                moving = core.target(tab, pane)
                            })
                        DropdownMenuItem(text = { Text("Close tab") },
                            leadingIcon = { Glyph(R.drawable.ic_close, null) },
                            colors = MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error,
                                leadingIconColor = MaterialTheme.colorScheme.error),
                            onClick = {
                                dismiss()
                                closingTab = tab
                            })
                    } else DropdownMenuItem(text = { Text("Disconnect from host") }, onClick = {
                        dismiss()
                        model.close(session)
                    })
                }
            } else {
                TabRail(Modifier.weight(1f), tabs, current, { it.id }, model::select, model::move,
                    { tab, active -> TabLabel(tabs.shellTitle(tab), tab.host.color, active) }) { tab, dismiss ->
                    if (!tab.host.core) {
                        var path by remember(tab) { mutableStateOf<String?>(null) }
                        LaunchedEffect(tab) { tab.shellDirectory { path = it } }
                        CopyPathItem(path, dismiss)
                        DropdownMenuItem(text = { Text("New shell") }, onClick = {
                            dismiss()
                            model.open(tab.host)
                        })
                    }
                    DropdownMenuItem(text = {
                        Text(if (tab.host.core) "Disconnect from host" else "Close tab", color = MaterialTheme.colorScheme.error)
                    }, onClick = {
                        dismiss()
                        if (tab.host.core) model.close(tab) else closing = tab
                    })
                }
            }
            if (uploadStatus != null) CircularProgressIndicator(Modifier.padding(8.dp).size(18.dp), strokeWidth = 2.dp)
            Box {
                var expanded by remember { mutableStateOf(false) }
                val iconSize = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.fontSize.toDp() }
                IconButton(onClick = { expanded = true }, enabled = loaded, modifier = Modifier.size(tabHeight)) {
                    Icon(painterResource(R.drawable.ic_more), contentDescription = "Menu",
                        modifier = Modifier.size(iconSize), tint = MaterialTheme.colorScheme.onSurface)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    if (current != null && !current.host.core) {
                        DropdownMenuItem(text = { Text("New shell") }, leadingIcon = { Glyph(R.drawable.ic_add, null) },
                            onClick = { expanded = false; model.open(current.host) })
                    } else if (current != null && core != null && status == ShellState.Active && core.shared && focused != null) {
                        DropdownMenuItem(text = { Text("New tab") }, leadingIcon = { Glyph(R.drawable.ic_add, null) },
                            onClick = { expanded = false; model.navigate(current, "new_tab") })
                    }
                    if (current != null && status == ShellState.Active) {
                        DropdownMenuItem(text = { Text("Workspaces") }, leadingIcon = { KeyIcon(stack, null, 24.dp) },
                            onClick = { expanded = false; jump = true })
                        if (!current.host.core || focused != null) {
                            DropdownMenuItem(text = {
                                Column {
                                    Text("Git Changes")
                                    gitSummary?.let {
                                        Text(it, style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }, leadingIcon = { KeyIcon(keyIcon("branch")!!, null, 24.dp) },
                                onClick = { expanded = false; gitOpen = true })
                            DropdownMenuItem(text = { Text("Hints") },
                                leadingIcon = { KeyIcon(keyIcon("hints")!!, null, 24.dp) },
                                onClick = { expanded = false; terminalView?.openHints(hostColors[current.host.color].toArgb()) })
                            DropdownMenuItem(text = { Text("Copy last output") },
                                leadingIcon = { KeyIcon(keyIcon("copy_output")!!, null, 24.dp) },
                                onClick = { expanded = false; terminalView?.copyLastOutput() })
                            DropdownMenuItem(text = { Text("Pasteboard") },
                                leadingIcon = { KeyIcon(keyIcon("pasteboard")!!, null, 24.dp) },
                                onClick = { expanded = false; terminalView?.openPasteboard() })
                            DropdownMenuItem(text = { Text("Search history") }, leadingIcon = { KeyIcon(search, null, 24.dp) },
                                onClick = { expanded = false; searching = true })
                            DropdownMenuItem(text = { Text("Upload files…") }, leadingIcon = { KeyIcon(uploadIcon, null, 24.dp) },
                                enabled = uploadStatus == null, onClick = { expanded = false; pickFile(UploadSource.Files, current.inputTarget()) })
                        }
                    }
                    DropdownMenuItem(text = { Text("Hosts") }, leadingIcon = { Glyph(R.drawable.ic_terminal, null) },
                        onClick = { expanded = false; hosts = true })
                    DropdownMenuItem(text = { Text("Keyboard settings") }, leadingIcon = { KeyIcon(keyboardIcon, null, 24.dp) },
                        onClick = { expanded = false; keyboardSettings = true })
                    DropdownMenuItem(text = { Text("Settings") }, leadingIcon = { Glyph(R.drawable.ic_settings, null) },
                        onClick = { expanded = false; settings = true })
                }
            }
        }
        if (current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (error == null) CircularProgressIndicator()
            }
        } else {
            when (val state = status) {
                ShellState.Connecting, ShellState.Reconnecting -> {
                    if (state == ShellState.Reconnecting || current.restoring != null) {
                        val network by model.network.collectAsState()
                        val colors = MaterialTheme.colorScheme
                        Row(Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(start = 12.dp, end = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                                Text(if (network == null) "Waiting for a network…" else "Reconnecting…",
                                    color = colors.onSurface, style = MaterialTheme.typography.labelLarge)
                                Text(current.host.name, color = colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (network != null) FilledTonalButton(onClick = { model.reconnect(current) },
                                contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Retry") }
                            TextButton(onClick = { model.close(current) },
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant)) {
                                Text("Disconnect")
                            }
                        }
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                is ShellState.Ended -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.message, Modifier.weight(1f).padding(10.dp), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = {
                        model.reconnect(current)
                    }) { Text(if (current.host.core) "Reconnect" else "New shell") }
                }
                else -> Unit
            }
            if (core != null && status == ShellState.Active) {
                core.notice?.let { Text(it, Modifier.padding(10.dp), color = MaterialTheme.colorScheme.error) }
                if (focused == null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (core.tabs.isEmpty()) "No live terminals" else "Select a tab to continue",
                        Modifier.weight(1f).padding(10.dp))
                    if (core.canCreateWorkspace) {
                        TextButton(onClick = { naming = true }) { Text("New workspace") }
                    }
                    TextButton(onClick = { hosts = true }) { Text("Hosts") }
                }
                if (naming && core.canCreateWorkspace) {
                    NewWorkspace(model, current, core, { naming = false })
                }
            }
            val terminalStyle = library.styleFor(current.host.id)
            key(current.id, terminalStyle) {
                val session = current
                val context = LocalContext.current
                val density = LocalDensity.current
                val overlap = WindowInsets.ime.exclude(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                // Measure the toolbar with the terminal on the first frame to avoid resizing a cached shell twice.
                val view = remember {
                    TerminalView(context, session, terminalStyle,
                        keyboardOverlap = { overlap.getBottom(density) },
                        changeSize = { size -> model.fontSize(session.host.id, size) },
                    ) { model.navigate(session, it) }.apply {
                        hasAgents = model::hasAgentTargets
                        sendToAgent = model::requestAgentSend
                    }
                }
                SideEffect { view.openGitChanges = { gitOpen = true } }
                DisposableEffect(view) {
                    terminalView = view
                    onDispose { if (terminalView === view) terminalView = null }
                }
                val sessionEpoch = session.inputEpoch.collectAsState().value
                val pasteboardTarget = view.pasteboardTarget
                LaunchedEffect(fullScreenOpen, showing) {
                    if (fullScreenOpen || showing) view.closePasteboard()
                }
                if (pasteboardTarget != null) {
                    PasteboardScreen(context.pasteboard, pasteboardTarget.current(model), view::closePasteboard,
                        sendToAgent = if (model.hasAgentTargets()) model::requestAgentSend else null) { text, confirm ->
                        if (pasteboardTarget.current(model)) view.pasteFromPasteboard(pasteboardTarget, text, confirm)
                    }
                }
                LaunchedEffect(status, fullScreenOpen, showing, live?.channel, focused, sessionEpoch) {
                    if (status != ShellState.Active || fullScreenOpen || showing ||
                        (session.host.core && focused == null) ||
                        view.hints?.target?.current(model) == false
                    ) {
                        view.closeHints(restore = status == ShellState.Active && !showing)
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = AbsoluteAlignment.TopRight) {
                    AndroidView(factory = { view },
                        update = { it.bind(live?.channel ?: 0L, showing, library.gestures) },
                        modifier = Modifier.fillMaxSize())
                    Column(horizontalAlignment = AbsoluteAlignment.Right) {
                        if (resumed && !fullScreenOpen && !showing) {
                            popup?.let { alert ->
                                AlertPopup(
                                    alert = alert,
                                    light = library.appearance.light,
                                    onOpen = { model.openAlert(alert) },
                                    onDismiss = { model.dismissPopup(alert.id) },
                                )
                            }
                        }
                        if (resumed && status == ShellState.Active) live?.current?.let {
                            WorkspaceName(it, hostColors[session.host.color])
                        }
                    }
                }
                if (status == ShellState.Active) key(core?.channel, sessionEpoch) {
                    val target = remember { session.inputTarget() }
                    LaunchedEffect(view) {
                        if ((session.showKeyboard || view.keyboardVisible) && (!session.host.core || focused != null)) {
                            session.showKeyboard = false
                            view.performClick()
                        }
                    }
                    val accent = hostColors[session.host.color]
                    fun execute(command: String) {
                        palette = false
                        if (!target.current(model) || core?.channel != session.layout.value?.channel) return
                        val herdr = herdrActions[command]
                        if (herdr != null && core == null) {
                            model.error.value = "This command requires Herdr Core"
                            return
                        }
                        when (val action = herdr?.id ?: command) {
                            "prefix" -> if (core == null) view.sendMacro(target, prefixBytes(keyboardLayout.prefix)) else palette = true
                            "snippets" -> snippets = true
                            "goto" -> openJump()
                            "agents" -> openJump(agents = true)
                            "search" -> searching = true
                            "pasteboard" -> view.openPasteboard()
                            "new_workspace" -> if (core?.canCreateWorkspace == true) naming = true
                                else model.error.value = "Create a workspace from a shared workspace"
                            "close_tab" -> if (core?.shared == true) closingTab = core.tabs.find { it.id == focused?.tab }
                                else model.error.value = "This tab is not in a shared workspace"
                            "move_tab" -> if (core?.moveTargets?.isNotEmpty() == true) moving = focused
                                else model.error.value = "No other shared workspace"
                            else -> model.navigate(session, action)
                        }
                    }
                    var composing by remember(herdrBar) { mutableStateOf(false) }
                    var dictate by remember(herdrBar) { mutableStateOf(false) }
                    val activeHints = view.hints
                    LaunchedEffect(activeHints != null) {
                        if (activeHints != null) {
                            composing = false
                            dictate = false
                        }
                    }
                    val focus = remember { FocusRequester() }
                    val keyboard = LocalSoftwareKeyboardController.current
                    fun toggleComposer() {
                        view.closeHints()
                        dictate = false
                        composing = !composing
                        if (!composing) view.requestFocus()
                    }
                    val agent = if (composing || activeHints != null) null else live?.focusedAgent
                    val agentIdentity = listOf(session.id, target.epoch, target.channel, focused).toString()
                    val agentShortcuts = agent?.let(library::agentShortcutsFor)
                    var wheelAgentMenu by remember(agent, agentIdentity) { mutableStateOf(false) }
                    fun press(action: KeyAction) {
                        if (action is KeyAction.Herdr && core != null && focused == null) {
                            if (session !== model.selected.value || !session.active || !core.sameActionSource(session.layout.value)) return
                            when (action.entry.id) {
                                "goto" -> openJump()
                                "agents" -> openJump(agents = true)
                                "new_workspace" -> naming = core.canCreateWorkspace
                            }
                            return
                        }
                        if (!target.current(model) || core?.channel != session.layout.value?.channel) return
                        when (action) {
                            is KeyAction.Control -> when (action.id) {
                                "agent" -> wheelAgentMenu = agent != null
                                "git_changes" -> gitOpen = true
                                "hints" -> view.toggleHints(accent.toArgb())
                                "esc" -> if (view.hints != null) view.closeHints()
                                    else view.press(target, action.id, keyboardLayout.prefix)
                                "backspace" -> if (view.hints != null) view.hintsBackspace()
                                    else view.press(target, action.id, keyboardLayout.prefix)
                                "enter" -> if (view.hints != null) view.insertHints(model)
                                    else view.press(target, action.id, keyboardLayout.prefix)
                                "snippets", "prefix" -> {
                                    view.closeHints()
                                    execute(action.id)
                                }
                                "dictate" -> {
                                    view.closeHints()
                                    composing = true
                                    dictate = true
                                }
                                "keyboard" -> if (!composing) view.press(target, action.id, keyboardLayout.prefix)
                                    else if (view.keyboardVisible) keyboard?.hide() else {
                                        focus.requestFocus()
                                        keyboard?.show()
                                    }
                                else -> view.press(target, action.id, keyboardLayout.prefix)
                            }
                            is KeyAction.Herdr -> {
                                view.closeHints()
                                execute(if (action.supportsSsh) action.entry.id else action.command)
                            }
                            is KeyAction.Literal -> view.sendMacro(target, action.text)
                            is KeyAction.Shortcut -> view.shortcut(target, action)
                            is KeyAction.LinkedSnippet -> {
                                val item = action.resolve(model.library.value.snippets)
                                if (item == null) keyboardSettings = true
                                else view.sendMacro(target, item.copy(sendEnter = action.sendEnter ?: item.sendEnter).payload())
                            }
                        }
                    }
                    fun pressAgent(action: KeyAction) {
                        if (agent == null || session.layout.value?.focusedAgent != agent) return
                        if (!target.current(model) || (session.host.core && session.layout.value?.focus != focused)) return
                        if (action is KeyAction.LinkedSnippet && model.library.value.snippets.none { it.id == action.id }) return
                        press(action)
                    }
                    wheelKeyHandler = ::press
                    val draft = remember { TextFieldState() }
                    if (activeHints != null && (!session.host.core || focused != null)) {
                        HintsPanel(model, view, activeHints, accent)
                    }
                    if (composing) {
                        MessageComposer(draft, focus, dictate, { dictate = it },
                            showMic = !herdrBar, close = ::toggleComposer,
                            attach = if (uploadStatus == null) ({ pickFile(it, target) }) else null) {
                            target.current(model) && view.submit(target, it)
                        }
                        LaunchedEffect(Unit) { if (view.keyboardVisible) focus.requestFocus() }
                    }
                    val swipe = if (!canSwitch) Modifier else Modifier.toolbarSwipe(herdrBar) {
                        activeBar = activeBar.other
                        view.requestFocus()
                    }
                    if (agent != null && wheelAgentMenu) {
                        Box(Modifier.align(Alignment.CenterHorizontally).width(280.dp)) {
                            AgentShortcutMenu(agent, true, { wheelAgentMenu = false }, ::pressAgent,
                                agentShortcuts ?: agent.defaultShortcuts(), library.snippets,
                                { agentShortcutEdit = agent.name })
                        }
                    }
                    if (herdrBar) {
                        HerdrKeyBar(view.modifiers, view.locked, composing, accent, ::toggleComposer,
                            { press(KeyAction.Control("keyboard")) }, ::press, swipe, agent,
                            agentShortcuts, library.snippets, { agentShortcutEdit = agent?.name }, agentIdentity,
                            agentAction = ::pressAgent)
                    } else Column(swipe) {
                        TerminalKeyboard(keyboardLayout, library.snippets, view, accent, session.host.core, ::press, agent,
                            agentShortcuts, { agentShortcutEdit = agent?.name }, agentIdentity, ::pressAgent)
                    }
                    if (palette && core != null) HerdrPalette({ palette = false }, core, library.keyboard.bindings, accent, ::execute)
                    if (snippets) Snippets(library.snippets, model::snippets, { view.sendMacro(target, it.payload()) }) { snippets = false }
                }
            }
        }
    }
    val view = terminalView
    val request = view?.wheel
    val wheelAllowed = status == ShellState.Active && resumed && !overlayOpen
    if (request != null && (!wheelAllowed || !request.target.current(model))) {
        SideEffect { if (view.wheel === request) view.dismissWheel() }
    } else if (wheelAllowed) {
        val epoch by current.inputEpoch.collectAsState()
        var editing by remember(current, live?.channel, epoch) { mutableStateOf<Int?>(null) }
        if (request != null) {
            val target = request.target
            ActionWheel(view, request, wheelActions, hostColors[current.host.color],
                enabled = { it.available(live, tabs.size, uploadStatus != null) },
                edit = { if (target.current(model)) editing = it }) { action ->
                if (!target.current(model) ||
                    !action.available(current.layout.value, tabs.size, model.transfers.status.value != null)) return@ActionWheel
                val builtin = action.builtin
                if (builtin == null) {
                    wheelKeyHandler?.invoke(action.key!!.action)
                } else when (builtin) {
                    WheelBuiltin.NewTab -> model.navigate(current, "new_tab")
                    WheelBuiltin.Workspaces -> openJump()
                    WheelBuiltin.NewWorkspace -> if (core?.canCreateWorkspace == true) naming = true
                    WheelBuiltin.Search -> searching = true
                    WheelBuiltin.CopyOutput -> view.copyLastOutput()
                    WheelBuiltin.Upload -> pickFile(UploadSource.Files, target)
                    WheelBuiltin.Hosts -> hosts = true
                    WheelBuiltin.Keyboard -> view.press(target, "keyboard", keyboardLayout.prefix)
                    WheelBuiltin.Dictate -> wheelKeyHandler?.invoke(KeyAction.Control("dictate"))
                    WheelBuiltin.Snippets -> snippets = true
                    WheelBuiltin.NextTab -> model.navigate(current, "next_tab")
                    WheelBuiltin.NextPane -> model.navigate(current, "next_pane")
                    WheelBuiltin.NextAgent -> model.navigate(current, "next_agent")
                    WheelBuiltin.Agents -> openJump(agents = true)
                    WheelBuiltin.Commands -> palette = true
                    WheelBuiltin.GitChanges -> gitOpen = true
                    WheelBuiltin.Hints -> view.toggleHints(hostColors[current.host.color].toArgb())
                }
            }
        }
        editing?.let { slot -> WheelPicker(wheelActions, slot, keyboardLayout, library.snippets,
            hostColors[current.host.color], model::wheel) { editing = null } }
    }
    if (showing) {
        BackHandler { picking = false }
        Box(Modifier.fillMaxSize().clickable { picking = false }.safeDrawingPadding().imePadding()
            .padding(start = 16.dp, end = 16.dp, top = tabHeight)) {
            Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 10.dp,
                modifier = Modifier.widthIn(max = 350.dp).fillMaxWidth()) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                    split.panes.forEach { pane ->
                        val active = pane.id == focused?.pane
                        Row(Modifier.fillMaxWidth().clickable {
                            picking = false
                            if (!active) current.selectPane(core.target(split, pane), core)
                        }.heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            agentMark(pane.agent)?.let { AgentIcon(it, Modifier.padding(end = 8.dp).size(20.dp)) }
                            Text(pane.title, Modifier.weight(1f), color = if (active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface)
                            if (active) Text("✓", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }
    if (resumed && showing && !fullScreenOpen) {
        popup?.let { alert ->
            Box(
                Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
                contentAlignment = AbsoluteAlignment.TopRight,
            ) {
                AlertPopup(
                    alert = alert,
                    light = library.appearance.light,
                    onOpen = { model.openAlert(alert) },
                    onDismiss = { model.dismissPopup(alert.id) },
                )
            }
        }
    }
    if (core != null) moving?.let { source ->
        val tab = core.tabs.find { t -> t.id == source.tab && t.panes.any { core.target(t, it) == source } }
        if (tab != null && core.moveTargets.isNotEmpty()) {
            MoveTabDialog(tab, core.moveTargets, hostColors[current.host.color], { moving = null }) { destination ->
                moving = null
                current.moveTab(core, source, destination)
            }
        }
    }
    if (core != null && status == ShellState.Active) closingTab?.let { requested ->
        val tab = core.confirmedTab(requested)
        if (tab == null) {
            LaunchedEffect(requested) { closingTab = null }
            return@let
        }
        val count = tab.panes.size
        val detail = if (count == 1) "This ends the shell on the desktop too."
            else "This ends all $count panes in this tab on the desktop too."
        Confirm("Close ${tab.title}?", detail, "Close tab", { closingTab = null }) {
            closingTab = null
            current.closeTab(core, tab)
        }
    }
    if (hosts && loaded && current != null) HostPicker(model, library, false, { hosts = false }) { hosts = false; settings = true }
    if (loaded) agentShortcutEdit?.let { name ->
        AgentMark.entries.find { it.name == name }?.let { mark ->
            AgentShortcutEditor(mark, library.agentShortcutsFor(mark), library.snippets,
                { config -> model.agentShortcuts(mark, config); agentShortcutEdit = null },
                { agentShortcutEdit = null })
        }
    }
    if (keyboardSettings && loaded) KeyboardEditor(library, current?.host, model::keyboard) { keyboardSettings = false }
    // Keep the result registered even if rotation closes the settings dialog.
    val backupFile = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"), model::writeBackup)
    if (settings) Settings(library.appearance, model::style, model, library, { bytes ->
        model.pendingBackup = bytes
        try {
            backupFile.launch("ChouTerm-${java.time.LocalDate.now()}.chouterm")
        } catch (e: Exception) {
            model.pendingBackup = null
            throw e
        }
    }) { settings = false }
    val showPrompts = !hosts && !settings && !keyboardSettings && agentShortcutEdit == null
    if (current != null && status == ShellState.Locked && showPrompts) key(current) {
        val session = current
        val context = LocalContext.current
        val host = session.host
        val key = library.keys.singleOrNull { it.id == host.keyId }
        // Android can pause the activity while confirming the device credential.
        var started by remember { mutableStateOf(resumed) }
        LaunchedEffect(resumed) { if (resumed) started = true }
        val requestPin = rememberPinRequest(library, "Unlock ${key?.name} · ${host.user}@${host.endpoint}")
        var phrase by remember(session) { mutableStateOf<Pair<String, Boolean>?>(null) }
        if (started && key?.askPassphrase == true && phrase == null) {
            KeyPassphrase(key.name, key.protection, { model.close(session) }) { text, save ->
                phrase = text to save
            }
        } else if (started) LaunchedEffect(session) {
            try {
                val vaultKey = requireNotNull(key)
                val pinKey = if (vaultKey.protection == KeyProtection.Pin) requestPin() else null
                val credentials = KeyVault.unlock(context, vaultKey, host, pinKey)
                val entered = phrase
                if (entered != null && entered.second) {
                    try {
                        val updated = KeyVault.savePassphrase(context, vaultKey, entered.first, credentials.second, pinKey)
                        model.updateKey(updated)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        model.error.value = "Passphrase not saved. ${(e as? VaultError)?.message ?: "Try again in SSH keys."}"
                    }
                }
                session.unlock((entered?.first ?: credentials.first) to credentials.second)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when {
                    e is VaultError -> e.message.orEmpty()
                    e.authenticationRejected() -> "Keystore rejected authentication. Try again."
                    else -> "Cannot unlock the key. Reimport it in SSH keys."
                }
                session.state.compareAndSet(ShellState.Locked, ShellState.Ended(message))
            }
        }
    }
    val trust = status as? ShellState.Trust
    if (trust != null && showPrompts) {
        val session = current
        Confirm("Trust this SSH host?", "${session.host.endpoint}\n\n${trust.fingerprint}\n\nVerify this fingerprint with the server owner before connecting.",
            "Trust and connect", { model.close(session) }) { model.trust(session, trust.fingerprint) }
    }
    closing?.let { tab ->
        Confirm("Close ${tab.host.name}?", "This ends the SSH session on ${tab.host.endpoint}.", "Close",
            { closing = null }) {
            closing = null
            model.close(tab)
        }
    }
    error?.let { message ->
        AlertDialog(onDismissRequest = { model.error.value = null }, text = {
            SelectionContainer { Text(message, Modifier.verticalScroll(rememberScrollState())) }
        },
            confirmButton = { TextButton(onClick = { model.error.value = null }) { Text("OK") } })
    }
    }
}

private const val closeAlertIcon = "M6 6L18 18 M18 6L6 18"

@Composable
internal fun AlertPopup(
    alert: TerminalAlert,
    light: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = hostColors[alert.accentIndex.coerceIn(0, hostColors.lastIndex)]
    val surface = if (light) Color(0xffdfe7ef).copy(alpha = .94f) else Color(0xff101318).copy(alpha = .92f)
    val ink = if (light) Color(0xff101318) else Color(0xffdfe7ef)
    val muted = ink.copy(alpha = .72f)
    val shape = RoundedCornerShape(14.dp)
    val header = if (alert.title.isNotEmpty()) "${alert.sourceLabel} · ${alert.title}" else alert.sourceLabel
    Row(
        modifier = modifier
            .padding(start = 12.dp, top = 12.dp, end = 12.dp)
            .widthIn(min = 180.dp, max = 320.dp)
            .shadow(6.dp, shape)
            .background(surface, shape)
            .border(1.dp, accent.copy(alpha = .6f), shape)
            .clip(shape)
            .clickable(onClickLabel = "Open alert", onClick = onOpen)
            .padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                header,
                color = muted,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                alert.message,
                color = ink,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier
                .size(40.dp)
                .clickable(role = Role.Button, onClick = onDismiss)
                .clearAndSetSemantics {
                    role = Role.Button
                    contentDescription = "Dismiss alert"
                    onClick { onDismiss(); true }
                },
            contentAlignment = Alignment.Center,
        ) {
            KeyIcon(closeAlertIcon, null, 14.dp, muted)
        }
    }
}

@Composable
internal fun WorkspaceName(space: CoreSpace, accent: Color) {
    var previous by remember { mutableStateOf(space.id) }
    val opacity = remember { Animatable(0f) }
    val visible by remember { derivedStateOf { opacity.value > 0f } }
    LaunchedEffect(space.id) {
        if (space.id == previous) return@LaunchedEffect
        previous = space.id
        opacity.animateTo(1f, tween(100))
        opacity.animateTo(0f, tween(200, delayMillis = 650))
    }
    if (visible) {
        val shape = RoundedCornerShape(50)
        Row(Modifier.padding(12.dp).widthIn(max = 420.dp).graphicsLayer { alpha = opacity.value }
            .background(Color(0xff101318).copy(alpha = .82f), shape)
            .border(1.dp, accent.copy(alpha = .52f), shape)
            .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            KeyIcon(stack, null, 20.dp, accent)
            Text(space.title, color = Color.White, style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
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
private fun MoveTabDialog(tab: CoreTab, targets: List<CoreSpace>, accent: Color,
    dismiss: () -> Unit, move: (String) -> Unit) {
    val ids = targets.map { it.id }
    val zones = remember(ids) { mutableMapOf<String, Rect>() }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var drag by remember(ids) { mutableStateOf<Offset?>(null) }
    var hovered by remember(ids) { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    val destination = targets.find { it.id == selected }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Move to workspace") },
        text = {
            Column {
                Text("Drag the tab onto a workspace or tap a destination. This also moves it on the desktop.")
                Spacer(Modifier.height(12.dp))
                Box(Modifier.fillMaxWidth().zIndex(1f).onGloballyPositioned { origin = it.positionInRoot() }
                    .pointerInput(ids) {
                        detectDragGestures(
                            onDragStart = { drag = Offset.Zero },
                            onDragCancel = { hovered = null; drag = null },
                            onDragEnd = {
                                hovered?.let { selected = it }
                                hovered = null
                                drag = null
                            },
                        ) { change, delta ->
                            change.consume()
                            drag = (drag ?: Offset.Zero) + delta
                            hovered = zones.entries.firstOrNull { origin + change.position in it.value }?.key
                        }
                    }) {
                    val shape = RoundedCornerShape(14.dp)
                    Row(Modifier.offset { IntOffset(0, (drag?.y ?: 0f).roundToInt()) }
                        .shadow(if (drag == null) 0.dp else 8.dp, shape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)
                        .background(accent.copy(alpha = .14f), shape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Glyph(R.drawable.ic_drag_tab, null, Modifier.size(20.dp))
                        Text(tab.title, Modifier.padding(start = 8.dp).weight(1f), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                    targets.forEach { space ->
                        val checked = (if (drag == null) selected else hovered) == space.id
                        Row(Modifier.fillMaxWidth().onGloballyPositioned { zones[space.id] = it.boundsInRoot() }
                            .background(if (checked) accent.copy(alpha = .14f) else Color.Transparent, RoundedCornerShape(12.dp))
                            .selectable(checked, role = Role.RadioButton, onClick = { selected = space.id })
                            .heightIn(min = 60.dp).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = checked, onClick = null,
                                colors = RadioButtonDefaults.colors(selectedColor = accent))
                            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                                Text(space.title, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val count = space.tabs.size
                                Text(if (count == 1) "1 tab" else "$count tabs",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = destination != null && drag == null, onClick = { destination?.let { move(it.id) } }) { Text("Move") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun CopyPathItem(path: String?, dismiss: () -> Unit) {
    val context = LocalContext.current
    DropdownMenuItem(text = { Text("Copy path") }, enabled = path != null,
        leadingIcon = { Glyph(R.drawable.ic_copy, null) },
        onClick = {
            if (path == null) return@DropdownMenuItem
            dismiss()
            context.copyToClipboard(path, "Path")
            Toast.makeText(context, "Path copied", Toast.LENGTH_SHORT).show()
        })
}

@Composable
private fun <T : Any> TabRail(modifier: Modifier, tabs: List<T>, current: T?, id: (T) -> Any,
    select: (T) -> Unit, move: (T, Int) -> Unit, label: @Composable (T, Boolean) -> Unit,
    actions: @Composable (T, () -> Unit) -> Unit) {
    val onSelect by rememberUpdatedState(select)
    val onMove by rememberUpdatedState(move)
    val latestTabs by rememberUpdatedState(tabs)
    val rail = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    // Terminal titles and agent status can change while a finger is down.
    val ids = tabs.map(id)
    var menu by remember(ids) { mutableStateOf<Any?>(null) }
    var drag by remember(ids) { mutableStateOf<TabDrag?>(null) }
    val rightEdge by remember { derivedStateOf { rail.layoutInfo.viewportEndOffset } }
    LaunchedEffect(current?.let(id), rightEdge) {
        if (current == null || rightEdge <= 0) return@LaunchedEffect
        val index = tabs.indexOf(current)
        if (index < 0) return@LaunchedEffect
        fun selectedItem() = rail.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
        val visible = selectedItem()
        if (visible == null) rail.scrollToItem(index)
        val item = visible ?: selectedItem() ?: return@LaunchedEffect
        val distance = item.offset + (item.size - rightEdge) / 2f
        if (visible == null) rail.scrollBy(distance) else rail.animateScrollBy(distance)
    }
    val held = drag
    val target = remember(ids) { derivedStateOf { drag?.destination(rail.layoutInfo) } }.value
    LaunchedEffect(target) {
        if (held?.moved == true) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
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
        LazyRow(Modifier.fillMaxWidth().pointerInput(ids) {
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
                        val tab = latestTabs[it.index]
                        if (it.moved) {
                            // Keep the viewport fixed when the first visible tab changes position.
                            val to = it.destination(rail.layoutInfo)
                            rail.requestScrollToItem(rail.firstVisibleItemIndex, rail.firstVisibleItemScrollOffset)
                            onMove(tab, to)
                        } else menu = ids[it.index]
                    }
                    drag = null
                },
            )
        }, state = rail, userScrollEnabled = held == null) {
            itemsIndexed(tabs, key = { _, tab -> id(tab) }) { index, tab ->
                val shift = when {
                    held == null || target == null -> 0
                    index > held.index && index <= target -> -held.width
                    index < held.index && index >= target -> held.width
                    else -> 0
                }
                val offset = animateFloatAsState(shift.toFloat(), spring(stiffness = 650f), label = "Tab position")
                Box(Modifier.graphicsLayer {
                    translationX = if (held == null) 0f else offset.value
                    alpha = if (index == held?.index) 0f else 1f
                }.pointerInput(ids) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        // The parent may have already cleared its drag on this release.
                        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                        if (drag == null && up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                            onSelect(latestTabs[index])
                        }
                    }
                }.semantics {
                    onClick { onSelect(tab); true }
                    onLongClick("Tab actions") { menu = ids[index]; true }
                }) {
                    label(tab, current == tab)
                    DropdownMenu(expanded = menu == ids[index], onDismissRequest = { menu = null }) {
                        actions(tab) { menu = null }
                    }
                }
            }
        }
        if (held != null) {
            val shape = RoundedCornerShape(50)
            val width = with(LocalDensity.current) { held.width.toDp() }
            Box(Modifier.offset { IntOffset(held.x.roundToInt(), 0) }.width(width)
                .shadow(6.dp, shape).background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)
                .border(1.dp, MaterialTheme.colorScheme.outline, shape), contentAlignment = Alignment.Center) {
                label(tabs[held.index], true)
            }
        }
    }
}

@Composable
private fun TabLabel(title: String, colorIndex: Int, selected: Boolean, split: Boolean = false,
    pane: String? = null, mark: AgentMark? = null) {
    val color = hostColors[colorIndex]
    val detail = pane?.takeIf { split && it != title && LocalDensity.current.fontScale <= 1.15f }
    val width = if (split) Modifier.width(144.dp) else Modifier.widthIn(64.dp, 180.dp)
    val pill = if (selected) color.copy(alpha = .18f) else Color.Transparent
    Box(Modifier.height(tabHeight).then(width)
        .padding(horizontal = 2.dp, vertical = if (split) 1.dp else 4.dp)
        .background(pill, RoundedCornerShape(50))
        .padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (mark != null) AgentIcon(mark, Modifier.padding(end = 5.dp).size(16.dp))
            Column(Modifier.weight(1f, fill = false)) {
                Text(title, color = if (selected) color else color.copy(alpha = .65f), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                if (detail != null) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall)
            }
            if (split) Text(if (selected) "⌄" else "◫", Modifier.padding(start = 5.dp), color = color)
        }
    }
}
