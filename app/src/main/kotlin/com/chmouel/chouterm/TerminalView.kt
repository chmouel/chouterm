package com.chmouel.chouterm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class TwoFingerSwipe(down: MotionEvent, private val density: Float,
    private val bindings: Map<TerminalGesture, GestureAction> = defaultGestures) {
    private val firstId = down.getPointerId(0)
    private val x1 = down.getX(0)
    private val y1 = down.getY(0)
    private val x2 = down.getX(1)
    private val y2 = down.getY(1)
    var swiping = false
        private set
    var action: String? = null
        private set

    fun track(event: MotionEvent) {
        val first = event.findPointerIndex(firstId)
        if (event.pointerCount != 2 || first !in 0..1) {
            action = null
            return
        }
        val second = 1 - first
        val dx1 = event.getX(first) - x1
        val dx2 = event.getX(second) - x2
        val dy1 = event.getY(first) - y1
        val dy2 = event.getY(second) - y2
        val dx = (dx1 + dx2) / 2
        val dy = (dy1 + dy2) / 2
        val vertical = abs(dy) > abs(dx)
        val distance = if (vertical) dy else dx
        val shortest = if (vertical) minOf(abs(dy1), abs(dy2)) else minOf(abs(dx1), abs(dx2))
        val cross = if (vertical) maxOf(abs(dx1), abs(dx2)) else maxOf(abs(dy1), abs(dy2))
        val drift = maxOf(abs(dx1 - dx2), abs(dy1 - dy2))
        val parallel = drift <= maxOf(16 * density, abs(distance) * .6f) && abs(distance) > 1.5f * cross
        // Once both fingers travel together, small changes in span must not resize the terminal.
        if (parallel && shortest >= 12 * density) swiping = true
        val gesture = if (vertical) TerminalGesture.TwoVertical else TerminalGesture.TwoHorizontal
        action = if (parallel && abs(distance) >= 56 * density) bindings.getValue(gesture).command(distance < 0) else null
    }
}

internal class ThreeFingerSwipe(down: MotionEvent, private val density: Float,
    private val bindings: Map<TerminalGesture, GestureAction> = defaultGestures) {
    private val ids = IntArray(3) { down.getPointerId(it) }
    private val startX = FloatArray(3) { down.getX(it) }
    private val startY = FloatArray(3) { down.getY(it) }
    var action: String? = null
        private set

    fun track(event: MotionEvent) {
        if (event.pointerCount != 3) {
            action = null
            return
        }
        val dx = FloatArray(3)
        val dy = FloatArray(3)
        for (i in 0..2) {
            val index = event.findPointerIndex(ids[i])
            if (index !in 0..2) {
                action = null
                return
            }
            dx[i] = event.getX(index) - startX[i]
            dy[i] = event.getY(index) - startY[i]
        }
        val meanX = (dx[0] + dx[1] + dx[2]) / 3f
        val meanY = (dy[0] + dy[1] + dy[2]) / 3f
        val cross = maxOf(abs(dy[0]), abs(dy[1]), abs(dy[2]))
        val drift = maxOf(
            abs(dx[0] - dx[1]), abs(dx[1] - dx[2]), abs(dx[0] - dx[2]),
            abs(dy[0] - dy[1]), abs(dy[1] - dy[2]), abs(dy[0] - dy[2]),
        )
        val parallel = abs(meanX) > abs(meanY) &&
            drift <= maxOf(16 * density, abs(meanX) * .6f) && abs(meanX) > 1.5f * cross
        action = if (parallel && abs(meanX) >= 56 * density) {
            bindings.getValue(TerminalGesture.ThreeHorizontal).command(meanX < 0)
        } else null
    }
}

internal class TerminalView(
    context: Context,
    private val session: TerminalSession,
    private val style: Appearance,
    private val keyboardOverlap: () -> Int,
    private val changeSize: (Int) -> Unit,
    private val navigate: (String) -> Unit,
) : View(context) {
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
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var images: TerminalImages? = null
    private val preferredCellWidth = ink.measureText("M").roundToInt()
    private var cellWidth = preferredCellWidth
    private val minCellHeight = ceil(ink.descent() - ink.ascent()).toInt()
    private var cellHeight = minCellHeight
    private var baseline = 0f
    private val viewport = KeyboardViewport {
        rows.indexOfLast { row -> row?.any { it.flags and 32 == 0 && it.text.isNotBlank() } == true }
    }
    internal val topInset get() = viewport.topInset
    private val inset = (4 * density).roundToInt()
    private var requested: Grid? = null
    private var grid: Grid? = null
    private var rows = emptyArray<Array<Cell>?>()
    private var wraps = BooleanArray(0)
    private val actions = TerminalActions(this, session)
    var pasteboardTarget by mutableStateOf<InputTarget?>(null)
        private set

    fun openPasteboard() {
        selection?.finish()
        closeHints()
        if (acceptsInput()) pasteboardTarget = session.inputTarget()
    }

    fun closePasteboard() { pasteboardTarget = null }

    fun pasteFromPasteboard(target: InputTarget, text: String, confirm: (() -> Unit) -> Unit) {
        actions.paste(target, text, confirm, ::closePasteboard)
    }

    private var bg = 0xff101318.toInt()
    private var cursorX = -1
    private var cursorY = -1
    private var cursorStyle = 1
    private var cursorColor = 0
    var generation = 0
        private set
    private var drawFrame: ((TerminalFrame) -> Unit)? = null
    var hasAgents: () -> Boolean = { false }
    var sendToAgent: (String) -> Unit = {}
    var selection: TerminalSelection? = null
        private set
    var hints by mutableStateOf<HintsSession?>(null)
        private set

    private class Cell(val fg: Int, val bg: Int, val flags: Int, val text: String)
    private var renderedChannel: Long? = null
    private var showingPreview = false

    // Keep display data without retaining the view or its activity.
    class Preview(view: TerminalView, private val channel: Long) {
        private val sessionId = view.session.id
        val focus = view.session.layout.value?.takeIf { it.channel == channel }?.focus
        private val grid = view.grid
        private val style = view.style
        private val rows = view.rows
        private val wraps = view.wraps
        private val images = view.images
        private val bg = view.bg
        private val cursorX = view.cursorX
        private val cursorY = view.cursorY
        private val cursorStyle = view.cursorStyle
        private val cursorColor = view.cursorColor

        fun restore(view: TerminalView) {
            val restoring = sessionId != view.session.id
            if (restoring) {
                if (focus == null || focus != view.session.restoring?.focus) return
                if (view.session.host.rex && grid != null) {
                    view.requested?.fit(grid.cols, grid.rows)?.let(view::displayGrid)
                }
            } else if (grid != view.grid || style != view.style ||
                channel != (view.session.layout.value?.channel ?: 0L)) return
            view.rows = rows
            view.wraps = wraps
            view.images = images
            view.bg = bg
            view.cursorX = cursorX
            view.cursorY = cursorY
            view.cursorStyle = cursorStyle
            view.cursorColor = cursorColor
            view.renderedChannel = if (restoring) null else channel
            view.showingPreview = restoring
            view.viewport.follow(cursorY)
        }
    }

    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isFocusableInTouchMode = true
        isFocusable = true
        isClickable = true
        setDefaultFocusHighlightEnabled(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        dismissWheel()
        connect()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) connect() else disconnect()
    }

    override fun onDetachedFromWindow() {
        disconnect()
        super.onDetachedFromWindow()
    }

    private fun displayGrid(size: Grid) {
        grid = size
        cellWidth = size.cellWidth
        cellHeight = size.cellHeight
        ink.textSize = style.size * density * minOf(1f, cellWidth.toFloat() / preferredCellWidth,
            cellHeight.toFloat() / minCellHeight)
        baseline = (cellHeight - ink.descent() - ink.ascent()) / 2
        viewport.layout(height, size.rows, cellHeight, if (selection == null) cursorY else -1)
    }

    private fun connect(rendered: Grid? = requested) {
        if (!isAttachedToWindow || windowVisibility != VISIBLE || width == 0 || height == 0) return
        val cols = ((width - 2 * inset) / cellWidth).coerceIn(1, 1024)
        val current = grid
        if (hints != null && current != null && cols == current.cols && drawFrame != null) {
            val anchor = if (hints?.initialLayout == true) {
                hints?.initialLayout = false
                if (cursorX >= 0) cursorY else -1
            } else -1
            viewport.layout(height, current.rows, current.cellHeight, anchor)
            invalidate()
            return
        }
        closeHints(restore = false)
        // Spread spare pixels across rows instead of leaving a gap above the keys.
        val gridHeight = style.keyboardResize.gridHeight(height, keyboardOverlap(), session.alternateScreen)
        val count = (gridHeight / minCellHeight).coerceIn(1, 512)
        val size = Grid(
            ((width - 2 * inset) / preferredCellWidth).coerceIn(1, 1024),
            count, preferredCellWidth, (gridHeight / count).coerceIn(minCellHeight, minCellHeight + 2),
        )
        if (size == requested && size == rendered && drawFrame != null) {
            displayGrid(requireNotNull(grid))
            selection?.repositionToolbar()
            invalidate()
            return
        }
        selection?.finish()
        actions.dismiss()
        requested = size
        displayGrid(size)
        renderedChannel = null
        if (drawFrame == null) {
            session.preview?.restore(this)
        }
        touches.cancel()
        val epoch = ++generation
        val draw = { frame: TerminalFrame ->
            if (epoch == generation) {
                if (hints == null && session.host.rex && frame.grid != grid) {
                    selection?.finish()
                    touches.cancel()
                    displayGrid(frame.grid)
                }
                if (selection == null && hints == null) {
                    val alternate = frame.data[7] != 0
                    val changed = session.alternateScreen != alternate
                    if (changed) {
                        session.alternateScreen = alternate
                        viewport.follow(-1, resume = true)
                    }
                    if (frame.grid != grid || changed && style.keyboardResize == KeyboardResize.Auto) {
                        connect(if (session.host.rex) requested else frame.grid)
                    }
                    if (frame.grid == grid) {
                        if (showingPreview) {
                            images = null
                            rows = emptyArray()
                            showingPreview = false
                        }
                        frame.images?.let { images = it }
                        applyFrame(frame.data)
                        renderedChannel = frame.channel
                        session.preview = Preview(this, frame.channel)
                    }
                    frame.clipboard?.let(actions::offerCopy)
                }
            }
        }
        drawFrame = draw
        session.attach(size, style, draw)
    }

    private fun disconnect() {
        renderedChannel?.let { session.preview = Preview(this, it) }
        renderedChannel = null
        touches.cancel()
        clearModifiers()
        showKeyboardOnFocus = false
        selection?.finish()
        closeHints(restore = false)
        retireEditor()
        actions.dismiss()
        generation++
        images = null
        drawFrame?.let(session::detach)
        drawFrame = null
    }

    fun applyFrame(frame: IntArray, frozen: Boolean = false) {
        val cols = frame[0]
        if (rows.size != frame[1]) {
            rows = arrayOfNulls(frame[1])
            wraps = BooleanArray(frame[1])
        }
        bg = frame[2]
        cursorX = if (frozen) -1 else frame[3]
        cursorY = frame[4]
        cursorStyle = frame[5]
        cursorColor = frame[6]
        var offset = 8
        val limit = if (frozen) frame.lastIndex else frame.size
        while (offset < limit) {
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
        if (frozen) renderedChannel = null else viewport.follow(cursorY)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bg)
        canvas.save()
        val scale = previewSize / style.size
        if (scale != 1f) canvas.scale(scale, scale, focusX, focusY)
        canvas.translate(inset.toFloat(), topInset.toFloat())
        val gridHeight = rows.size * cellHeight
        canvas.save()
        canvas.clipRect(0, 0, (grid?.cols ?: 0) * cellWidth, gridHeight)
        images?.draw(canvas, TerminalImages.BELOW_BACKGROUND, cellWidth, cellHeight, imagePaint, 0, gridHeight)
        for ((y, row) in rows.withIndex()) {
            if (row == null) continue
            val top = (y * cellHeight).toFloat()
            val bottom = top + cellHeight
            if (scale == 1f && (bottom + topInset <= 0 || top + topInset >= height)) continue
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
            // Per row, so later rows' backgrounds still cover overflowing glyphs as before.
            images?.let {
                canvas.save()
                canvas.clipRect(0f, top, (row.size * cellWidth).toFloat(), bottom)
                it.draw(canvas, TerminalImages.BELOW_TEXT, cellWidth, cellHeight, imagePaint, top.toInt(), bottom.toInt())
                canvas.restore()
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
        images?.draw(canvas, TerminalImages.ABOVE_TEXT, cellWidth, cellHeight, imagePaint, 0, gridHeight)
        canvas.restore()
        selection?.draw(canvas)
        hints?.draw(canvas, grid?.cols ?: 0, rows.size, cellWidth, cellHeight, density, faces[1], ink.textSize, bg, ::isBlankCell)
        canvas.restore()
    }

    override fun onCheckIsTextEditor() = true

    private val keyboard get() = context.getSystemService(InputMethodManager::class.java)
    private var editor: TerminalEditor? = null

    private var boundChannel = 0L
    private var picking = false
    private var showKeyboardOnFocus = false

    private var bindings = defaultGestures

    fun bind(channel: Long, blocked: Boolean, gestures: Map<TerminalGesture, GestureAction>) {
        if (bindings != gestures) {
            touches.cancel()
            bindings = gestures
        }
        if (channel != boundChannel || blocked != picking) {
            touches.cancel()
            selection?.finish()
            closeHints(restore = channel == boundChannel)
            showKeyboardOnFocus = false
            clearModifiers()
            if (channel != boundChannel) viewport.follow(-1, resume = true)
            boundChannel = channel
            picking = blocked
            actions.dismiss()
            restartEditor()
        }
    }

    private fun bound() = selection == null && hints == null && !picking && drawFrame != null &&
        boundChannel == (session.layout.value?.channel ?: 0L)

    private fun canInspect() = bound() && !showingPreview && (session.canInput || session.state.value is ShellState.Ended)

    private fun acceptsInput() = bound() && session.canInput

    private fun retireEditor() {
        editor?.closeConnection()
        editor = null
    }

    private fun restartEditor() {
        retireEditor()
        if (isFocused && hasWindowFocus()) keyboard.restartInput(this)
    }

    var modifiers by mutableIntStateOf(0)
        private set
    var locked by mutableIntStateOf(0)
        private set
    var suggestions by mutableStateOf(session.suggestions)
        private set

    private fun clearModifiers() {
        locked = 0
        modifiers = 0
    }

    private fun takeMods(): Int = modifiers.also { modifiers = locked }

    private fun beginInput() {
        touches.stopScroll()
        viewport.follow(cursorY, resume = true)
        invalidate()
    }

    internal fun pan(delta: Int): Int {
        val consumed = viewport.pan(delta)
        if (consumed != 0) invalidate()
        return consumed
    }

    private fun modifiedText(value: String, target: InputTarget = session.inputTarget()): Boolean {
        if (modifiers == 0 || !acceptsInput()) return false
        beginInput()
        val mods = takeMods()
        val c = value.single().lowercaseChar()
        val code = when (c) {
            in 'a'..'z' -> 20 + (c - 'a')
            in '0'..'9' -> 6 + (c - '0')
            ' ' -> 63
            else -> 0
        }
        session.key(code, mods, if (mods and 1 != 0) value.uppercase() else value, c.code, target)
        return true
    }

    fun sendMacro(target: InputTarget, text: String) {
        if (!target.current() || !acceptsInput()) return
        beginInput()
        restartEditor()
        clearModifiers()
        session.raw(target, text)
    }

    fun submit(target: InputTarget, text: String): Boolean {
        if (!target.current() || !acceptsInput()) return false
        beginInput()
        restartEditor()
        clearModifiers()
        session.submit(target, text)
        return true
    }

    fun shortcut(target: InputTarget, action: KeyAction.Shortcut) {
        if (!target.current() || !acceptsInput()) return
        beginInput()
        restartEditor()
        clearModifiers()
        session.shortcut(target, action)
    }

    fun press(target: InputTarget, id: String, prefix: String) {
        if (id == "keyboard" && hints != null && target.current()) {
            toggleKeyboard()
            return
        }
        if (!target.current() || !acceptsInput()) return
        beginInput()
        val bit = modifierBits[id]
        if (bit != null) {
            restartEditor()
            when {
                locked and bit != 0 -> { locked = locked xor bit; modifiers = modifiers xor bit }
                modifiers and bit != 0 -> locked = locked or bit
                else -> modifiers = modifiers or bit
            }
            return
        }
        when {
            id == "keyboard" -> toggleKeyboard()
            id == "paste" -> actions.paste()
            id == "pasteboard" -> openPasteboard()
            id == "copy_output" -> actions.lastOutput()
            id == "autocomplete" -> toggleSuggestions()
            id.startsWith("prefix+") -> sendMacro(target, prefixSequence(id, prefix))
            else -> {
                restartEditor()
                val text = symbols[id]
                if (text != null) {
                    if (!modifiedText(text, target)) session.key(0, 0, text, target = target)
                } else session.key(keyCodes.getValue(id), takeMods(), target = target)
            }
        }
    }

    val keyboardVisible get() = rootWindowInsets?.let {
        WindowInsetsCompat.toWindowInsetsCompat(it, this).isVisible(WindowInsetsCompat.Type.ime())
    } == true

    private fun toggleKeyboard() {
        if (keyboardVisible) keyboard.hideSoftInputFromWindow(windowToken, 0)
        else performClick()
    }

    fun copyLastOutput() = actions.requestLastOutput()

    fun toggleSuggestions() {
        session.suggestions = !session.suggestions
        suggestions = session.suggestions
        restartEditor()
    }

    fun paste(target: InputTarget, text: String) {
        if (!target.current() || !acceptsInput()) return
        beginInput()
        restartEditor()
        clearModifiers()
        session.paste(target, text)
    }

    fun paste(text: String) {
        if (!acceptsInput()) return
        beginInput()
        restartEditor()
        session.paste(text)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previous: Rect?) {
        super.onFocusChanged(gainFocus, direction, previous)
        if (!gainFocus) retireEditor()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) actions.focused()
        if (hasWindowFocus && isFocused) {
            restartEditor()
            if (showKeyboardOnFocus) {
                showKeyboardOnFocus = false
                if (acceptsInput()) keyboard.showSoftInput(this, 0)
            }
        } else {
            if (!hasWindowFocus) touches.cancel()
            retireEditor()
        }
    }

    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        retireEditor()
        if (hints != null) {
            info.inputType = android.text.InputType.TYPE_NULL
            info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            return object : BaseInputConnection(this, false) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    if (hints == null) return false
                    if (!text.isNullOrEmpty()) {
                        for (c in text) {
                            val active = hints ?: break
                            when (c) {
                                in 'a'..'z', in 'A'..'Z' -> handleHintsTypeChar(active, c)
                                '\n', '\r' -> insertHints()
                            }
                        }
                    }
                    return true
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    if (hints == null) return false
                    if (beforeLength > 0) {
                        hintsBackspace()
                        return true
                    }
                    return super.deleteSurroundingText(beforeLength, afterLength)
                }
            }
        }
        info.configureTerminal(session.suggestions)
        val input = TerminalEditor(
            this, { acceptsInput() && isFocused && hasWindowFocus() && drawFrame != null },
            { beginInput(); session.edit(it) },
            { it.action != KeyEvent.ACTION_DOWN || onKeyDown(it.keyCode, it) },
            actions::paste, ::restartEditor, { modifiedText(it) },
        )
        editor = input
        return input.connection()
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        val activeHints = hints
        if (activeHints != null) return handleHintsKeyDown(activeHints, code, event)
        if (!acceptsInput()) return super.onKeyDown(code, event)
        beginInput()
        if (code == KeyEvent.KEYCODE_DEL && modifiers == 0 && event.hasNoModifiers()) {
            if (editor?.deleteSurroundingText(1, 0) == true) return true
        }
        if (event.isCtrlPressed && event.isShiftPressed) {
            when (code) {
                KeyEvent.KEYCODE_V -> { actions.paste(); return true }
                KeyEvent.KEYCODE_C -> { actions.lastOutput(); return true }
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
        val combined = mods or takeMods()
        session.key(key, combined, if (combined and 1 != 0) text.uppercase() else text, event.getUnicodeChar(0).takeIf { it >= 32 } ?: 0)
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

    fun selectOutput() {
        val size = grid ?: return
        if (!canInspect() || rows.isEmpty()) return
        touches.cancel()
        retireEditor()
        val next = TerminalSelection(this, session, actions, size, inset)
        selection = next
        next.beginOutput()
    }

    fun outputRange(cursor: Int): IntRange? {
        val cols = requireNotNull(grid).cols
        return outputLine(cols, wraps, cursor) { i ->
            val cell = rows[i / cols]?.get(i % cols)
            cell != null && cell.flags and 32 == 0 &&
                (cell.flags and SPACER != 0 || cell.text.isNotBlank())
        }
    }

    fun snapColumn(x: Int, y: Int, start: Boolean): Int {
        val row = rows[y] ?: return x
        if (start && row[x].flags and SPACER != 0) return (x - 1).coerceAtLeast(0)
        if (!start && x + 1 < row.size && row[x + 1].flags and SPACER != 0) return x + 1
        return x
    }

    fun wordAt(x: Int, y: Int): IntRange {
        val cols = requireNotNull(grid).cols
        fun word(i: Int): Boolean {
            val cell = rows[i / cols]?.get(i % cols) ?: return false
            return cell.flags and SPACER != 0 || (cell.flags and 32 == 0 && cell.text.isNotBlank())
        }
        var a = y * cols + x
        var b = a
        if (word(a)) {
            while (a > 0 && (a % cols != 0 || wraps[a / cols - 1]) && word(a - 1)) a--
            while (b + 1 < rows.size * cols && ((b + 1) % cols != 0 || wraps[b / cols]) && word(b + 1)) b++
        }
        return a..b
    }

    private fun firstRow(y: Int): Int {
        var first = y
        while (first > 0 && wraps[first - 1]) first--
        return first
    }

    fun lineAt(y: Int): String {
        var last = y
        while (last < rows.lastIndex && wraps[last]) last++
        return buildString { for (i in firstRow(y)..last) appendRow(i) }.trimEnd()
    }

    fun lineOffset(x: Int, y: Int) = buildString {
        for (i in firstRow(y) until y) appendRow(i)
        appendRow(y, x)
    }.length

    fun clearSelection() {
        selection = null
        session.endSelection()
        restartEditor()
        invalidate()
    }

    private data class LinkCellQuery(
        val lineIndex: Int,
        val start: Int,
        val end: Int,
        val col: Int,
        val row: Int,
    )

    private class HintSnapshot(
        val lines: List<HintLine>,
        val linkCells: List<LinkCellQuery>,
        val linkRows: Map<Int, Array<Cell>>,
        val cols: Int,
        val rowCount: Int,
    ) {
        fun withLinks(uris: List<String?>): List<HintLine> {
            if (linkCells.isEmpty()) return lines
            val byLine = HashMap<Int, MutableList<OscLinkSpan>>()
            for ((index, cell) in linkCells.withIndex()) {
                val uri = uris.getOrNull(index)?.takeIf { it.isNotBlank() } ?: continue
                val list = byLine.getOrPut(cell.lineIndex) { ArrayList() }
                val prev = list.lastOrNull()
                if (prev != null && prev.end == cell.start && prev.uri == uri) {
                    list[list.lastIndex] = prev.copy(end = cell.end)
                } else {
                    list.add(OscLinkSpan(cell.start, cell.end, uri))
                }
            }
            if (byLine.isEmpty()) return lines
            return lines.mapIndexed { idx, line ->
                val spans = byLine[idx]
                if (spans == null) line else line.copy(oscLinks = spans)
            }
        }
    }

    private fun unchangedLinkRows(
        frame: IntArray,
        expectedCols: Int,
        expectedRows: Int,
        frozenRows: Map<Int, Array<Cell>>,
    ): Set<Int> {
        if (frame.size < 8 || frame[0] != expectedCols || frame[1] != expectedRows) return emptySet()
        val mask = LINK or SPACER or 32
        val intact = HashSet<Int>(frozenRows.size)
        var offset = 8
        while (offset < frame.size) {
            val rowHeader = frame[offset++]
            val y = rowHeader and 0xffff
            val frozenRow = frozenRows[y]
            var rowMatches = frozenRow != null && frozenRow.size == expectedCols
            for (x in 0 until expectedCols) {
                if (offset + 4 > frame.size) return intact
                offset += 2
                val flags = frame[offset++]
                val length = frame[offset++]
                if (length < 0 || offset + length > frame.size) return intact
                if (rowMatches) {
                    val expected = frozenRow!![x]
                    if ((flags and mask) != (expected.flags and mask)) {
                        rowMatches = false
                    } else if (length == 0) {
                        if (expected.text.isNotEmpty()) rowMatches = false
                    } else if (String(frame, offset, length) != expected.text) {
                        rowMatches = false
                    }
                }
                offset += length
            }
            if (rowMatches) intact.add(y)
        }
        return intact
    }

    private fun isBlankCell(row: Int, col: Int): Boolean {
        val r = rows.getOrNull(row) ?: return true
        val cell = r.getOrNull(col) ?: return true
        return cell.flags and SPACER == 0 && (cell.flags and 32 != 0 || cell.text.isBlank())
    }

    private fun snapshotHintLines(): HintSnapshot {
        val cols = grid?.cols ?: rows.firstNotNullOfOrNull { it?.size } ?: 0
        if (rows.isEmpty() || cols <= 0) return HintSnapshot(emptyList(), emptyList(), emptyMap(), cols, rows.size)
        val lines = ArrayList<HintLine>()
        val linkCells = ArrayList<LinkCellQuery>()
        val linkRows = HashMap<Int, Array<Cell>>()
        var y = 0
        while (y < rows.size) {
            val first = y
            while (y < rows.lastIndex && y < wraps.size && wraps[y]) y++
            val last = y
            y++

            val sb = StringBuilder()
            var cap = 128
            var cRows = IntArray(cap)
            var cCols = IntArray(cap)
            var cEndCols = IntArray(cap)
            var count = 0

            fun appendChar(ch: Char, r: Int, col: Int, endCol: Int) {
                if (count == cap) {
                    cap *= 2
                    cRows = cRows.copyOf(cap)
                    cCols = cCols.copyOf(cap)
                    cEndCols = cEndCols.copyOf(cap)
                }
                sb.append(ch)
                cRows[count] = r
                cCols[count] = col
                cEndCols[count] = endCol
                count++
            }

            val lineIndex = lines.size
            for (rowIdx in first..last) {
                val row = rows[rowIdx] ?: continue
                val rowLimit = if (rowIdx < last) {
                    row.size
                } else {
                    var endCol = row.size
                    while (endCol > 0) {
                        val cell = row[endCol - 1]
                        val blank = (cell.flags and SPACER == 0) && (cell.flags and LINK == 0) &&
                            (cell.flags and 32 != 0 || cell.text.isBlank())
                        if (blank) endCol-- else break
                    }
                    endCol
                }
                var rowHasLink = false
                for (x in 0 until rowLimit) {
                    val cell = row[x]
                    if (cell.flags and SPACER != 0) continue
                    val endCol = if (x + 1 < row.size && row[x + 1].flags and SPACER != 0) x + 1 else x
                    val startChar = count
                    val cellText = if (cell.flags and 32 != 0 || cell.text.isEmpty()) " " else cell.text
                    for (ch in cellText) appendChar(ch, rowIdx, x, endCol)
                    if (cell.flags and LINK != 0) {
                        linkCells.add(LinkCellQuery(lineIndex, startChar, count, x, rowIdx))
                        rowHasLink = true
                    }
                }
                if (rowHasLink) {
                    linkRows[rowIdx] = row.copyOf()
                }
            }
            if (count > 0) {
                lines.add(
                    HintLine(
                        text = sb.toString(),
                        charRows = cRows.copyOf(count),
                        charCols = cCols.copyOf(count),
                        charEndCols = cEndCols.copyOf(count),
                    ),
                )
            }
        }
        return HintSnapshot(lines, linkCells, linkRows, cols, rows.size)
    }

    fun toggleHints(accent: Int) {
        if (hints != null) closeHints(restore = true) else openHints(accent)
    }

    fun openHints(accent: Int) {
        selection?.finish()
        if (picking || drawFrame == null || showingPreview || !session.canInput ||
            boundChannel != (session.layout.value?.channel ?: 0L)) return
        touches.cancel()
        actions.dismiss()
        clearModifiers()
        val snapshot = snapshotHintLines()
        val next = HintsSession(session.inputTarget(), accent, snapshot.lines)
        hints = next
        requestFocus()
        restartEditor()
        invalidate()
        if (snapshot.linkCells.isNotEmpty()) {
            val epoch = generation
            val channel = boundChannel
            val cells = snapshot.linkCells
            val frozenRows = snapshot.linkRows
            val expectedCols = snapshot.cols
            val expectedRows = snapshot.rowCount
            session.query({
                val intactRows = unchangedLinkRows(frame(true), expectedCols, expectedRows, frozenRows)
                if (intactRows.isEmpty()) {
                    emptyList()
                } else {
                    cells.map { cell ->
                        if (cell.row in intactRows) link(cell.col, cell.row) else null
                    }
                }
            }) { uris ->
                if (hints !== next || epoch != generation || channel != boundChannel) return@query
                next.applyOscLinks(snapshot.withLinks(uris))
                invalidate()
            }
        }
    }

    fun closeHints(restore: Boolean = true) {
        if (hints == null) return
        hints = null
        hintsTouch = false
        if (restore) session.redraw()
        restartEditor()
        invalidate()
    }

    fun insertHints(model: TerminalModel? = null): Boolean {
        val active = hints ?: return false
        val chosen = active.selectedMatches
        if (chosen.isEmpty()) return false
        val target = active.target
        val valid = if (model != null) target.current(model) else target.current()
        if (!valid) {
            closeHints(restore = true)
            return false
        }
        val text = formatHintInsert(chosen, active.pathOnlyIds)
        if (text.toByteArray().size > TerminalActions.MAX_BYTES) {
            Toast.makeText(context, "Selection too large", Toast.LENGTH_SHORT).show()
            return false
        }
        closeHints(restore = true)
        if (text.isNotEmpty()) {
            paste(target, text)
            return true
        }
        return false
    }

    fun hintsBackspace(): Boolean {
        val active = hints ?: return false
        val changed = active.backspace()
        if (changed) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            invalidate()
        }
        return changed
    }

    private fun handleHintsTypeChar(active: HintsSession, ch: Char) {
        val prevSelected = active.selectedIds
        active.typeChar(ch.uppercaseChar())
        if (active.selectedIds != prevSelected) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        invalidate()
    }

    private fun handleHintsKeyDown(active: HintsSession, code: Int, event: KeyEvent): Boolean {
        when (code) {
            KeyEvent.KEYCODE_ESCAPE -> {
                closeHints(restore = true)
                return true
            }
            KeyEvent.KEYCODE_DEL -> if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                hintsBackspace()
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                    insertHints()
                    return true
                }
        }
        if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            val unicode = event.getUnicodeChar(0)
            val typed = when {
                unicode in 'a'.code..'z'.code || unicode in 'A'.code..'Z'.code -> unicode.toChar()
                unicode == 0 && code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 'A' + (code - KeyEvent.KEYCODE_A)
                else -> null
            }
            if (typed != null) {
                handleHintsTypeChar(active, typed)
                return true
            }
        }
        return super.onKeyDown(code, event)
    }

    private fun tap(px: Int, py: Int, longPress: Boolean): Boolean {
        val size = grid ?: return true
        if (rows.isEmpty()) return true
        val x = (px / cellWidth).coerceIn(0, size.cols - 1)
        val y = (py / cellHeight).coerceIn(rows.indices)
        if (longPress) {
            retireEditor()
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            val next = TerminalSelection(this, session, actions, size, inset)
            selection = next
            next.begin(x, y)
            return true
        }
        val cell = rows[y]?.getOrNull(x)
        if (cell != null && cell.flags and LINK != 0) {
            val epoch = generation
            session.query({ link(x, y) }) { target ->
                if (epoch == generation && hasWindowFocus() && target != null) actions.link(target)
            }
            return true
        }
        val link = addressAt(lineAt(y), lineOffset(x, y)) ?: return !session.canInput || performClick()
        actions.link(link)
        return true
    }

    private companion object {
        const val LINK = 1 shl 16
        const val SPACER = 1 shl 17
    }

    private fun runGesture(action: String) {
        if (!hasWindowFocus()) return
        if (action == "next_host" || action == "prev_host") {
            navigate(action)
            return
        }
        if (!acceptsInput()) return
        when (action) {
            "keyboard" -> toggleKeyboard()
            "wheel" -> showWheel(session.inputTarget(), Offset(width / 2f, height / 2f), null)
            "next_workspace", "prev_workspace", "next_agent", "prev_agent" -> if (session.host.core) navigate(action)
            else -> navigate(action)
        }
    }

    var wheel by mutableStateOf<WheelRequest?>(null)
        private set

    fun dismissWheel() {
        wheel = null
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && wheel?.target?.current() == true) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) dismissWheel()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && hints != null) {
            if (event.action == KeyEvent.ACTION_DOWN) closeHints(restore = true)
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    private fun finishTap(tap: TwoFingerTap) {
        if (!tap.target.current() || !hasWindowFocus() || !acceptsInput()) return
        val action = bindings.getValue(TerminalGesture.TwoTap)
        if (action != GestureAction.Wheel) {
            action.command(true)?.let(::runGesture)
            return
        }
        val cursor = if (cursorX >= 0 && cursorY >= 0) topInset + cursorY * cellHeight else null
        showWheel(tap.target, tap.center, cursor)
    }

    private fun showWheel(target: InputTarget, point: Offset, cursor: Int?) {
        val bounds = wheelBounds(width, height, density, point, cursor, cellHeight) ?: return
        wheel = WheelRequest(target, bounds)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private val touches = object : GestureDetector.SimpleOnGestureListener(), Runnable {
        private val slop = ViewConfiguration.get(context).scaledDoubleTapSlop
        private var pending: Runnable? = null
        private var lastX = 0f
        private var lastY = 0f
        private var secondTap = false
        private var vertical: Boolean? = null
        private var motion: TerminalScroll? = null
        private var braking = false
        private var flingX = 0
        private var flingY = 0
        private var startX = 0f
        private var startY = 0f
        private var startChannel = 0L
        private var epoch = 0
        fun validStart() = epoch == generation && startChannel == boundChannel
        fun valid() = validStart() && canInspect()
        // A quiet pane can be ready for keyboard and navigation before it sends its first frame.
        fun canGesture() = validStart() && (canInspect() || acceptsInput())

        fun cancel() {
            dismissWheel()
            stopScroll()
            pending?.let { removeCallbacks(it) }
            pending = null
            epoch = -1
            cancelZoom()
        }

        override fun onDown(event: MotionEvent): Boolean {
            braking = motion?.gliding == true
            stopScroll()
            val dx = event.x - lastX
            val dy = event.y - lastY
            secondTap = pending != null && canGesture() && dx * dx + dy * dy <= slop * slop
            pending?.let {
                removeCallbacks(it)
                if (!secondTap) it.run()
                pending = null
            }
            startX = event.x
            startY = event.y
            motion = TerminalScroll(boundChannel, cellHeight, ::pan)
            vertical = null
            epoch = generation
            startChannel = boundChannel
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (braking || !canGesture()) return true
            if (secondTap) {
                bindings.getValue(TerminalGesture.DoubleTap).command(true)?.let(::runGesture)
                return true
            }
            lastX = e.x
            lastY = e.y
            val x = lastX.toInt() - inset
            val y = lastY.toInt() - topInset
            val token = generation
            val channel = boundChannel
            val cached = showingPreview
            // Wait before sending a click to a TUI or opening a link.
            val click = Runnable {
                pending = null
                if (!canGesture() || !hasWindowFocus()) return@Runnable
                if (cached) {
                    if (acceptsInput()) performClick()
                    return@Runnable
                }
                session.pointer(x, y, 0) {
                    if (token == generation && channel == boundChannel && hasWindowFocus() && canInspect()) {
                        val size = grid ?: return@pointer
                        val col = (x / cellWidth).coerceIn(0, size.cols - 1)
                        val row = (y / cellHeight).coerceIn(0, size.rows - 1)
                        session.commandCursor(col, row) { moved ->
                            if (token != generation || channel != boundChannel || !hasWindowFocus() || !canInspect()) return@commandCursor
                            if (moved) restartEditor() else tap(x, y, false)
                        }
                    }
                }
            }
            if (bindings[TerminalGesture.DoubleTap] == GestureAction.Off) click.run()
            else {
                pending = click
                postDelayed(click, ViewConfiguration.getDoubleTapTimeout().toLong())
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (!valid()) return
            val x = e.x.toInt() - inset
            val y = e.y.toInt() - topInset
            val image = if (y in 0 until rows.size * cellHeight) images?.at(x, y, cellWidth, cellHeight) else null
            if (image != null) {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                showImageZoom(context, image)
            } else tap(x, y, true)
        }

        fun finishSwipe(event: MotionEvent) {
            if (vertical != false || !canGesture()) return
            val dx = event.x - startX
            val dy = event.y - startY
            if (abs(dx) >= 56 * density && abs(dx) > 1.5f * abs(dy)) {
                bindings.getValue(TerminalGesture.OneHorizontal).command(dx < 0)?.let(::runGesture)
            }
        }

        override fun onScroll(first: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
            if (vertical == null) vertical = abs(dy) > abs(dx)
            if (vertical != true || !valid()) return true
            val scroll = motion ?: return true
            val lines = scroll.lines(dy)
            if (lines != 0) session.pointer(e.x.toInt() - inset, e.y.toInt() - topInset, lines, scroll)
            return true
        }

        fun stopScroll() {
            motion?.stopped = true
            motion = null
            removeCallbacks(this)
        }

        override fun onFling(first: MotionEvent?, e: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (vertical != true || !valid() || !session.canInput ||
                motion?.fling(context, height, velocityX, velocityY) != true) return false
            flingX = e.x.toInt() - inset
            flingY = e.y.toInt()
            postOnAnimation(this)
            return true
        }

        override fun run() {
            val scroll = motion ?: return
            if (!valid() || !session.canInput || !hasWindowFocus() || scroll.stopped || scroll.atEdge) {
                stopScroll()
                return
            }
            val lines = scroll.nextLines()
            if (lines != 0) session.pointer(flingX, flingY - topInset, lines, scroll, momentum = true)
            if (scroll.gliding) postOnAnimation(this)
        }
    }

    // Let the second contact turn into a scroll or long press until finger-up.
    private val gestures = GestureDetector(context, touches).apply { setOnDoubleTapListener(null) }

    private var previewSize = style.size.toFloat()
    private var zooming = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var twoFingerTap: TwoFingerTap? = null
    private var twoFingerSwipe: TwoFingerSwipe? = null
    private var threeFingerSwipe: ThreeFingerSwipe? = null
    private var threeFingerActive = false
    private var focusX = 0f
    private var focusY = 0f

    private fun cancelZoom() {
        zooming = false
        twoFingerTap = null
        twoFingerSwipe = null
        threeFingerSwipe = null
        threeFingerActive = false
        previewSize = style.size.toFloat()
        invalidate()
    }

    // Preview locally. Reflow the PTY only once, when both fingers are up.
    private val zoom = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            if (!zooming || !canInspect() || twoFingerSwipe?.swiping == true || threeFingerActive) return false
            twoFingerTap = null
            twoFingerSwipe = null
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (zooming && canInspect()) {
                focusX = detector.focusX
                focusY = detector.focusY
                previewSize = (previewSize * detector.scaleFactor).coerceIn(9f, 22f)
                invalidate()
            }
            return true
        }
    }).apply {
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }

    private var selectionTouch = false
    private var hintsTouch = false
    private var hintsDownX = 0f
    private var hintsDownY = 0f
    private var hintsLastY = 0f
    private var hintsPanned = false
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            selectionTouch = selection != null
            hintsTouch = !selectionTouch && hints != null
            if (hintsTouch) {
                hintsDownX = event.x
                hintsDownY = event.y
                hintsLastY = event.y
                hintsPanned = false
            }
        }
        if (selectionTouch) return selection?.touch(event) ?: true
        if (hintsTouch || hints != null) {
            if (!hintsTouch) return true
            val active = hints ?: run {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    hintsTouch = false
                }
                return true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> hintsPanned = true
                MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
                    if (!hintsPanned && kotlin.math.hypot(event.x - hintsDownX, event.y - hintsDownY) > touchSlop) {
                        hintsPanned = true
                        hintsLastY = event.y
                    } else if (hintsPanned) {
                        val dy = (hintsLastY - event.y).roundToInt()
                        if (dy != 0) {
                            pan(dy)
                            hintsLastY = event.y
                        }
                    }
                }
                MotionEvent.ACTION_UP -> if (!hintsPanned) {
                    val hit = active.hitTest(
                        event.x - inset, event.y - topInset, grid?.cols ?: 0, rows.size,
                        cellWidth, cellHeight, density, faces[1], ink.textSize, ::isBlankCell,
                    )
                    if (hit != null) {
                        active.toggle(hit.id)
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        invalidate()
                    }
                    requestFocus()
                }
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                hintsTouch = false
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            twoFingerTap = if (acceptsInput() && bindings[TerminalGesture.TwoTap] != GestureAction.Off)
                TwoFingerTap(event, session.inputTarget(), touchSlop) else null
        } else if (twoFingerTap?.track(event) == false) twoFingerTap = null
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount == 2 && !zooming) {
                val valid = touches.validStart() && hasWindowFocus() && !picking && drawFrame != null
                val tap = twoFingerTap
                touches.cancel()
                zooming = valid
                if (valid) {
                    twoFingerTap = tap
                    twoFingerSwipe = TwoFingerSwipe(event, density, bindings)
                }
            } else if (event.pointerCount == 3 && zooming && !threeFingerActive) {
                twoFingerSwipe = null
                previewSize = style.size.toFloat()
                invalidate()
                threeFingerActive = true
                threeFingerSwipe = ThreeFingerSwipe(event, density, bindings)
            } else if (twoFingerSwipe?.swiping == true || threeFingerActive) {
                cancelZoom()
            } else twoFingerSwipe = null
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 3) threeFingerSwipe?.track(event)
                else if (event.pointerCount == 2 && !threeFingerActive) twoFingerSwipe?.track(event)
            }
            MotionEvent.ACTION_CANCEL -> {
                touches.cancel()
                cancelZoom()
            }
        }
        if (!threeFingerActive) zoom.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && zooming) {
            val action = threeFingerSwipe?.action ?: twoFingerSwipe?.action
            val tap = twoFingerTap?.takeUnless { twoFingerSwipe?.swiping == true }
            val wasThreeFinger = threeFingerActive
            twoFingerSwipe = null
            threeFingerSwipe = null
            threeFingerActive = false
            val size = previewSize.roundToInt()
            if (action != null) {
                cancelZoom()
                runGesture(action)
            } else if (!wasThreeFinger && canInspect() && hasWindowFocus() && size != style.size) {
                zooming = false
                changeSize(size)
            } else {
                cancelZoom()
                if (tap != null && tap.paired && !wasThreeFinger) finishTap(tap)
            }
        }
        val handled = gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) touches.finishSwipe(event)
        return handled
    }

    override fun performClick(): Boolean {
        super.performClick()
        requestFocus()
        // The More dialog may still own the window until its dismissal completes.
        showKeyboardOnFocus = !hasWindowFocus()
        if (!showKeyboardOnFocus) keyboard.showSoftInput(this, 0)
        return true
    }
}
