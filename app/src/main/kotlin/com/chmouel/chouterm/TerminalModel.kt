package com.chmouel.chouterm

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import androidx.core.util.writeBytes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.SecretKey

internal fun List<TerminalSession>.onHost(id: String) = filter { it.host.id == id }

internal data class AgentSend(val sessionId: Long, val terminal: String, val created: Long, val label: String, val text: String)

internal fun TerminalSession.agentTargets(): List<Destination> =
    if (canDeliver) layout.value?.agents.orEmpty() else emptyList()

internal fun agentLabel(item: Destination) =
    listOfNotNull(item.pane.agent, item.workspace.takeIf { it.isNotBlank() }).joinToString(" · ")

internal class TerminalModel(app: Application) : AndroidViewModel(app) {
    private val store = Hosts(app)
    private val writes = Mutex()
    private val retiredKeys = mutableSetOf<String>()
    private val saves = Channel<Library>(Channel.CONFLATED)
    val library = MutableStateFlow(Library())
    val tabs = MutableStateFlow(emptyList<TerminalSession>())
    private val projectFiles = Dispatchers.IO.limitedParallelism(1)
    private val projectLists = mutableMapOf<String, MutableStateFlow<ProjectList>>()
    private val lastSelected = mutableMapOf<String, TerminalSession>()
    val selected = MutableStateFlow<TerminalSession?>(null)
    val error = MutableStateFlow<String?>(null)
    val loaded = MutableStateFlow(false)
    val alertOpened = MutableStateFlow(0L)
    // Text waiting for the agent picker. Kept here so it survives view rebinds without entering saved state.
    val agentText = MutableStateFlow<String?>(null)
    val agentSends = MutableStateFlow<Map<String, AgentSend>>(emptyMap())
    val transfers = Uploads(app, this, viewModelScope)
    val notifications = NotificationDispatcher(
        isSessionConnected = { id -> tabs.value.any { it.id == id && it.active } },
        isTargetVisible = ::isAlertTargetVisible,
        poster = AndroidAlertPoster(app),
    )
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    val network = MutableStateFlow(connectivity.activeNetwork)
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = defaultNetwork(network)
        override fun onLost(network: Network) {
            if (network == this@TerminalModel.network.value) defaultNetwork(null)
        }
    }

    init {
        connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        viewModelScope.launch {
            val sessions = (app as ChouTermApp).sessions
            tabs.collectLatest { open ->
                if (open.isEmpty()) sessions.connected(false)
                else combine(open.map { it.state }) { states ->
                    states.indices.any { index ->
                        when (states[index]) {
                            ShellState.Active, ShellState.Connecting, ShellState.Reconnecting -> true
                            ShellState.Locked -> open[index].restoring != null
                            else -> false
                        }
                    }
                }.distinctUntilChanged().collect { sessions.connected(it) }
            }
        }
        viewModelScope.launch {
            val saved = try { store.load() } catch (_: Exception) {
                error.value = "Could not read hosts. Saved data was left untouched."
                return@launch
            }
            (app as ChouTermApp).sessions.configure(saved.backgroundMinutes)
            library.value = saved
            saved.startupHost?.let { open(it, it.focus) }
            loaded.value = true
            for (value in saves) {
                try {
                    writes.withLock {
                        if (library.value !== value) return@withLock
                        store.save(value)
                    }
                    if (library.value !== value) continue
                    for (id in retiredKeys.toList()) {
                        if (value.keys.none { it.id == id }) {
                            withContext(Dispatchers.IO) { KeyVault.delete(id) }
                            retiredKeys.remove(id)
                        }
                    }
                } catch (_: Exception) {
                    error.value = "Changes could not be saved to this device."
                }
            }
        }
    }

    private fun update(value: Library) {
        library.value = value
        saves.trySend(value)
    }

    fun hostStyle(id: String, value: Appearance?) {
        val current = library.value
        if (current.hosts.none { it.id == id }) return
        val styles = if (value == null) current.hostStyles - id
            else current.hostStyles + (id to Appearance().withDisplay(value))
        update(current.copy(hostStyles = styles))
    }

    fun fontSize(id: String, size: Int) {
        val current = library.value
        val next = current.styleFor(id).copy(size = size)
        if (id in current.hostStyles) hostStyle(id, next) else style(next)
    }

    fun style(value: Appearance) = update(library.value.copy(appearance = value))

    fun agentShortcuts(agent: AgentMark, config: AgentShortcutConfig) {
        val current = library.value
        val updated = if (config == agent.defaultShortcuts()) current.agentShortcuts - agent
            else current.agentShortcuts + (agent to config)
        update(current.copy(agentShortcuts = updated))
    }

    fun backgroundMinutes(value: Int) {
        getApplication<ChouTermApp>().sessions.configure(value)
        update(library.value.copy(backgroundMinutes = value))
    }

    fun keyboardBars(primary: KeyboardBar, secondaryEnabled: Boolean) =
        update(library.value.copy(primaryKeyboard = primary, secondaryEnabled = secondaryEnabled))

    fun keyboard(value: KeyboardLayout) = update(library.value.copy(keyboard = value))

    fun wheel(value: List<WheelAction>) = update(library.value.copy(wheel = value))
    fun gestures(value: Map<TerminalGesture, GestureAction>) = update(library.value.copy(gestures = value))

    fun toggleWorkspace(hostId: String, spaceId: String) = update(library.value.toggleWorkspace(hostId, spaceId))

    fun snippets(value: List<Snippet>) = update(library.value.copy(snippets = value))

    fun addKey(key: VaultKey) {
        val current = library.value
        update(current.copy(keys = current.keys + key))
    }

    fun updateKey(key: VaultKey) {
        val current = library.value
        if (current.keys.none { it.id == key.id }) return
        update(current.copy(keys = current.keys.map { if (it.id == key.id) key else it }))
    }

    var pendingBackup: ByteArray? = null

    fun writeBackup(uri: android.net.Uri?) {
        val bytes = pendingBackup
        pendingBackup = null
        if (uri == null) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    requireNotNull(bytes)
                    require(uri.scheme == "content")
                    requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
                "Backup saved."
            } catch (_: Exception) {
                "Backup not saved. Choose a new file and try again."
            }
            android.widget.Toast.makeText(app, result, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    suspend fun restore(context: android.content.Context, backup: Backup, requestPin: suspend () -> SecretKey) {
        var pinKey: SecretKey? = null
        val added = mutableListOf<VaultKey>()
        try {
            for (key in backup.keys) {
                val local = KeyVault.importKey(context, key.name, "", key.pem) {
                    pinKey ?: requestPin().also { pinKey = it }
                }
                added += local.copy(source = key.id, askPassphrase = key.needsPassphrase)
            }
            val sources = (library.value.keys + added).associateBy { it.source }
            val hosts = withContext(Dispatchers.IO) {
                backup.hosts.map { host ->
                    if (host.keyId.isEmpty()) host
                    else Credentials.seal(host.copy(keyId = sources.getValue(host.keyId).id), "")
                }
            }
            withContext(NonCancellable) {
                writes.withLock {
                    val current = library.value
                    val missing = backup.missing(current.copy(keys = current.keys + added))
                    check(missing.hosts.size == hosts.size && missing.snippets.size == backup.snippets.size && added.none { key ->
                        current.keys.any { it.source == key.source || it.name.equals(key.name, true) }
                    })
                    fun merge(base: Library) = base.copy(hosts = base.hosts + hosts, keys = base.keys + added,
                        snippets = base.snippets + backup.snippets)
                    store.save(merge(current))
                    // Preserve focus or appearance changes made during the disk write.
                    update(merge(library.value))
                    added.clear()
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                for (key in added) runCatching { KeyVault.delete(key.id) }
            }
        }
    }

    fun deleteKey(key: VaultKey) {
        val next = library.value.withoutKey(key)
        retiredKeys.add(key.id)
        update(next)
    }

    suspend fun save(profile: Profile, password: String): Profile? {
        val existing = library.value.hosts.find { it.id == profile.id }
        val host = try {
            if (existing != null && existing.identity.contentEquals(profile.identity) &&
                password.isEmpty() && existing.keyId == profile.keyId) profile.copy(encrypted = existing.encrypted)
            else withContext(Dispatchers.IO) { Credentials.seal(profile, password) }
        } catch (_: Exception) {
            error.value = "Could not encrypt credentials"
            return null
        }
        val current = library.value
        val pin = current.hosts.firstOrNull { it.endpoint == host.endpoint && it.fingerprint.isNotEmpty() }
        val saved = host.copy(fingerprint = pin?.fingerprint.orEmpty())
        if (existing != null && existing.projectCacheKey() != saved.projectCacheKey()) clearProjects(existing)
        val hosts = current.hosts.toMutableList()
        val index = hosts.indexOfFirst { it.id == saved.id }
        if (index < 0) hosts.add(saved) else hosts[index] = saved
        update(current.copy(hosts = hosts))
        return saved
    }

    fun moveHost(hostId: String, to: Int) {
        val current = library.value
        val from = current.hosts.indexOfFirst { it.id == hostId }
        if (from < 0 || from == to || to !in current.hosts.indices) return
        update(current.copy(hosts = current.hosts.toMutableList().apply { add(to, removeAt(from)) }))
    }

    fun avatar(hostId: String, value: String) {
        val current = library.value
        update(current.copy(hosts = current.hosts.map { if (it.id == hostId) it.copy(avatar = value) else it }))
    }

    fun toggleAutoConnect(hostId: String) {
        val current = library.value
        val next = when {
            current.autoConnect == hostId -> ""
            current.hosts.any { it.id == hostId && it.canAutoConnect } -> hostId
            else -> return
        }
        update(current.copy(autoConnect = next))
    }

    fun delete(host: Profile) {
        val current = library.value
        clearProjects(host)
        tabs.value.onHost(host.id).forEach(::close)
        update(current.copy(hosts = current.hosts.filterNot { it.id == host.id },
            hostStyles = current.hostStyles - host.id,
            autoConnect = if (current.autoConnect == host.id) "" else current.autoConnect))
    }

    fun projectList(hostId: String) = projectLists.getOrPut(hostId) { MutableStateFlow(ProjectList()) }

    fun sortProjects(hostId: String, sort: ProjectSort) {
        val current = library.value
        update(current.copy(hosts = current.hosts.map { if (it.id == hostId) it.copy(projectSort = sort) else it }))
    }

    fun usedProject(hostId: String, path: String) {
        val current = library.value
        update(current.copy(hosts = current.hosts.map { if (it.id == hostId) it.usedProject(path) else it }))
    }

    private fun Profile.projectCacheKey(): String {
        val key = identity + "\u0000$fingerprint\u0000$projectsDirectory".toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(key).toHexString()
    }

    private fun projectFile(host: Profile) =
        AtomicFile(File(getApplication<Application>().cacheDir, "projects-${host.projectCacheKey()}"))

    private fun clearProjects(host: Profile) {
        projectLists.remove(host.id)
        if (host.projectsDirectory.isNotEmpty()) viewModelScope.launch(projectFiles) { projectFile(host).delete() }
    }

    fun loadProjects(session: TerminalSession, refresh: Boolean = false) {
        if (!session.active || session !in tabs.value) return
        val host = session.host
        val list = projectList(host.id)
        if (list.value.scanningSession == session.id || (!refresh && list.value.projects != null)) return
        list.value = list.value.copy(scanningSession = session.id, failed = false)
        viewModelScope.launch {
            val cached = if (refresh) null else withContext(projectFiles) {
                try { decodeProjects(projectFile(host).readFully()) } catch (_: IOException) { null }
            }
            val (bytes, projects) = if (cached != null) null to cached else withContext(Dispatchers.IO) {
                val scan = session.projects()
                scan to scan?.let(::decodeProjects)
            }
            if (projectLists[host.id] !== list || list.value.scanningSession != session.id) return@launch
            if (!session.active || session !in tabs.value) {
                list.value = list.value.copy(scanningSession = null)
            } else if (projects == null) {
                list.value = list.value.copy(scanningSession = null, failed = true)
            } else {
                list.value = ProjectList(projects)
                if (bytes != null) withContext(projectFiles) {
                    try {
                        projectFile(host).writeBytes(bytes)
                    } catch (_: IOException) {
                        // The list remains available in memory.
                    }
                }
            }
        }
    }

    fun hostSession(id: String): TerminalSession? {
        val last = lastSelected[id]
        if (last?.active == true) return last
        val shells = tabs.value.onHost(id)
        return shells.firstOrNull { it.active } ?: last ?: shells.firstOrNull()
    }

    private var overlayOpen = false

    private fun isAlertTargetVisible(target: AlertTarget): Boolean {
        if (overlayOpen) return false
        val current = selected.value ?: return false
        if (current.id != target.sessionId || !current.active) return false
        return when (target) {
            is AlertTarget.Shell -> true
            is AlertTarget.HerdrPane -> {
                val focus = current.layout.value?.focus ?: return false
                focus.terminal == target.terminal && focus.created == target.created
            }
        }
    }

    private fun clearVisibleTarget() {
        if (overlayOpen) return
        val current = selected.value ?: return
        if (!current.active) return
        if (!current.host.core) {
            notifications.clearTarget(AlertTarget.Shell(current.id))
        } else {
            val focus = current.layout.value?.focus ?: return
            notifications.clearTarget(AlertTarget.HerdrPane(current.id, focus.terminal, focus.created))
        }
    }

    fun setOverlayOpen(open: Boolean) {
        if (overlayOpen == open) return
        overlayOpen = open
        if (!open && notifications.foreground) clearVisibleTarget()
    }

    fun setForeground(foreground: Boolean) {
        notifications.setForeground(foreground)
        if (foreground) clearVisibleTarget()
    }

    fun dismissPopup(id: Long? = null) = notifications.dismissPopup(id)

    fun openAlert(intent: Intent?) {
        val target = parseAlertIntent(intent) ?: return
        openAlertTarget(target)
    }

    fun openAlert(alert: TerminalAlert) = openAlertTarget(alert.target)

    fun openAlertTarget(target: AlertTarget): Boolean {
        val session = tabs.value.find { it.id == target.sessionId && it.active } ?: return false
        return when (target) {
            is AlertTarget.Shell -> {
                select(session)
                notifications.clearTarget(target)
                alertOpened.update { it + 1 }
                true
            }
            is AlertTarget.HerdrPane -> {
                val layout = session.layout.value ?: return false
                val destination = layout.resolveTerminal(target.terminal, target.created) ?: return false
                if (!session.selectPane(destination.focus, layout)) return false
                select(session)
                notifications.clearTarget(target)
                alertOpened.update { it + 1 }
                true
            }
        }
    }

    fun hasAgentTargets() = tabs.value.any { it.agentTargets().isNotEmpty() }

    fun requestAgentSend(text: String) {
        if (text.isNotEmpty() && hasAgentTargets()) agentText.value = text
    }

    fun clearAgentSend() {
        agentText.value = null
    }

    private fun toast(message: String, long: Boolean = false) = android.widget.Toast.makeText(getApplication(), message,
        if (long) android.widget.Toast.LENGTH_LONG else android.widget.Toast.LENGTH_SHORT).show()

    fun sendToAgent(session: TerminalSession, item: Destination, text: String) {
        if (session !in tabs.value) return
        val label = agentLabel(item)
        val focus = item.focus
        if (agentSends.value.values.any { it.sessionId == session.id && it.terminal == focus.terminal && it.created == focus.created }) return
        val nonce = session.deliver(focus, text) ?: return failSend(text, "Agent no longer available")
        agentSends.update { it + (nonce to AgentSend(session.id, focus.terminal, focus.created, label, text)) }
        toast("Sending to $label…")
    }

    private fun failSend(text: String, reason: String) {
        getApplication<Application>().getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("ChouTerm", text))
        toast("$reason. Text copied.", long = true)
    }

    private fun delivered(outcome: CoreDelivery) {
        val send = agentSends.value[outcome.nonce] ?: return
        agentSends.update { it - outcome.nonce }
        when (outcome.reason) {
            "sent" -> toast("Sent to ${send.label}")
            "blocked" -> failSend(send.text, "${send.label} is waiting on a prompt")
            "unavailable" -> failSend(send.text, "Agent no longer available")
            "rejected" -> failSend(send.text, "${send.label} refused the text")
            else -> failSend(send.text, "Delivery unknown")
        }
    }

    // A send whose session is gone may or may not have reached the agent. It is never retried.
    private fun abandonSends(sessionId: Long) {
        val lost = agentSends.value.filterValues { it.sessionId == sessionId }
        if (lost.isEmpty()) return
        agentSends.update { it - lost.keys }
        lost.values.forEach { failSend(it.text, "Delivery unknown") }
    }

    private fun discardSession(id: Long) {
        notifications.discardSession(id)
        abandonSends(id)
    }

    private fun bindAlerts(session: TerminalSession) {
        session.onClosed = ::discardSession
        session.onDelivery = ::delivered
        session.onAlert = { source, target, label, title, message, accent ->
            val resolvedLabel = if (target is AlertTarget.Shell) {
                val shells = tabs.value.onHost(session.host.id)
                if (shells.size > 1) "${session.host.name} · ${shells.shellTitle(session)}" else label
            } else label
            notifications.dispatch(source, target, resolvedLabel, title, message, accent)
        }
    }

    fun select(session: TerminalSession?) {
        if (session != null && session !in tabs.value) return
        if (selected.value !== session) selected.value?.invalidateInput()
        if (session != null) lastSelected[session.host.id] = session
        selected.value = session
        if (notifications.foreground) clearVisibleTarget()
    }

    fun rememberFocus(session: TerminalSession, focus: CoreFocus) {
        if (session !in tabs.value) return
        val current = library.value
        val saved = focus.encode()
        val host = current.hosts.find { it.id == session.host.id } ?: return
        if (host.focus == saved) return
        val space = session.layout.value?.current
        val cwd = space?.destinations?.find { it.focus == focus }?.pane?.cwd
        val projects = projectLists[host.id]?.value?.projects.orEmpty()
        val path = listOfNotNull(cwd, space?.folder).firstOrNull { path ->
            path in host.recentProjects || projects.any { it.path == path }
        }
        val focused = host.copy(focus = saved)
        val next = if (path == null) focused else focused.usedProject(path)
        update(current.copy(hosts = current.hosts.map { if (it.id == host.id) next else it }))
    }

    internal fun defaultNetwork(next: Network?) {
        val previous = network.value
        if (previous == next) return
        network.value = next
        if (previous != null) tabs.value.forEach { it.networkChanged(offline = next == null) }
    }

    private fun watchConnection(session: TerminalSession) {
        if (!session.host.core) return
        val startedOn = network.value
        viewModelScope.launch {
            combine(session.state, network, tabs) { state, current, open ->
                if (session in open && current != null) state to current else null
            }.takeWhile { session in tabs.value }.distinctUntilChanged().collectLatest { attempt ->
                val (state, current) = attempt ?: return@collectLatest
                if (state == ShellState.Connecting && session.restoring != null) {
                    // This timer stops while the user is unlocking a key.
                    delay(15_000)
                    if (session in tabs.value && network.value == current) session.reconnectTimedOut()
                } else if (state == ShellState.Reconnecting) {
                    // A new route can work immediately, even after a long outage on the previous one.
                    delay(if (current != startedOn) 350L else session.retryDelay)
                    if (network.value == current && session.state.value == state) reconnect(session)
                }
            }
        }
    }

    fun reconnect(session: TerminalSession) {
        val index = tabs.value.indexOf(session)
        if (index < 0) return
        // Automatic recovery must use the original endpoint, credentials and pinned key.
        val host = if (session.state.value == ShellState.Reconnecting) session.host
            else library.value.hosts.find { it.id == session.host.id } ?: return
        if (!host.core) {
            if (selected.value !== session) return
            close(session)
            open(host)
            return
        }
        discardSession(session.id)
        val next = session.replacement(host)
        bindAlerts(next)
        tabs.value = tabs.value.toMutableList().apply { set(index, next) }
        if (lastSelected[host.id] === session) lastSelected[host.id] = next
        if (selected.value === session) select(next)
        watchConnection(next)
    }

    fun open(host: Profile, resume: String = "", showKeyboard: Boolean = false) {
        if (host.core) {
            tabs.value.firstOrNull { it.host.id == host.id }?.let {
                select(it)
                return
            }
        }
        val sibling = tabs.value.firstOrNull { it.host.copy(avatar = host.avatar) == host && it.active }
        val session = TerminalSession(host, sibling?.id ?: 0, resume)
        bindAlerts(session)
        session.showKeyboard = showKeyboard
        // Keep each host's tabs together so dragging a tab never changes the host order.
        val open = tabs.value
        val last = open.indexOfLast { it.host.id == host.id }
        tabs.value = if (last < 0) open + session else open.toMutableList().apply { add(last + 1, session) }
        select(session)
        watchConnection(session)
    }

    fun navigate(session: TerminalSession, action: String) {
        if (selected.value !== session) return
        val step = if (action.startsWith("prev_")) -1 else 1
        if (action == "next_host" || action == "prev_host") {
            val hosts = tabs.value.map { it.host.id }.distinct()
            val index = hosts.indexOf(session.host.id)
            for (offset in 1 until hosts.size) {
                val target = hostSession(hosts[Math.floorMod(index + step * offset, hosts.size)])
                if (target?.active == true) return select(target)
            }
            return
        }
        if (!session.canInput) return
        val layout = session.layout.value
        if (layout == null) {
            val shells = tabs.value.onHost(session.host.id)
            when (action) {
                "new_tab" -> open(session.host, showKeyboard = true)
                "prev_tab", "next_tab" -> select(shells[Math.floorMod(shells.indexOf(session) + step, shells.size)])
                else -> error.value = "This shortcut requires Herdr Core"
            }
            return
        }
        val focus = layout.focus ?: return
        val index = layout.tabs.indexOfFirst { it.id == focus.tab }
        if (index < 0) return
        val target = when (action.substringBefore(':')) {
            "tab.select" -> {
                val tab = layout.tabs.getOrNull(action.substringAfter(':').toInt() - 1)
                    ?: run { error.value = "Tab unavailable"; return }
                session.target(layout, tab)
            }
            "space.select" -> {
                val space = layout.spaces.getOrNull(action.substringAfter(':').toInt() - 1)
                    ?: run { error.value = "Workspace unavailable"; return }
                space.resume(session.lastFocus[space.id]).focus
            }
            "next_pane" -> {
                val tab = layout.tabs[index]
                val next = (tab.panes.indexOfFirst { it.id == focus.pane } + 1) % tab.panes.size
                layout.target(tab, tab.panes[next])
            }
            "prev_tab", "next_tab" -> {
                val tab = layout.tabs[Math.floorMod(index + step, layout.tabs.size)]
                session.target(layout, tab)
            }
            "prev_workspace", "next_workspace" -> {
                if (layout.spaces.size < 2) return
                val at = layout.spaces.indexOfFirst { it.id == layout.space }
                val space = layout.spaces[Math.floorMod(at + step, layout.spaces.size)]
                space.resume(session.lastFocus[space.id]).focus
            }
            "prev_agent", "next_agent" -> layout.nextAgent(step) ?: run {
                error.value = "No other live agents"
                return
            }
            else -> {
                session.coreAction(action, layout)
                return
            }
        }
        if (target != focus) session.selectPane(target, layout)
    }

    fun move(session: TerminalSession, to: Int) {
        val current = tabs.value
        val from = current.indexOf(session)
        val destination = current.onHost(session.host.id).getOrNull(to) ?: return
        if (from < 0 || destination === session) return
        tabs.value = current.toMutableList().apply { add(current.indexOf(destination), removeAt(from)) }
    }

    fun close(session: TerminalSession) {
        val index = tabs.value.indexOf(session)
        if (index < 0) return
        discardSession(session.id)
        tabs.value -= session
        lastSelected.remove(session.host.id, session)
        if (selected.value === session) {
            val remaining = tabs.value
            val neighbor = remaining.getOrNull((index - 1).coerceAtLeast(0))
            select(neighbor?.takeIf { it.host.id == session.host.id }
                ?: hostSession(session.host.id)
                ?: neighbor?.let { hostSession(it.host.id) })
        }
        session.close()
    }

    fun trust(session: TerminalSession, fingerprint: String) {
        val host = session.host
        if (selected.value != session || session.state.value != ShellState.Trust(fingerprint)) return
        val current = library.value
        val same = current.hosts.filter { it.endpoint == host.endpoint }
        if (host !in same) {
            close(session)
            error.value = "Host changed. Open the saved host again."
            return
        }
        if (same.any { it.fingerprint.isNotEmpty() && it.fingerprint != fingerprint }) {
            close(session)
            error.value = "Host key changed. Open Hosts and choose Forget host key for this endpoint, then verify the new fingerprint before connecting."
            return
        }
        update(current.copy(hosts = current.hosts.map {
            if (it.endpoint == host.endpoint) it.copy(fingerprint = fingerprint) else it
        }))
        close(session)
        open(host.copy(fingerprint = fingerprint))
    }

    fun forgetHostKey(endpoint: String) {
        val current = library.value
        if (current.hosts.none { it.endpoint == endpoint && it.fingerprint.isNotEmpty() }) return
        tabs.value.filter { it.host.endpoint == endpoint }.forEach(::close)
        current.hosts.filter { it.endpoint == endpoint }.forEach(::clearProjects)
        update(current.withoutHostKey(endpoint))
    }

    fun disconnectAll() {
        val open = tabs.value
        tabs.value = emptyList()
        lastSelected.clear()
        select(null)
        open.forEach {
            discardSession(it.id)
            it.close()
        }
    }

    override fun onCleared() {
        connectivity.unregisterNetworkCallback(callback)
        disconnectAll()
    }
}
