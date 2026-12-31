package com.chmouel.chouterm

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import kotlin.math.hypot
import kotlin.math.roundToInt

// Start with the last nonblank logical line above the prompt, or the last
// visible line when scrolled away from the cursor. The handles stay editable.
internal fun outputLine(cols: Int, wraps: BooleanArray, cursor: Int, occupied: (Int) -> Boolean): IntRange? {
    fun firstRow(row: Int): Int {
        var y = row
        while (y > 0 && wraps[y - 1]) y--
        return y
    }
    val total = cols * wraps.size
    val before = if (cursor in wraps.indices) firstRow(cursor) * cols else total
    val end = (before - 1 downTo 0).firstOrNull(occupied)
        ?: (total - 1 downTo before).firstOrNull(occupied) ?: return null
    val start = firstRow(end / cols) * cols
    return (start..end).first(occupied)..end
}

// Inclusive cell indices in the frozen screen, including its scrollback.
internal class TerminalSelection(
    private val view: TerminalView,
    private val session: TerminalSession,
    private val actions: TerminalActions,
    private val grid: Grid,
    private val inset: Int,
) : ActionMode.Callback2() {
    private val cols = grid.cols
    private val cw = grid.cellWidth
    private val ch = grid.cellHeight
    private val radius = 8f * view.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var mode: ActionMode? = null
    private val back = view.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher?.addCallback { finish() }
    private var top = 0
    private var start = 0
    private var end = 0
    private var ready = false
    private var draggingStart: Boolean? = null
    private var edge = 0
    private var scrolling = false
    private var touchX = 0
    private var touchY = 0f
    private var line = ""
    private var link: String? = null

    fun begin(x: Int, y: Int) {
        session.query({ selectionFrame(0) to link(x, y) }) { (frame, uri) ->
            if (view.selection !== this) return@query
            if (!view.hasWindowFocus()) return@query finish()
            if (frame == null) {
                finish()
                actions.menu(view.lineAt(y), uri)
                return@query
            }
            if (frame[0] != cols || frame[1] != grid.rows) return@query finish()
            display(frame)
            val word = view.wordAt(x, y)
            start = top + word.first
            end = top + word.last
            line = view.lineAt(y)
            link = uri ?: addressAt(line, view.lineOffset(x, y))
            show()
        }
    }

    fun beginOutput() {
        session.query({ selectionFrame(0) }) { frame ->
            if (view.selection !== this) return@query
            if (!view.hasWindowFocus()) return@query finish()
            if (frame != null) {
                if (frame[0] != cols || frame[1] != grid.rows) return@query finish()
                display(frame)
                val range = view.outputRange(if (frame[3] < 0) -1 else frame[4])
                if (range != null) {
                    start = top + range.first
                    end = top + range.last
                    line = view.lineAt(range.first / cols)
                    show()
                    return@query
                }
            }
            finish()
            Toast.makeText(view.context, "No output available to select", Toast.LENGTH_SHORT).show()
        }
    }

    private fun show() {
        ready = true
        mode = view.startActionMode(this, ActionMode.TYPE_FLOATING)
        if (mode == null) finish() else copySelection()
    }

    private fun copySelection() {
        if (!view.style.copyOnSelect) return
        val range = start..end
        session.query({ selectedText(range.first, range.last, cols) }) { text ->
            if (view.selection === this && view.hasWindowFocus() && range == start..end && draggingStart == null) {
                actions.export(text, false)
            }
        }
    }

    private fun display(frame: IntArray) {
        top = frame.last() * cols
        view.applyFrame(frame, frozen = true)
    }

    fun finish() {
        if (view.selection !== this) return
        back?.remove()
        view.clearSelection()
        mode?.finish()
        mode = null
    }

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        val items = listOfNotNull(COPY to "Copy", SHARE to "Share", (SEND to "Send to…").takeIf { view.hasAgents() },
            PASTE to "Paste", MORE to "More")
        for ((order, item) in items.withIndex()) {
            // More drops into the overflow first when the floating toolbar runs out of room.
            menu.add(Menu.NONE, item.first, order, item.second).setShowAsAction(
                if (item.first == MORE) MenuItem.SHOW_AS_ACTION_IF_ROOM else MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
    override fun onDestroyActionMode(mode: ActionMode) {
        this.mode = null
        finish()
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        when (item.itemId) {
            COPY, SHARE, SEND -> {
                val range = start..end
                val id = item.itemId
                session.query({ selectedText(range.first, range.last, cols) }) { text ->
                    if (view.selection !== this) return@query
                    finish()
                    if (id == SEND) actions.sendToAgent(text) else actions.export(text, id == SHARE)
                }
            }
            PASTE -> {
                finish()
                actions.paste()
            }
            MORE -> {
                finish()
                actions.menu(line, link)
            }
            else -> return false
        }
        return true
    }

    private companion object {
        const val COPY = 1
        const val SHARE = 2
        const val PASTE = 3
        const val MORE = 4
        const val SEND = 5
    }

    private fun x(at: Int, after: Boolean) = (at % cols + if (after) 1 else 0) * cw
    private fun y(at: Int) = (at / cols - top / cols) * ch

    fun repositionToolbar() { mode?.invalidateContentRect() }

    override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
        val row = y(start).coerceIn(0, (grid.rows - 1) * ch)
        val left = if (y(start) == y(end)) x(start, false) else 0
        val right = if (y(start) == y(end)) x(end, true) else cols * cw
        val top = (this.view.topInset + row).coerceIn(0, (view.height - ch).coerceAtLeast(0))
        outRect.set(inset + left, top, inset + right, top + ch + (2 * radius).roundToInt())
    }

    fun draw(canvas: Canvas) {
        if (!ready) return
        paint.color = 0x66539eed
        for (row in 0 until grid.rows) {
            val first = top + row * cols
            val left = maxOf(start, first)
            val right = minOf(end, first + cols - 1)
            if (left <= right) canvas.drawRect(x(left, false).toFloat(), y(left).toFloat(),
                x(right, true).toFloat(), (y(right) + ch).toFloat(), paint)
        }
        paint.color = 0xff3689e6.toInt()
        for (first in listOf(true, false)) {
            val at = if (first) start else end
            if (y(at) !in 0 until grid.rows * ch) continue
            val px = x(at, !first).toFloat()
            val py = y(at).toFloat()
            canvas.drawRect(px - 2, py, px + 2, py + ch, paint)
            canvas.drawCircle(px, py + ch + radius, radius, paint)
        }
    }

    private fun distance(at: Int, after: Boolean, px: Float, py: Float) =
        if (y(at) !in 0 until grid.rows * ch) Float.POSITIVE_INFINITY
        else hypot(px - x(at, after), py - y(at) - ch - radius)

    fun touch(event: MotionEvent): Boolean {
        if (!ready) return true
        val px = event.x - inset
        val py = event.y - view.topInset
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val a = distance(start, false, px, py)
                val b = distance(end, true, px, py)
                if (minOf(a, b) > radius * 3) finish() else draggingStart = a <= b
            }
            MotionEvent.ACTION_MOVE -> if (draggingStart != null) {
                touchX = (px / cw).roundToInt()
                touchY = event.y
                edge = when {
                    event.y < ch -> -1
                    event.y > view.height - ch -> 1
                    else -> 0
                }
                move()
                scroll()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val released = draggingStart != null && event.actionMasked == MotionEvent.ACTION_UP
                draggingStart = null
                if (released) copySelection()
                edge = 0
                mode?.invalidateContentRect()
            }
        }
        return true
    }

    private fun move() {
        val row = (((touchY - view.topInset - radius) / ch).roundToInt() - 1).coerceIn(0, grid.rows - 1)
        val first = draggingStart ?: return
        val col = (touchX - if (first) 0 else 1).coerceIn(0, cols - 1)
        val at = top + row * cols + view.snapColumn(col, row, first)
        if (first) start = minOf(at, end) else end = maxOf(at, start)
        mode?.hide(200)
        view.invalidate()
    }

    private fun scroll() {
        if (edge == 0 || scrolling || view.selection !== this) return
        scrolling = true
        val delta = edge
        if (view.pan(delta * ch) != 0) {
            move()
            view.postDelayed({
                scrolling = false
                scroll()
            }, 55)
            return
        }
        session.query({ selectionFrame(delta) }) { frame ->
            scrolling = false
            if (view.selection !== this || frame == null || top == frame.last() * cols) return@query
            display(frame)
            move()
            view.postDelayed(::scroll, 55)
        }
    }
}
