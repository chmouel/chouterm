package com.chmouel.chouterm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class TerminalView(context: Context, private val session: TerminalSession, private val style: Appearance) : View(context) {
    private val density = resources.displayMetrics.density
    // Ghostty uses the two low style bits for bold and italic.
    private val faces = if (style.systemFont) Array(4) {
        android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, it)
    } else arrayOf(
        resources.getFont(R.font.jetbrains_mono_nerd_regular),
        resources.getFont(R.font.jetbrains_mono_nerd_bold),
        resources.getFont(R.font.jetbrains_mono_nerd_italic),
        resources.getFont(R.font.jetbrains_mono_nerd_bolditalic),
    )
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = faces[0]
        textSize = this@TerminalView.style.size * density
    }
    private val fill = Paint()
    private val cellWidth = ink.measureText("M").roundToInt()
    private val cellHeight = ceil(ink.descent() - ink.ascent() + 2 * density).toInt()
    private val baseline = (cellHeight - ink.descent() - ink.ascent()) / 2
    private val inset = (8 * density).roundToInt()
    private var grid: Grid? = null
    private var rows = emptyArray<Array<Cell>?>()
    private var wraps = BooleanArray(0)
    private val actions = TerminalActions(this, session)
    private var bg = 0xff101318.toInt()
    private var cursorX = -1
    private var cursorY = -1
    private var cursorStyle = 1
    private var cursorColor = 0
    var generation = 0
        private set
    private var drawFrame: ((TerminalFrame) -> Unit)? = null
    private var scrollPixels = 0f

    private class Cell(val fg: Int, val bg: Int, val flags: Int, val text: String)

    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isFocusableInTouchMode = true
        isFocusable = true
        isClickable = true
        setDefaultFocusHighlightEnabled(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = connect()

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) connect() else disconnect()
    }

    override fun onDetachedFromWindow() {
        disconnect()
        super.onDetachedFromWindow()
    }

    private fun connect() {
        if (!isAttachedToWindow || windowVisibility != VISIBLE || width == 0 || height == 0) return
        val size = Grid(
            ((width - 2 * inset) / cellWidth).coerceIn(1, 1024),
            ((height - 2 * inset) / cellHeight).coerceIn(1, 512), cellWidth, cellHeight,
        )
        if (size == grid && drawFrame != null) return
        grid = size
        val epoch = ++generation
        val draw = { frame: TerminalFrame ->
            if (epoch == generation) {
                applyFrame(frame.data)
                frame.clipboard?.let(actions::offerCopy)
            }
        }
        drawFrame = draw
        session.attach(size, style, draw)
    }

    private fun disconnect() {
        retireEditor()
        actions.dismiss()
        generation++
        drawFrame?.let(session::detach)
        drawFrame = null
    }

    private fun applyFrame(frame: IntArray) {
        val cols = frame[0]
        if (rows.size != frame[1]) {
            rows = arrayOfNulls(frame[1])
            wraps = BooleanArray(frame[1])
        }
        bg = frame[2]
        cursorX = frame[3]
        cursorY = frame[4]
        cursorStyle = frame[5]
        cursorColor = frame[6]
        var offset = 7
        while (offset < frame.size) {
            val row = frame[offset++]
            val y = row and 0xffff
            wraps[y] = row and 0x10000 != 0
            rows[y] = Array(cols) {
                val fg = frame[offset++]
                val background = frame[offset++]
                val flags = frame[offset++]
                val length = frame[offset++]
                val text = if (length == 0) "" else String(frame, offset, length)
                offset += length
                Cell(fg, background, flags, text)
            }
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bg)
        canvas.save()
        canvas.translate(inset.toFloat(), inset.toFloat())
        for ((y, row) in rows.withIndex()) {
            if (row == null) continue
            val top = (y * cellHeight).toFloat()
            val bottom = top + cellHeight
            // Backgrounds first so a wide glyph can cover its trailing cell.
            for ((x, c) in row.withIndex()) {
                val left = (x * cellWidth).toFloat()
                val inverse = c.flags and 16 != 0
                fill.color = if (inverse) c.fg else c.bg
                if (fill.color != bg) canvas.drawRect(left, top, left + cellWidth, bottom, fill)
                if (x != cursorX || y != cursorY) continue
                fill.color = cursorColor
                when (cursorStyle) {
                    0 -> canvas.drawRect(left, top, left + 2 * density, bottom, fill)
                    2 -> canvas.drawRect(left, bottom - 2 * density, left + cellWidth, bottom, fill)
                    3 -> {
                        fill.style = Paint.Style.STROKE
                        canvas.drawRect(left, top, left + cellWidth, bottom, fill)
                        fill.style = Paint.Style.FILL
                    }
                    else -> canvas.drawRect(left, top, left + cellWidth, bottom, fill)
                }
            }
            for ((x, cell) in row.withIndex()) {
                if (cell.flags and 32 != 0 || cell.text.isEmpty()) continue
                ink.color = when {
                    x == cursorX && y == cursorY && cursorStyle == 1 -> bg
                    cell.flags and 16 != 0 -> cell.bg
                    else -> cell.fg
                }
                ink.typeface = faces[cell.flags and 3]
                ink.alpha = if (cell.flags and 4 != 0) 150 else 255
                ink.isStrikeThruText = cell.flags and 64 != 0
                ink.isUnderlineText = cell.flags and (0x700 or LINK) != 0
                canvas.drawText(cell.text, (x * cellWidth).toFloat(), top + baseline, ink)
            }
        }
        canvas.restore()
    }

    override fun onCheckIsTextEditor() = true

    private val keyboard get() = context.getSystemService(InputMethodManager::class.java)
    private var editor: TerminalEditor? = null

    private var boundChannel = 0L
    private var picking = false

    fun bind(channel: Long, blocked: Boolean) {
        if (channel != boundChannel || blocked != picking) {
            boundChannel = channel
            picking = blocked
            actions.dismiss()
            restartEditor()
        }
    }

    private fun acceptsInput() = !picking && session.canInput &&
        boundChannel == (session.layout.value?.channel ?: 0L)

    private fun retireEditor() {
        editor?.closeConnection()
        editor = null
    }

    private fun restartEditor() {
        retireEditor()
        if (isFocused && hasWindowFocus()) keyboard.restartInput(this)
    }

    fun toggleSuggestions() {
        session.suggestions = !session.suggestions
        restartEditor()
    }

    fun paste(text: String) {
        if (!acceptsInput()) return
        restartEditor()
        session.paste(text)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previous: Rect?) {
        super.onFocusChanged(gainFocus, direction, previous)
        if (!gainFocus) retireEditor()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && isFocused) restartEditor() else retireEditor()
    }

    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        retireEditor()
        info.configureTerminal(session.suggestions)
        val input = TerminalEditor(
            this, { acceptsInput() && isFocused && hasWindowFocus() && drawFrame != null }, session::edit,
            { it.action != KeyEvent.ACTION_DOWN || onKeyDown(it.keyCode, it) },
            actions::paste, ::restartEditor,
        )
        editor = input
        return input.connection()
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (!acceptsInput()) return super.onKeyDown(code, event)
        if (code == KeyEvent.KEYCODE_DEL && event.hasNoModifiers()) {
            if (editor?.deleteSurroundingText(1, 0) == true) return true
        }
        if (event.isCtrlPressed && event.isShiftPressed) {
            when (code) {
                KeyEvent.KEYCODE_V -> { actions.paste(); return true }
                KeyEvent.KEYCODE_C -> { actions.lastOutput(visibleText()); return true }
            }
        }
        val key = when (code) {
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 20 + code - KeyEvent.KEYCODE_A
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 6 + code - KeyEvent.KEYCODE_0
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 58
            KeyEvent.KEYCODE_DEL -> 53
            KeyEvent.KEYCODE_FORWARD_DEL -> 68
            KeyEvent.KEYCODE_TAB -> 64
            KeyEvent.KEYCODE_ESCAPE -> 120
            KeyEvent.KEYCODE_DPAD_UP -> 78
            KeyEvent.KEYCODE_DPAD_DOWN -> 75
            KeyEvent.KEYCODE_DPAD_LEFT -> 76
            KeyEvent.KEYCODE_DPAD_RIGHT -> 77
            KeyEvent.KEYCODE_MOVE_HOME -> 71
            KeyEvent.KEYCODE_MOVE_END -> 69
            KeyEvent.KEYCODE_PAGE_UP -> 74
            KeyEvent.KEYCODE_PAGE_DOWN -> 73
            KeyEvent.KEYCODE_SPACE -> 63
            else -> 0
        }
        val point = event.getUnicodeChar(if (event.isShiftPressed) KeyEvent.META_SHIFT_ON else 0)
        val text = if (point >= 32 && Character.isValidCodePoint(point) && point != 127) {
            String(Character.toChars(point))
        } else ""
        if (key == 0 && text.isEmpty()) return super.onKeyDown(code, event)
        if (editor?.hasContext == true) restartEditor()
        val mods = (if (event.isShiftPressed) 1 else 0) or (if (event.isCtrlPressed) 2 else 0) or
            (if (event.isAltPressed) 4 else 0)
        session.key(key, mods, text, event.getUnicodeChar(0).takeIf { it >= 32 } ?: 0)
        return true
    }

    private fun StringBuilder.appendRow(y: Int, limit: Int = Int.MAX_VALUE) {
        val row = rows[y] ?: return
        for (x in 0 until minOf(limit, row.size)) {
            val cell = row[x]
            if (cell.flags and SPACER == 0) {
                append(if (cell.flags and 32 != 0 || cell.text.isEmpty()) " " else cell.text)
            }
        }
    }

    private fun visibleText() = buildString {
        for (y in rows.indices) {
            appendRow(y)
            if (!wraps[y]) {
                while (endsWith(' ')) deleteCharAt(lastIndex)
                append('\n')
            }
        }
    }.trimEnd()

    private fun tap(px: Int, py: Int, longPress: Boolean): Boolean {
        if (rows.isEmpty()) return performClick()
        val x = (px / cellWidth).coerceAtLeast(0)
        val y = (py / cellHeight).coerceIn(rows.indices)
        val cell = rows[y]?.getOrNull(x)
        if (!longPress && cell != null && cell.flags and LINK != 0) {
            val epoch = generation
            session.query({ link(x, y) }) { target ->
                if (epoch == generation && hasWindowFocus() && target != null) actions.link(target)
            }
            return true
        }
        var first = y
        while (first > 0 && wraps[first - 1]) first--
        var last = y
        while (last < rows.lastIndex && wraps[last]) last++
        val line = buildString { for (i in first..last) appendRow(i) }.trimEnd()
        if (longPress) {
            actions.menu(line, visibleText())
            return true
        }
        val offset = buildString {
            for (i in first until y) appendRow(i)
            appendRow(y, x)
        }.length
        val link = addressAt(line, offset) ?: return performClick()
        actions.link(link)
        return true
    }

    private companion object {
        const val LINK = 1 shl 16
        const val SPACER = 1 shl 17
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var vertical: Boolean? = null
        private var startChannel = 0L
        private var epoch = 0
        private fun valid() = epoch == generation && startChannel == boundChannel && acceptsInput()

        override fun onDown(event: MotionEvent): Boolean {
            scrollPixels = 0f
            vertical = null
            epoch = generation
            startChannel = boundChannel
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!valid()) return true
            val x = e.x.toInt() - inset
            val y = e.y.toInt() - inset
            val token = generation
            session.pointer(x, y, 0) {
                if (token == generation && hasWindowFocus() && acceptsInput()) tap(x, y, false)
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (valid()) tap(e.x.toInt() - inset, e.y.toInt() - inset, true)
        }

        override fun onScroll(first: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
            if (vertical == null) vertical = kotlin.math.abs(dy) > kotlin.math.abs(dx)
            if (vertical != true || !valid()) return true
            scrollPixels += dy
            val lines = (scrollPixels / cellHeight).toInt()
            if (lines != 0) {
                session.pointer(e.x.toInt() - inset, e.y.toInt() - inset, lines)
                scrollPixels -= lines * cellHeight
            }
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent) = gestures.onTouchEvent(event)

    override fun performClick(): Boolean {
        super.performClick()
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
        return true
    }
}
