package com.chmouel.chouterm

import android.os.Build
import android.text.InputType
import android.text.Selection
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi

internal fun EditorInfo.configureTerminal(suggestions: Boolean) {
    inputType = InputType.TYPE_CLASS_TEXT or if (suggestions) {
        InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
    } else {
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }
    imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
        EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
    // Gboard disables voice typing in private mode.
    if (!suggestions) imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    initialSelStart = 0
    initialSelEnd = 0
}

// Movement and deletion use code points. Android's selection offsets use UTF-16.
internal data class Edit(
    val move: Int = 0,
    val erase: Int = 0,
    val insert: String = "",
    val restore: Int = 0,
    val delete: Int = 0,
)

internal class TerminalEditor(
    private val view: View,
    private val focused: () -> Boolean,
    private val send: (Edit) -> Unit,
    private val key: (KeyEvent) -> Boolean,
    private val paste: (String?) -> Unit,
    private val restart: () -> Unit,
    private val shortcut: (String) -> Boolean = { false },
) : BaseInputConnection(view, true) {
    private val buffer = checkNotNull(super.getEditable())
    private var closed = false
    private var depth = 0
    private var pending = false
    private var monitor: Int? = null
    private var origin = 0
    private val active get() = !closed && focused()
    private val start get() = Selection.getSelectionStart(buffer)
    private val end get() = Selection.getSelectionEnd(buffer)
    val hasContext get() = origin != 0 || buffer.isNotEmpty()

    fun connection(): InputConnection = when {
        Build.VERSION.SDK_INT >= 34 -> Replacements()
        Build.VERSION.SDK_INT >= 31 -> Surrounding()
        else -> this
    }

    override fun closeConnection() {
        closed = true
        super.closeConnection()
        monitor = null
        buffer.clear()
        buffer.clearSpans()
        Selection.setSelection(buffer, 0)
    }

    override fun beginBatchEdit(): Boolean {
        if (!active) return false
        depth++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (!active || depth == 0) return false
        depth--
        publish()
        return depth > 0
    }

    override fun getTextBeforeCursor(length: Int, flags: Int) =
        if (active && length >= 0) super.getTextBeforeCursor(length, flags) else null
    override fun getTextAfterCursor(length: Int, flags: Int) =
        if (active && length >= 0) super.getTextAfterCursor(length, flags) else null
    override fun getSelectedText(flags: Int) = if (active) super.getSelectedText(flags) else null

    private fun snapshot() = ExtractedText().also {
        it.text = buffer.toString()
        it.startOffset = origin
        it.partialStartOffset = -1
        it.partialEndOffset = -1
        it.selectionStart = start
        it.selectionEnd = end
    }

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
        if (!active || request == null) return null
        if (flags and GET_EXTRACTED_TEXT_MONITOR != 0) monitor = request.token
        return snapshot()
    }

    // Only the active word and composition can be revised. Older words are
    // forgotten locally, but the IME still addresses them in absolute offsets.
    private fun publish() {
        if (!active || !pending || depth != 0) return
        pending = false
        var cut = minOf(start, end)
        while (cut > 0 && buffer[cut - 1] == ' ') cut--
        while (cut > 0 && !buffer[cut - 1].isWhitespace()) cut--
        val composing = getComposingSpanStart(buffer)
        if (composing >= 0) cut = minOf(cut, composing)
        if (cut > 0) {
            buffer.delete(0, cut)
            origin += cut
        }
        val manager = view.context.getSystemService(InputMethodManager::class.java)
        val first = getComposingSpanStart(buffer)
        val last = getComposingSpanEnd(buffer)
        val composingNow = first >= 0 && last >= 0
        manager.updateSelection(view, origin + start, origin + end,
            if (composingNow) origin + first else -1,
            if (composingNow) origin + last else -1)
        monitor?.let { manager.updateExtractedText(view, it, snapshot()) }
    }

    // A batch delays IME notifications only. Each change must reach interactive
    // programs immediately, including intermediate composing text.
    private inline fun edit(change: () -> Boolean): Boolean {
        if (!active) return false
        val before = buffer.toString()
        val cursor = before.codePointCount(0, end)
        depth++
        val changed = try { change() } finally { depth-- }
        if (!changed) return false
        val old = before.codePoints().toArray()
        val new = buffer.toString().codePoints().toArray()
        var left = 0
        while (left < minOf(old.size, new.size) && old[left] == new[left]) left++
        var a = old.size
        var b = new.size
        while (a > left && b > left && old[a - 1] == new[b - 1]) { a--; b-- }
        val next = Character.codePointCount(buffer, 0, end)
        if (old.contentEquals(new)) {
            if (cursor != next) send(Edit(move = next - cursor))
        } else {
            send(Edit(a - cursor, a - left, String(new, left, b - left), next - b))
        }
        pending = true
        if (buffer.length > 1024) restart() else publish()
        return true
    }

    private fun input(text: CharSequence?, position: Int, composing: Boolean): Boolean {
        if (!active) return false
        val value = text?.toString().orEmpty()
        if (value == "\n" || value == "\r" || value == "\r\n") return performEditorAction(EditorInfo.IME_ACTION_DONE)
        if (value.length == 1 && shortcut(value)) {
            restart()
            return true
        }
        if (value.any(Char::isISOControl) || value.length > 1024) {
            paste(value)
            return true
        }
        return edit {
            if (composing) super.setComposingText(value, position) else super.commitText(value, position)
        }
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int) = input(text, newCursorPosition, false)
    override fun setComposingText(text: CharSequence?, newCursorPosition: Int) = input(text, newCursorPosition, true)
    override fun commitCompletion(text: CompletionInfo?) = text?.text?.let { commitText(it, 1) } ?: false
    override fun finishComposingText() = edit { super.finishComposingText() }

    private fun boundary(i: Int) = i in 0..buffer.length &&
        (i == 0 || i == buffer.length || !Character.isSurrogatePair(buffer[i - 1], buffer[i]))

    private inline fun range(from: Int, to: Int, op: (Int, Int) -> Boolean): Boolean {
        val l = from - origin
        val r = to - origin
        return boundary(l) && boundary(r) && edit { op(l, r) }
    }

    override fun setSelection(start: Int, end: Int) = range(start, end) { a, b -> super.setSelection(a, b) }

    override fun setComposingRegion(start: Int, end: Int) =
        range(start, end) { a, b -> super.setComposingRegion(a, b) }

    private fun replace(from: Int, to: Int, text: CharSequence, pos: Int): Boolean {
        if (text.length > 1024 || text.any(Char::isISOControl)) return false
        return range(from, to) { a, b ->
            removeComposingSpans(buffer)
            Selection.setSelection(buffer, minOf(a, b), maxOf(a, b))
            super.commitText(text.toString(), pos)
        }
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) =
        remove(beforeLength, afterLength, false)
    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
        remove(beforeLength, afterLength, true)

    private fun remove(before: Int, after: Int, points: Boolean): Boolean {
        if (!active || before < 0 || after < 0) return false
        val l = minOf(start, end)
        val r = maxOf(start, end)
        val left = if (points) Character.codePointCount(buffer, 0, l) else l
        val right = if (points) Character.codePointCount(buffer, r, buffer.length) else buffer.length - r
        var from = if (points) Character.offsetByCodePoints(buffer, l, -minOf(left, before)) else l - minOf(left, before)
        var to = if (points) Character.offsetByCodePoints(buffer, r, minOf(right, after)) else r + minOf(right, after)
        if (!boundary(from)) from--
        if (!boundary(to)) to++
        val result = edit {
            buffer.delete(r, to)
            buffer.delete(from, l)
            true
        }
        if (!active) return result
        if (before > left) {
            val distance = Character.codePointCount(buffer, 0, end)
            send(Edit(-distance, (before - left).coerceAtMost(256), restore = distance))
        }
        if (after > right) {
            val distance = Character.codePointCount(buffer, end, buffer.length)
            send(Edit(distance, delete = (after - right).coerceAtMost(256), restore = -distance))
        }
        return result
    }

    override fun performContextMenuAction(id: Int): Boolean {
        if (!active || id !in listOf(android.R.id.paste, android.R.id.pasteAsPlainText)) return false
        paste(null)
        return true
    }

    override fun sendKeyEvent(event: KeyEvent) = active && key(event)
    override fun performEditorAction(actionCode: Int) = active && actionCode != EditorInfo.IME_ACTION_NONE &&
        key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))

    @RequiresApi(31)
    private open inner class Surrounding : InputConnectionWrapper(this@TerminalEditor, false) {
        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
            if (!active || minOf(beforeLength, afterLength) < 0) return null
            val left = (minOf(start, end) - beforeLength).coerceAtLeast(0)
            val last = maxOf(start, end)
            val right = last + minOf(afterLength, buffer.length - last)
            val text = if (flags and GET_TEXT_WITH_STYLES != 0) buffer.subSequence(left, right)
                else buffer.substring(left, right)
            return SurroundingText(text, start - left, end - left, origin + left)
        }
    }

    @RequiresApi(34)
    private inner class Replacements : Surrounding() {
        override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) =
            replace(start, end, text, newCursorPosition)
    }
}
