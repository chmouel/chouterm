package com.chmouel.chouterm

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal data class Grid(val cols: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int) {
    fun fit(columns: Int, lines: Int): Grid {
        val scale = minOf(1f, cols.toFloat() / columns, rows.toFloat() / lines)
        return Grid(columns, lines, (cellWidth * scale).toInt().coerceAtLeast(1),
            (cellHeight * scale).toInt().coerceAtLeast(1))
    }
}

internal data class TerminalFrame(
    val data: IntArray,
    val clipboard: String?,
    val images: TerminalImages?,
    val grid: Grid,
    val channel: Long,
    val bell: Boolean = false,
)

internal sealed interface ShellState {
    data object Locked : ShellState
    data object Connecting : ShellState
    data object Reconnecting : ShellState
    data object Active : ShellState
    data class Trust(val fingerprint: String) : ShellState
    data class Ended(val message: String) : ShellState
}

internal fun openFailure(error: String, retry: Boolean): ShellState = when {
    error.startsWith("first ") -> ShellState.Trust(error.substringAfter("first "))
    retry && error.startsWith("retry ") -> ShellState.Reconnecting
    error.startsWith("Host key changed. Connection blocked.") -> ShellState.Ended(
        "$error\nOpen Hosts and choose Forget host key for this endpoint, then verify the new fingerprint before connecting."
    )
    else -> ShellState.Ended(error.removePrefix("retry "))
}

internal data class InputTarget(val session: TerminalSession, val epoch: Long, val channel: Long) {
    fun current() = session.canInput && session.inputEpoch.value == epoch && (session.layout.value?.channel ?: 0L) == channel
    fun current(model: TerminalModel) = model.selected.value === session && current()
}

internal class TerminalSession(val host: Profile, private val share: Long = 0, resume: String = "",
    previous: CoreLayout? = null, private val attempt: Int = 0) : AutoCloseable {
    private companion object { val ids = AtomicLong() }
    val id = ids.incrementAndGet()
    val coreFocus = when {
        !host.core -> null
        resume.isEmpty() -> "fresh:${host.focus}"
        previous == null -> "startup:$resume"
        else -> resume
    }
    val inputEpoch = MutableStateFlow(0L)
    fun invalidateInput() = inputEpoch.update { it + 1 }
    fun inputTarget() = InputTarget(this, inputEpoch.value, layout.value?.channel ?: 0L)
    val shellCwd = MutableStateFlow<String?>(null)
    val uploads = MutableStateFlow<List<UploadedFile>>(emptyList())
    val layout = MutableStateFlow<CoreLayout?>(null)
    @Volatile var restoring = previous
        private set
    val retryDelay get() = if (restoring == null) 750L else minOf(30_000L, 750L shl attempt.coerceAtMost(6))
    @Volatile private var switching = false
    val canInput get() = active && (!host.core || (!switching && layout.value?.focus != null))
    val state = MutableStateFlow<ShellState>(ShellState.Connecting)
    @Volatile var onAlert: ((AlertSource, AlertTarget, String, String, String, Int) -> Unit)? = null
    @Volatile var onClosed: ((Long) -> Unit)? = null
    @Volatile var onDelivery: ((CoreDelivery) -> Unit)? = null
    @Volatile private var closed = false
    @Volatile private var reader: Thread? = null
    @Volatile private var appearance: Appearance? = null
    val active get() = !closed && state.value == ShellState.Active
    @Volatile var showKeyboard = false
    var suggestions = true
    var alternateScreen = false
    var preview: TerminalView.Preview? = null
    private val thread = HandlerThread("ChouTerm VT").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var grid: Grid? = null
    // Rex can defer the phone's size request while another client owns the PTY.
    private var rexGrid: Grid? = null
    private var screen: ((TerminalFrame) -> Unit)? = null
    private val imageCache = TerminalImageCache()
    private var full = false
    private var scheduled = false
    private var dirty = false
    private var bellPending = false

    // A replacement owns a new native connection, VT and input epoch. Only display and navigation state travel.
    fun replacement(saved: Profile): TerminalSession {
        val previous = (layout.value ?: restoring)?.takeIf { it.focus != null }
        val next = TerminalSession(saved, resume = previous?.focus?.encode() ?: saved.focus, previous = previous,
            attempt = if (restoring == null) 1 else attempt + 1)
        next.preview = preview?.takeIf { it.focus != null && it.focus == previous?.focus }
        next.lastFocus.putAll(lastFocus)
        next.lastPane.putAll(lastPane)
        next.suggestions = suggestions
        next.alternateScreen = alternateScreen
        val size = grid
        val style = appearance
        close()
        // A background host has no view to start its connection.
        if (size != null && style != null) next.attach(size, style, null)
        return next
    }

    fun networkChanged(offline: Boolean) {
        if (!host.core || closed || (layout.value ?: restoring)?.focus == null) return
        val current = state.value
        if (offline && current == ShellState.Locked) {
            state.compareAndSet(current, ShellState.Reconnecting)
            return
        }
        if (current != ShellState.Active && current != ShellState.Connecting) return
        if (state.compareAndSet(current, ShellState.Reconnecting)) {
            invalidateInput()
            stopTransport()
            main.post { onClosed?.invoke(id) }
        }
    }

    fun reconnectTimedOut() {
        if (closed || restoring == null) return
        val failure = if (host.keyId.isEmpty()) ShellState.Reconnecting
            else ShellState.Ended("Reconnect timed out. Check your connection and try again.")
        if (state.compareAndSet(ShellState.Connecting, failure)) stopTransport()
    }

    private fun stopTransport() {
        SshNative.close(id)
        reader?.interrupt()
    }

    fun unlock(credentials: Pair<String, String>) {
        if (closed || !state.compareAndSet(ShellState.Locked, ShellState.Connecting)) return
        worker.post {
            if (closed || state.value != ShellState.Connecting) return@post
            connect(host, requireNotNull(grid), credentials)
        }
    }

    private fun connect(remote: Profile, size: Grid, unlocked: Pair<String, String>? = null) {
        try {
            val (password, key) = when {
                share != 0L || remote.fingerprint.isEmpty() -> "" to ""
                unlocked != null -> unlocked
                else -> {
                    val login = Credentials.open(remote)
                    if (remote.keyId.isNotEmpty()) {
                        state.compareAndSet(ShellState.Connecting, ShellState.Locked)
                        return
                    }
                    login to ""
                }
            }
            SshNative.reserve(id)
            if (closed || state.value != ShellState.Connecting) return SshNative.close(id)
            val error = SshNative.open(id, share, remote.address, remote.port, remote.user,
                remote.fingerprint, password, key, size.cols, size.rows,
                size.cols * size.cellWidth, size.rows * size.cellHeight, if (host.rex) "rex:$coreFocus" else coreFocus,
                if (host.rex) host.rexSocket else "")
            if (error != null) {
                state.compareAndSet(ShellState.Connecting, openFailure(error, restoring != null && host.keyId.isEmpty()))
                return
            }
            // A reattached connection isn't interactive until Herdr confirms the actual pane.
            if (closed || state.value != ShellState.Connecting) return SshNative.close(id)
            if (restoring == null) state.compareAndSet(ShellState.Connecting, ShellState.Active)
            // Bound queued packets even if the terminal worker stalls during a write.
            val capacity = Semaphore(8)
            reader = thread(name = "ChouTerm SSH") {
                try {
                    while (receiving) {
                        capacity.acquire()
                        val bytes = SshNative.read(id) ?: break
                        if (!worker.post {
                            if (receiving) receive(bytes)
                            capacity.release()
                        }) break
                    }
                } catch (_: InterruptedException) {
                    return@thread
                }
                worker.post { end() }
            }
        } catch (_: ReimportRequired) {
            state.value = ShellState.Ended("Edit this host and reimport its private key.")
        } catch (_: Exception) {
            SshNative.close(id)
            state.value = ShellState.Ended("Could not open saved credentials")
        }
    }

    private val receiving get() = !closed && (state.value == ShellState.Active || state.value == ShellState.Connecting)

    private fun end() {
        if (!receiving) return
        state.value = when {
            !host.core -> ShellState.Ended("Shell disconnected")
            (layout.value ?: restoring)?.focus != null -> ShellState.Reconnecting
            host.rex -> ShellState.Ended("Rex disconnected")
            else -> ShellState.Ended("Herdr disconnected")
        }
        stopTransport()
        main.post { onClosed?.invoke(id) }
    }

    private fun send(bytes: ByteArray, channel: Long = layout.value?.channel ?: 0L) {
        if (!active || bytes.isEmpty()) return
        if (!SshNative.send(id, bytes, channel)) end()
    }

    private fun resizeRemote(size: Grid) {
        if (active && !SshNative.resize(id, size.cols, size.rows,
                size.cols * size.cellWidth, size.rows * size.cellHeight)) end()
    }

    fun attach(size: Grid, style: Appearance, draw: ((TerminalFrame) -> Unit)?) {
        worker.post {
            if (closed) return@post
            val first = grid == null
            if (size != grid) {
                grid = size
                val actual = rexGrid
                if (actual == null) TerminalNative.resize(size.cols, size.rows, size.cellWidth, size.cellHeight)
                else resizeRex(actual.cols, actual.rows)
                if (!first) resizeRemote(size)
            }
            if (style != appearance) {
                TerminalNative.applyStyle(style)
                appearance = style
            }
            if (screen !== draw) bellPending = false
            screen = draw
            full = true
            if (first) connect(host, size)
            invalidate()
        }
    }

    fun detach(draw: (TerminalFrame) -> Unit) {
        worker.post { if (screen === draw) screen = null }
    }

    val lastFocus = mutableMapOf<String, CoreFocus>()
    val lastPane = mutableMapOf<Pair<String, String>, CoreFocus>()

    fun tabPane(layout: CoreLayout, tab: CoreTab) = layout.tabPane(tab, lastPane[layout.space to tab.id])

    fun target(layout: CoreLayout, tab: CoreTab) = layout.target(tab, tabPane(layout, tab))

    fun projects(): ByteArray? {
        if (!active || host.projectsDirectory.isEmpty()) return null
        return SshNative.projects(id, host.projectsDirectory)
    }

    fun coreAction(action: String, current: CoreLayout, name: String? = null, cwd: String? = null): Boolean {
        val latest = layout.value ?: return false
        if (!active || switching || !current.sameActionSource(latest)) return false
        if (action == "new_workspace") {
            if (!current.canCreateWorkspace) return false
        } else if (!canInput) return false
        val directory = if (host.rex && action == "new_tab") {
            latest.current?.destinations?.find { it.focus == latest.focus }?.pane?.cwd
        } else cwd
        val command = org.json.JSONObject().put("action", action).put("channel", current.channel)
            .put("version", current.version).put("name", name).put("cwd", directory)
            .put("nonce", java.util.UUID.randomUUID().toString()).toString()
        showKeyboard = action == "new_tab" || action == "new_workspace"
        return switchTarget(command)
    }

    fun selectPane(target: CoreFocus, source: CoreLayout): Boolean {
        if (!active || switching || layout.value != source) return false
        if (target == source.focus) return true
        val command = org.json.JSONObject().put("target", target.json())
            .put("channel", source.channel).put("version", source.version)
        return switchTarget(command.toString())
    }

    private fun switchTarget(command: String): Boolean {
        if (!active || switching) return false
        switching = true
        return worker.post {
            if (!SshNative.select(id, command)) end()
        }
    }

    val canDeliver get() = active && host.core && !host.rex

    // Herdr types into the agent's terminal by address and refuses a restarted one.
    // Returns the nonce the delivery outcome will carry, or null if nothing was sent.
    fun deliver(target: CoreFocus, text: String): String? {
        if (!canDeliver || text.isEmpty()) return null
        if (layout.value?.resolveTerminal(target.terminal, target.created)?.pane?.agent == null) return null
        val nonce = java.util.UUID.randomUUID().toString()
        val command = org.json.JSONObject().put("deliver", target.json()).put("text", text).put("nonce", nonce).toString()
        if (!worker.post { if (!SshNative.select(id, command)) end() }) return null
        return nonce
    }

    fun moveTab(current: CoreLayout, source: CoreFocus, destination: String) {
        if (!canInput || !current.sameActionSource(layout.value)) return
        val command = org.json.JSONObject().put("source", source.json()).put("destination", destination)
            .put("version", current.version).put("channel", current.channel).toString()
        if (host.rex && current.focus?.tab == source.tab) {
            switchTarget(command)
            return
        }
        worker.post {
            if (!SshNative.select(id, command)) end()
        }
    }

    fun closeTab(current: CoreLayout, tab: CoreTab) {
        if (!canInput || !current.sameActionSource(layout.value)) return
        val panes = org.json.JSONArray(tab.panes.map { current.target(tab, it).json() })
        val command = org.json.JSONObject().put("close", panes)
            .put("version", current.version).put("channel", current.channel).toString()
        worker.post {
            if (!SshNative.select(id, command)) end()
        }
    }

    fun reorder(current: CoreLayout, from: String, to: String) {
        if (!canInput || !current.sameActionSource(layout.value)) return
        val command = org.json.JSONObject().put("version", current.version).put("channel", current.channel)
            .put("from", from).put("to", to)
        worker.post {
            if (!SshNative.select(id, command.toString())) end()
        }
    }

    fun rename(current: CoreLayout, spaceId: String, name: String, tabId: String? = null) {
        if (!canInput || !current.sameActionSource(layout.value)) return
        val command = org.json.JSONObject().put("space", spaceId).put("name", name)
            .put("version", current.version).put("channel", current.channel)
        if (tabId != null) command.put("tab", tabId)
        worker.post {
            if (!SshNative.select(id, command.toString())) end()
        }
    }

    private val idleSettings = mutableMapOf<Long, Pair<Grid?, Appearance?>>()
    private val idleFocus = mutableMapOf<Long, Pair<String, Long>>()

    private fun paneLabel(current: CoreLayout?, terminal: String, created: Long): String {
        val dest = current?.resolveTerminal(terminal, created) ?: return host.name
        return if (dest.workspace.isNotBlank() && dest.workspace != dest.pane.title) {
            "${dest.workspace} · ${dest.pane.title}"
        } else {
            dest.pane.title.ifBlank { host.name }
        }
    }

    private fun emitOsc(target: AlertTarget, label: String, rawJson: String?) {
        val items = decodeOscNotifications(rawJson)
        if (items.isEmpty()) return
        main.post {
            if (closed) return@post
            val callback = onAlert ?: return@post
            for ((title, body) in items) {
                callback(AlertSource.Terminal, target, label, title, body, host.color)
            }
        }
    }

    private fun idleOutput(bytes: ByteArray) {
        if (bytes.size < 5) return
        val channel = ((bytes[1].toInt() and 0xff) or
            ((bytes[2].toInt() and 0xff) shl 8) or
            ((bytes[3].toInt() and 0xff) shl 16) or
            ((bytes[4].toInt() and 0xff) shl 24)).toLong() and 0xffffffffL
        val raw = TerminalNative.idleOutput(bytes) ?: return
        val (terminal, created) = idleFocus[channel] ?: return
        val label = paneLabel(layout.value, terminal, created)
        emitOsc(AlertTarget.HerdrPane(id, terminal, created), label, raw)
    }

    private fun resizeRex(cols: Int, rows: Int) {
        val size = requireNotNull(grid).fit(cols, rows)
        TerminalNative.resize(cols, rows, size.cellWidth, size.cellHeight)
        rexGrid = size
        full = true
    }

    private fun receive(bytes: ByteArray) {
        if (!host.core) return output(bytes)
        if (host.rex && bytes[0].toInt() == 3) {
            val size = TerminalNative.restore(bytes)
            if (size == null || size[0] !in 1..1024 || size[1] !in 1..512) {
                state.value = ShellState.Ended("Cannot read Rex terminal snapshot")
                stopTransport()
                main.post { onClosed?.invoke(id) }
                return
            }
            appearance?.let(TerminalNative::applyStyle)
            resizeRex(size[0], size[1])
            restoring = null
            return invalidate()
        }
        if (host.rex && bytes[0].toInt() == 4) {
            fun dimension(offset: Int) = (bytes[offset].toInt() and 0xff) or (bytes[offset + 1].toInt() shl 8)
            resizeRex(dimension(1), dimension(3))
            return invalidate()
        }
        if (bytes[0].toInt() == 1) return output(bytes.copyOfRange(1, bytes.size))
        if (bytes[0].toInt() == 2) return idleOutput(bytes)
        val packet = try { CoreLayout.decodePacket(bytes) } catch (_: Exception) { return end() }
        val next = packet.layout
        val reattached = state.value == ShellState.Connecting
        val previousLayout = layout.value
        val previous = previousLayout?.channel ?: 0L
        val changed = next.channel != previous
        if (next.notice != null || next.focus == null) showKeyboard = false
        val cached = idleSettings.remove(next.channel)
        idleFocus.remove(next.channel)
        for (channelId in idleSettings.keys - next.idle) {
            TerminalNative.dropPane(channelId)
            idleSettings.remove(channelId)
            idleFocus.remove(channelId)
        }
        if (changed) {
            bellPending = false
            invalidateInput()
            rexGrid = null
            val keep = previous in next.idle
            if (keep) {
                idleSettings[previous] = grid to appearance
                previousLayout?.focus?.let { idleFocus[previous] = it.terminal to it.created }
            }
            TerminalNative.switchPane(if (keep) previous else 0L, next.channel)
            // Keep the cached grid until its first frame tells the view which screen is active.
            val restored = cached?.first
            if (restored != null) grid = restored
            else grid?.let { TerminalNative.resize(it.cols, it.rows, it.cellWidth, it.cellHeight) }
            if (cached?.second != appearance) appearance?.let(TerminalNative::applyStyle)
        }
        layout.value = next
        if (next.focus != restoring?.focus) restoring = null
        if (reattached) state.compareAndSet(ShellState.Connecting, ShellState.Active)
        if (packet.deliveries.isNotEmpty()) {
            main.post {
                if (closed) return@post
                val callback = onDelivery ?: return@post
                packet.deliveries.forEach(callback)
            }
        }
        val alerts = packet.alerts.filter { next.resolveTerminal(it.terminal, it.created) != null }
        if (alerts.isNotEmpty()) {
            main.post {
                if (closed) return@post
                val callback = onAlert ?: return@post
                for (alert in alerts) {
                    val target = AlertTarget.HerdrPane(id, alert.terminal, alert.created)
                    val label = paneLabel(next, alert.terminal, alert.created)
                    callback(alert.source, target, label, alert.title, alert.body, host.color)
                }
            }
        }
        if (changed || reattached) {
            // Reconcile any resize in flight during the switch. Core suppresses identical sizes.
            if (next.channel != 0L) grid?.let(::resizeRemote)
            full = true
            invalidate()
            switching = false
        } else if (next.notice != null || next.focus == null) switching = false
    }

    fun key(key: Int, mods: Int, text: String = "", base: Int = 0, target: InputTarget = inputTarget()) =
        input(target) { TerminalNative.key(key, mods, text.toByteArray(), base) }

    fun raw(target: InputTarget, text: String) = input(target) { text.toByteArray() }

    fun paste(target: InputTarget, text: String) = input(target) { TerminalNative.paste(text.toByteArray()) }

    fun submit(target: InputTarget, text: String) = input(target) {
        val paste = TerminalNative.paste(text.toByteArray())
        if (paste.isEmpty()) paste else paste + TerminalNative.key(keyCodes.getValue("enter"), 0, byteArrayOf(), 0)
    }

    fun shortcut(target: InputTarget, shortcut: KeyAction.Shortcut) = input(target) {
        shortcut.encode(TerminalNative::key)
    }

    private fun input(target: InputTarget, encode: () -> ByteArray) {
        if (target.session !== this || !target.current()) return
        worker.post {
            if (grid == null || !target.current()) return@post
            TerminalNative.scroll(0)
            val bytes = encode()
            if (target.current()) send(bytes, target.channel)
            invalidate()
        }
    }

    fun edit(change: Edit) {
        if (!canInput) return
        val channel = layout.value?.channel
        worker.post {
            if (grid == null) return@post
            if (!canInput || channel != layout.value?.channel) return@post
            TerminalNative.scroll(0)
            val batch = java.io.ByteArrayOutputStream()
            fun repeatKey(count: Int, code: Int) {
                if (count == 0) return
                val bytes = TerminalNative.key(code, 0, byteArrayOf(), 0)
                repeat(count) { batch.write(bytes) }
            }
            fun move(distance: Int) = repeatKey(kotlin.math.abs(distance), if (distance < 0) 76 else 77)
            move(change.move)
            repeatKey(change.erase, 53)
            repeatKey(change.delete, 68)
            if (change.insert.isNotEmpty()) batch.write(TerminalNative.key(0, 0, change.insert.toByteArray(), 0))
            move(change.restore)
            send(batch.toByteArray())
            invalidate()
        }
    }

    suspend fun encodeUpload(text: String, epoch: Long): ByteArray? {
        val result = CompletableDeferred<ByteArray?>()
        if (!worker.post {
            result.complete(if (canInput && grid != null && epoch == inputEpoch.value)
                TerminalNative.paste(text.toByteArray()) else null)
        }) return null
        return withTimeoutOrNull(3000) { result.await() }
    }

    fun paste(text: String) {
        if (!canInput) return
        val channel = layout.value?.channel
        worker.post {
            if (grid == null) return@post
            if (!canInput || channel != layout.value?.channel) return@post
            TerminalNative.scroll(0)
            send(TerminalNative.paste(text.toByteArray()))
            invalidate()
        }
    }

    fun redraw() {
        worker.post {
            if (grid == null || closed) return@post
            full = true
            invalidate()
        }
    }

    fun endSelection() {
        worker.post {
            if (grid == null || closed) return@post
            TerminalNative.endSelection()
            full = true
            invalidate()
        }
    }

    // An inactive SSH tab still owns its terminal even when its view is detached.
    fun shellDirectory(result: (String?) -> Unit) {
        worker.post {
            if (host.core || !active || grid == null) return@post
            val path = TerminalNative.metadata(false)?.let(::directoryPath)
            main.post { if (active) result(path) }
        }
    }

    fun <T> query(read: TerminalNative.() -> T, result: (T) -> Unit) {
        val channel = layout.value?.channel
        worker.post {
            if (screen == null || closed || channel != layout.value?.channel) return@post
            val value = TerminalNative.read()
            main.post { if (!closed && channel == layout.value?.channel) result(value) }
        }
    }

    fun pointer(x: Int, y: Int, lines: Int, scroll: TerminalScroll? = null, momentum: Boolean = false,
        localTap: (() -> Unit)? = null) {
        val channel = layout.value?.channel
        if (scroll != null && scroll.channel != (channel ?: 0L)) return
        val remote = canInput
        worker.post {
            val size = rexGrid ?: grid ?: return@post
            if (closed || screen == null || channel != layout.value?.channel) return@post
            if (scroll?.stopped == true || momentum && (!canInput || scroll?.atEdge == true)) return@post
            val bytes = if (remote && canInput) TerminalNative.mouse(
                x.coerceIn(0, size.cols * size.cellWidth - 1),
                y.coerceIn(0, size.rows * size.cellHeight - 1), lines,
            ) else null
            if (scroll != null && !scroll.accepts(bytes != null)) return@post
            when {
                bytes != null -> send(bytes)
                lines != 0 -> {
                    val more = TerminalNative.scroll(lines)
                    scroll?.scrolled(lines, more)
                    invalidate()
                }
                localTap != null -> main.post { if (channel == layout.value?.channel) localTap() }
            }
        }
    }

    fun commandCursor(x: Int, y: Int, result: (Boolean) -> Unit) {
        val target = inputTarget()
        worker.post {
            val bytes = if (grid != null && target.current()) TerminalNative.commandCursor(x, y) else null
            val handled = bytes != null && target.current()
            if (handled) {
                TerminalNative.scroll(0)
                if (target.current()) {
                    send(bytes, target.channel)
                    invalidate()
                }
            }
            main.post { result(handled) }
        }
    }

    private fun output(bytes: ByteArray) {
        if (TerminalNative.write(bytes) && screen != null) bellPending = true
        if (appearance?.followOutput == true) TerminalNative.scroll(0)
        val raw = TerminalNative.notifications()
        // Rex sends desktop notifications for every block on its control channel.
        if (raw != null && !host.rex) {
            if (!host.core) {
                emitOsc(AlertTarget.Shell(id), host.name, raw)
            } else {
                val current = layout.value
                val focus = current?.focus
                if (focus != null) {
                    emitOsc(
                        AlertTarget.HerdrPane(id, focus.terminal, focus.created),
                        paneLabel(current, focus.terminal, focus.created),
                        raw,
                    )
                }
            }
        }
        restoring = null
        invalidate()
    }

    private fun invalidate() {
        val replies = TerminalNative.replies()
        if (!host.rex && replies.isNotEmpty()) send(replies)
        dirty = true
        scheduleFrame()
    }

    private fun scheduleFrame() {
        if (!dirty || scheduled || screen == null || restoring != null) return
        scheduled = true
        worker.postDelayed({
            val draw = screen
            if (draw == null) {
                scheduled = false
                return@postDelayed
            }
            val channel = layout.value?.channel
            if (!host.core) shellCwd.value = TerminalNative.metadata(false)?.let(::directoryPath)
            val data = TerminalNative.frame(full)
            val images = TerminalNative.images()?.let(imageCache::load)
            val frame = TerminalFrame(data, TerminalNative.clipboard(), images, rexGrid ?: requireNotNull(grid),
                channel ?: 0L, bellPending)
            bellPending = false
            full = false
            dirty = false
            // Preserve row deltas without building a queue behind a busy UI.
            main.post {
                if (!closed && channel == layout.value?.channel) draw(frame)
                worker.post {
                    scheduled = false
                    scheduleFrame()
                }
            }
        }, 12)
    }

    override fun close() {
        closed = true
        SshNative.close(id)
        worker.post {
            reader?.interrupt()
            screen = null
            idleFocus.clear()
            TerminalNative.close()
            thread.quit()
        }
    }
}
