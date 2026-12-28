package com.chmouel.chouterm

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

internal data class Grid(val cols: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)

internal data class TerminalFrame(val data: IntArray, val clipboard: String?)

internal class TerminalSession : AutoCloseable {
    private val thread = HandlerThread("ChouTerm VT").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var grid: Grid? = null
    private var screen: ((TerminalFrame) -> Unit)? = null
    private var full = false
    private var scheduled = false
    private var dirty = false
    private val loop = LocalTerminal(worker, ::output)

    fun attach(size: Grid, draw: (TerminalFrame) -> Unit) {
        worker.post {
            val first = grid == null
            if (size != grid) {
                TerminalNative.resize(size.cols, size.rows, size.cellWidth, size.cellHeight)
                grid = size
            }
            screen = draw
            full = true
            if (first) loop.start()
            invalidate()
        }
    }

    fun detach(draw: (TerminalFrame) -> Unit) {
        worker.post { if (screen === draw) screen = null }
    }

    fun key(key: Int, mods: Int, text: String = "", base: Int = 0) {
        worker.post {
            if (grid == null) return@post
            TerminalNative.scroll(0)
            loop.input(TerminalNative.key(key, mods, text.toByteArray(), base))
            invalidate()
        }
    }

    fun paste(text: String) {
        worker.post {
            if (grid == null) return@post
            TerminalNative.scroll(0)
            loop.input(TerminalNative.paste(text.toByteArray()))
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
        if (replies.isNotEmpty()) loop.reply(replies)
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
        worker.post {
            screen = null
            TerminalNative.close()
            thread.quit()
        }
    }
}
