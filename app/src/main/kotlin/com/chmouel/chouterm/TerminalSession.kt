package com.chmouel.chouterm

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal data class Grid(val cols: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)

internal data class TerminalFrame(val data: IntArray, val clipboard: String?)

internal sealed interface ShellState {
    data object Locked : ShellState
    data object Connecting : ShellState
    data object Active : ShellState
    data class Trust(val fingerprint: String) : ShellState
    data class Ended(val message: String) : ShellState
}

internal class TerminalSession(val host: Profile? = null, private val share: Long = 0) : AutoCloseable {
    private companion object { val ids = AtomicLong() }
    val id = ids.incrementAndGet()
    val state = MutableStateFlow<ShellState>(if (host == null) ShellState.Active else ShellState.Connecting)
    @Volatile private var closed = false
    private var reader: Thread? = null
    private var appearance: Appearance? = null
    val active get() = !closed && state.value == ShellState.Active
    var suggestions = true
    private val thread = HandlerThread("ChouTerm VT").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var grid: Grid? = null
    private var screen: ((TerminalFrame) -> Unit)? = null
    private var full = false
    private var scheduled = false
    private var dirty = false
    private val loop = LocalTerminal(worker, ::output)

    fun unlock(credentials: Pair<String, String>) {
        worker.post {
            if (closed || state.value != ShellState.Locked) return@post
            state.value = ShellState.Connecting
            connect(requireNotNull(host), requireNotNull(grid), credentials)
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
                        state.value = ShellState.Locked
                        return
                    }
                    login to ""
                }
            }
            SshNative.reserve(id)
            if (closed) return SshNative.close(id)
            val error = SshNative.open(id, share, remote.address, remote.port, remote.user,
                remote.fingerprint, password, key, size.cols, size.rows,
                size.cols * size.cellWidth, size.rows * size.cellHeight)
            if (error != null) {
                state.value = if (error.startsWith("first ")) ShellState.Trust(error.substringAfter("first "))
                    else ShellState.Ended(error)
                return
            }
            if (closed) return SshNative.close(id)
            state.value = ShellState.Active
            // Bound queued packets even if the terminal worker stalls during a write.
            val capacity = Semaphore(8)
            reader = thread(name = "ChouTerm SSH") {
                try {
                    while (active) {
                        capacity.acquire()
                        val bytes = SshNative.read(id) ?: break
                        if (!worker.post {
                            if (active) output(bytes)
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

    private fun end() {
        if (!active) return
        state.value = ShellState.Ended("Shell disconnected")
        SshNative.close(id)
        reader?.interrupt()
    }

    private fun send(bytes: ByteArray) {
        if (!active || bytes.isEmpty()) return
        if (host == null) loop.input(bytes) else if (!SshNative.send(id, bytes)) end()
    }

    fun attach(size: Grid, style: Appearance, draw: (TerminalFrame) -> Unit) {
        worker.post {
            if (closed) return@post
            val first = grid == null
            if (size != grid) {
                TerminalNative.resize(size.cols, size.rows, size.cellWidth, size.cellHeight)
                grid = size
                if (!first && host != null && active && !SshNative.resize(id, size.cols, size.rows,
                        size.cols * size.cellWidth, size.rows * size.cellHeight)) end()
            }
            if (style != appearance) {
                TerminalNative.configure(style.light, style.cursor, style.history)
                appearance = style
            }
            screen = draw
            full = true
            if (first) {
                if (host == null) loop.start() else connect(host, size)
            }
            invalidate()
        }
    }

    fun detach(draw: (TerminalFrame) -> Unit) {
        worker.post { if (screen === draw) screen = null }
    }

    fun key(key: Int, mods: Int, text: String = "", base: Int = 0) {
        if (!active) return
        worker.post {
            if (grid == null) return@post
            if (!active) return@post
            TerminalNative.scroll(0)
            send(TerminalNative.key(key, mods, text.toByteArray(), base))
            invalidate()
        }
    }

    fun edit(change: Edit) {
        if (!active) return
        worker.post {
            if (grid == null) return@post
            if (!active) return@post
            TerminalNative.scroll(0)
            fun repeatKey(count: Int, code: Int) {
                if (count == 0) return
                val bytes = TerminalNative.key(code, 0, byteArrayOf(), 0)
                repeat(count) { send(bytes) }
            }
            fun move(distance: Int) = repeatKey(kotlin.math.abs(distance), if (distance < 0) 76 else 77)
            move(change.move)
            repeatKey(change.erase, 53)
            repeatKey(change.delete, 68)
            if (change.insert.isNotEmpty()) send(TerminalNative.key(0, 0, change.insert.toByteArray(), 0))
            move(change.restore)
            invalidate()
        }
    }

    fun paste(text: String) {
        if (!active) return
        worker.post {
            if (grid == null) return@post
            if (!active) return@post
            TerminalNative.scroll(0)
            send(TerminalNative.paste(text.toByteArray()))
            invalidate()
        }
    }

    fun <T> query(read: TerminalNative.() -> T, result: (T) -> Unit) {
        worker.post {
            if (screen == null) return@post
            val value = TerminalNative.read()
            main.post { result(value) }
        }
    }

    fun scroll(delta: Int) {
        worker.post {
            if (grid == null) return@post
            TerminalNative.scroll(delta)
            invalidate()
        }
    }

    private fun output(bytes: ByteArray) {
        TerminalNative.write(bytes)
        invalidate()
    }

    private fun invalidate() {
        val replies = TerminalNative.replies()
        if (replies.isNotEmpty()) { if (host == null) loop.reply(replies) else send(replies) }
        dirty = true
        scheduleFrame()
    }

    private fun scheduleFrame() {
        if (!dirty || scheduled || screen == null) return
        scheduled = true
        worker.postDelayed({
            val draw = screen
            if (draw == null) {
                scheduled = false
                return@postDelayed
            }
            val frame = TerminalFrame(TerminalNative.frame(full), TerminalNative.clipboard())
            full = false
            dirty = false
            // Preserve row deltas without building a queue behind a busy UI.
            main.post {
                draw(frame)
                worker.post {
                    scheduled = false
                    scheduleFrame()
                }
            }
        }, 12)
    }

    override fun close() {
        closed = true
        if (host != null) SshNative.close(id)
        worker.post {
            reader?.interrupt()
            screen = null
            TerminalNative.close()
            thread.quit()
        }
    }
}
