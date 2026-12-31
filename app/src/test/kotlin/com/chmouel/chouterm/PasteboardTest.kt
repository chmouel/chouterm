package com.chmouel.chouterm

import android.util.AtomicFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PasteboardTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun historyKeepsOneHundredUnpinnedAndEveryPinnedEntry() {
        var rows = listOf(PasteboardEntry(text = "keep", pinned = true))
        repeat(150) { rows = rows.recordCopy("command $it") }
        assertEquals(101, rows.size)
        assertEquals("command 149", rows.first().text)
        assertEquals("command 50", rows[99].text)
        assertEquals("keep", rows.searchPasteboard("").first().text)
        val copied = rows.recordCopy("keep")
        assertEquals(rows.size, copied.size)
        assertTrue(copied.first().pinned)
        assertEquals(rows.last().id, copied.first().id)
        assertEquals(100, rows.map { it.copy(pinned = false) }.trimPasteboard().size)
    }

    @Test fun searchIsLiteralCaseInsensitiveAndIncludesLineBreaksAndTextBeyondPreviews() {
        val text = "intro\n".repeat(30) + "  SELECT [a].*\n  FROM table\n"
        val item = PasteboardEntry(text = text)
        assertEquals(listOf(item), listOf(item).searchPasteboard("[A].*\n  from"))
        assertTrue(listOf(item).searchPasteboard(".*FROM").isEmpty())
        val result = pasteboardResults(listOf(item), "[A].*\n  from").single()
        assertTrue(result.snippet.contains("SELECT [a].*\n  FROM"))
        assertTrue(result.summary.contains("L31 · 1 match"))
        val longLine = "x".repeat(9000) + "needle\nnext"
        assertTrue(pasteboardSnippet(longLine, "needle").contains("needle"))
        assertTrue(pasteboardSnippet(longLine, "needle").length < 810)
        assertEquals(listOf(0, 4), pasteboardMatches("a\nb a\nb", "A\nB"))
        val longQuery = "first\nsecond\n".repeat(100)
        val longResult = pasteboardResults(listOf(PasteboardEntry(text = longQuery)), longQuery).single()
        assertEquals(0 until 800, longResult.highlights.single())
        assertTrue(longResult.snippet.endsWith("…"))
    }

    @Test fun exactWhitespaceIsKeptButEmptyAndOversizedUtf8CopiesAreRejected() {
        val text = "\t one\r\n\n two  "
        val rows = emptyList<PasteboardEntry>().recordCopy(text)
        assertEquals(text, rows.single().text)
        assertSame(rows, rows.recordCopy(""))
        assertSame(rows, rows.recordCopy("é".repeat(TerminalActions.MAX_BYTES / 2 + 1)))
        assertTrue(pasteboardTextAllowed("é".repeat(TerminalActions.MAX_BYTES / 2)))
        assertEquals("\t one\\u000d\n\n two  ", pasteboardDisplay(text))
        assertEquals("\\u001b[0m\\u202e", pasteboardDisplay("\u001b[0m\u202e"))
        assertEquals("a\\u{e0001}b🌍", pasteboardDisplay("a\uDB40\uDC01b🌍"))
    }

    @Test fun chunksPreserveSourceOffsetsAndNeverSplitEmoji() {
        val text = "x".repeat(1023) + "🌍\n\nlast\n"
        val chunks = pasteboardChunks(text)
        assertEquals(listOf(1, 1, 2, 3, 4), chunks.map { it.line })
        assertEquals(listOf(false, true, false, false, false), chunks.map { it.continued })
        assertEquals("🌍", text.substring(chunks[1].start, chunks[1].end))
        assertTrue(chunks.all { it.end - it.start <= 1024 })
        assertEquals(text.length, chunks.last().start)
        assertEquals("🌍", pasteboardSnippet("🌍", ""))
    }

    @Test fun encryptedHistoryRestoresExactMultilineTextPinsAndDeletion() = runBlocking {
        val file = AtomicFile(File(folder.root, "history"))
        val key = KeyGenerator.getInstance("AES").generateKey()
        val board = Pasteboard(file) { key }
        val text = "  printf '%s\\n' hello\n\tsecond\r\n🌍"
        board.copy(text)
        val saved = withTimeout(5000) { board.entries.first { it.size == 1 } }.single()
        board.pin(saved.id, true)
        withTimeout(5000) { board.entries.first { it.singleOrNull()?.pinned == true } }
        assertFalse(file.readFully().decodeToString().contains("printf"))
        val restored = Pasteboard(file) { key }
        val entry = withTimeout(5000) { restored.entries.first { it.isNotEmpty() } }.single()
        assertEquals(saved.copy(pinned = true), entry)
        restored.delete(entry.id)
        withTimeout(5000) { restored.entries.first { it.isEmpty() } }
        val deleted = Pasteboard(file) { key }
        withTimeout(5000) { deleted.loading.first { !it } }
        assertTrue(deleted.entries.value.isEmpty())
    }

    @Test fun failedCopyIsSavedWithTheNextCopyAndSurvivesRetry() = runBlocking {
        val file = AtomicFile(File(folder.root, "history"))
        val key = KeyGenerator.getInstance("AES").generateKey()
        val attempts = AtomicInteger()
        val board = Pasteboard(file) { check(attempts.incrementAndGet() != 1); key }
        board.copy("first")
        withTimeout(5000) { board.error.first { it != null } }
        assertTrue(board.entries.value.isEmpty())
        board.copy("second")
        val saved = withTimeout(5000) { board.entries.first { it.isNotEmpty() } }
        assertEquals(listOf("second", "first"), saved.map { it.text })
        board.retry()
        withTimeout(5000) { board.error.first { it == null } }
        val restored = Pasteboard(file) { key }
        withTimeout(5000) { restored.loading.first { !it } }
        assertEquals(saved, restored.entries.value)
    }

    @Test fun failedPinAndDeletionAreSavedInOrderWithTheNextCopy() = runBlocking {
        val file = AtomicFile(File(folder.root, "history"))
        val key = KeyGenerator.getInstance("AES").generateKey()
        val attempts = AtomicInteger()
        val board = Pasteboard(file) { check(attempts.incrementAndGet() !in 3..4); key }
        board.copy("keep")
        board.copy("remove")
        val initial = withTimeout(5000) { board.entries.first { it.size == 2 } }
        board.pin(initial.last().id, true)
        withTimeout(5000) { board.error.first { it != null } }
        board.delete(initial.first().id)
        board.copy("latest")
        val saved = withTimeout(5000) { board.entries.first { it.firstOrNull()?.text == "latest" } }
        assertEquals(listOf("latest", "keep"), saved.map { it.text })
        assertTrue(saved.last().pinned)
        val restored = Pasteboard(file) { key }
        withTimeout(5000) { restored.loading.first { !it } }
        assertEquals(saved, restored.entries.value)
    }

    @Test fun retryAppliesFailedDeleteThenCopyInOrder() = runBlocking {
        val file = AtomicFile(File(folder.root, "history"))
        val key = KeyGenerator.getInstance("AES").generateKey()
        val attempts = AtomicInteger()
        val board = Pasteboard(file) { check(attempts.incrementAndGet() !in 3..4); key }
        board.copy("saved")
        val original = withTimeout(5000) { board.entries.first { it.isNotEmpty() } }.single()
        board.pin(original.id, true)
        withTimeout(5000) { board.entries.first { it.singleOrNull()?.pinned == true } }
        board.delete(original.id)
        withTimeout(5000) { board.error.first { it != null } }
        board.copy("saved")
        board.retry()
        val saved = withTimeout(5000) { board.entries.first { it.singleOrNull()?.id != original.id } }.single()
        assertEquals("saved", saved.text)
        assertFalse(saved.pinned)
        val restored = Pasteboard(file) { key }
        withTimeout(5000) { restored.loading.first { !it } }
        assertEquals(listOf(saved), restored.entries.value)
    }

    @Test fun copiesQueuedDuringFailedLoadAreRetriedAfterSavedHistory() = runBlocking {
        val file = AtomicFile(File(folder.root, "history"))
        val key = KeyGenerator.getInstance("AES").generateKey()
        val first = Pasteboard(file) { key }
        first.copy("saved")
        withTimeout(5000) { first.entries.first { it.isNotEmpty() } }
        val original = file.readFully()
        val attempts = AtomicInteger()
        val restored = Pasteboard(file) { check(attempts.incrementAndGet() > 3); key }
        withTimeout(5000) { restored.error.first { it != null } }
        restored.copy("first")
        restored.copy("second")
        assertArrayEquals(original, file.readFully())
        restored.retry()
        val saved = withTimeout(5000) { restored.entries.first { it.size == 3 } }
        assertEquals(listOf("second", "first", "saved"), saved.map { it.text })
        val reloaded = Pasteboard(file) { key }
        withTimeout(5000) { reloaded.loading.first { !it } }
        assertEquals(saved, reloaded.entries.value)
    }

    @Test fun unavailableKeyNeverOverwritesSavedHistoryAndRetryRecovers() = runBlocking {
        val file = AtomicFile(File(folder.root, "history"))
        val key = KeyGenerator.getInstance("AES").generateKey()
        val first = Pasteboard(file) { key }
        first.copy("saved")
        withTimeout(5000) { first.entries.first { it.isNotEmpty() } }
        val original = file.readFully()
        var available = false
        val restored = Pasteboard(file) { check(available); key }
        withTimeout(5000) { restored.error.first { it != null } }
        assertArrayEquals(original, file.readFully())
        available = true
        restored.retry()
        assertEquals("saved", withTimeout(5000) { restored.entries.first { it.isNotEmpty() } }.single().text)
        assertArrayEquals(original, file.readFully())
    }
}
