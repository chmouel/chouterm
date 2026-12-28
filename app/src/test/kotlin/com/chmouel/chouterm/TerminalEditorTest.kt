package com.chmouel.chouterm

import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class TerminalEditorTest {
    private val changes = mutableListOf<Edit>()
    private val keys = mutableListOf<Int>()
    private val pastes = mutableListOf<String?>()
    private var focused = true
    private var resets = 0

    private fun connect(shortcut: (String) -> Boolean = { false }): InputConnection = TerminalEditor(
        View(RuntimeEnvironment.getApplication()), { focused }, changes::add,
        { keys.add(it.keyCode) }, pastes::add, { resets++ }, shortcut,
    ).connection()

    @Test fun modifiedCompositionRestartsBeforeTheNextLetter() {
        val ime = connect { it == "c" }
        assertTrue(ime.setComposingText("c", 1))
        assertEquals(1, resets)
        connect().commitText("d", 1)
        assertEquals(listOf(Edit(insert = "d")), changes)
    }

    @Test fun onlyLiteralInputAsksForPrivateKeyboardMode() {
        val info = EditorInfo()
        info.configureTerminal(false)
        assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        info.configureTerminal(true)
        assertEquals(0, info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertEquals(0, info.inputType and InputType.TYPE_MASK_VARIATION)
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
    }

    @Test fun correctionsToIndividuallyCommittedLettersUseAbsoluteRanges() {
        val ime = connect()
        ime.commitText("echo ", 1)
        for (c in "teh") {
            ime.commitText(c.toString(), 1)
            assertEquals(Edit(insert = c.toString()), changes.last())
        }
        val text = ime.getSurroundingText(100, 100, 0)!!
        assertEquals(5, text.offset)
        assertEquals("teh", text.text.toString())
        assertFalse(ime.replaceText(0, 4, "old", 1, null))
        assertTrue(ime.replaceText(5, 8, "the", 1, null))
        assertEquals(Edit(erase = 2, insert = "he"), changes.last())
        assertEquals(5, changes.size)
    }

    @Config(sdk = [26, 31, 35])
    @Test fun compositionReachesTheTerminalDuringNestedBatches() {
        val ime = connect()
        ime.beginBatchEdit()
        ime.beginBatchEdit()
        ime.setComposingText("/re", 1)
        ime.setComposingText("/res", 1)
        assertEquals(listOf(Edit(insert = "/re"), Edit(insert = "s")), changes)
        assertTrue(ime.endBatchEdit())
        ime.commitCompletion(CompletionInfo(1, 0, "/resume"))
        assertEquals(Edit(insert = "ume"), changes.last())
        assertFalse(ime.endBatchEdit())
        ime.finishComposingText()
        assertEquals(3, changes.size)
    }

    @Test fun dictationCanReviseALivePhraseWithoutReplayingIt() {
        val ime = connect()
        ime.setComposingText("some long test", 1)
        val snapshot = ime.getExtractedText(ExtractedTextRequest(), InputConnection.GET_EXTRACTED_TEXT_MONITOR)!!
        assertEquals("some long test", snapshot.text)
        ime.setComposingText("some short test", 1)
        assertEquals(Edit(move = -5, erase = 4, insert = "short", restore = 5), changes.last())
        ime.commitText("some short test", 1)
        assertEquals("test", ime.getTextBeforeCursor(99, 0).toString())
        assertEquals(2, changes.size)
    }

    @Test fun replacementsRespectUnicodeAndSelections() {
        val ime = connect()
        ime.commitText("ab😀cd", 1)
        assertFalse(ime.replaceText(3, 4, "x", 1, null))
        assertTrue(ime.replaceText(4, 2, "界", 1, null))
        assertEquals(Edit(move = -2, erase = 1, insert = "界"), changes.last())
        assertTrue(ime.setSelection(4, 4))
        assertEquals(Edit(move = 1), changes.last())
        ime.deleteSurroundingTextInCodePoints(1, 1)
        assertEquals("ab界", ime.getTextBeforeCursor(10, 0).toString())
        assertEquals(Edit(move = 1, erase = 2), changes.last())
    }

    @Test fun backspaceAvoidsSplittingSurrogatePairs() {
        val ime = connect()
        ime.commitText("x😀", 1)
        ime.deleteSurroundingText(1, 0)
        assertEquals(Edit(erase = 1), changes.last())
        assertEquals("x", ime.getTextBeforeCursor(10, 0).toString())
        ime.deleteSurroundingText(2, 0)
        assertEquals(listOf(Edit(erase = 1), Edit(erase = 1)), changes.takeLast(2))
    }

    @Test fun inputBarriersRejectLateQueriesAndChanges() {
        val ime = connect()
        ime.setComposingText("terminal", 1)
        focused = false
        assertNull(ime.getTextBeforeCursor(50, 0))
        assertFalse(ime.commitText("wrong", 1))
        ime.closeConnection()
        focused = true
        assertNull(ime.getSurroundingText(10, 10, 0))
        assertFalse(ime.replaceText(0, 0, "late", 1, null))
        assertFalse(ime.deleteSurroundingText(10, 1))
        assertFalse(ime.finishComposingText())
        assertFalse(ime.performContextMenuAction(android.R.id.paste))
        connect().commitText("new", 1)
        assertEquals(listOf(Edit(insert = "terminal"), Edit(insert = "new")), changes)
    }

    @Test fun enterIsAKeyAndUntrustedMultilineTextGoesThroughPaste() {
        val ime = connect()
        ime.commitText("\n", 1)
        ime.commitText("a\nb", 1)
        ime.performContextMenuAction(android.R.id.paste)
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER), keys)
        assertEquals(listOf("a\nb", null), pastes)
        assertTrue(changes.isEmpty())
    }

    @Test fun overlongPreeditRestartsTheConnection() {
        val ime = connect()
        ime.commitText("x".repeat(1024), 1)
        ime.commitText("y", 1)
        assertEquals(1, resets)
    }
}
