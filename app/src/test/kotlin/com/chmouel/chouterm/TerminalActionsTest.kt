package com.chmouel.chouterm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalActionsTest {
    @Test fun alwaysConfirmPreservesTheCommandWarning() {
        assertNull(pasteConfirmation("hello", false))
        assertEquals("Paste into terminal?", pasteConfirmation("hello", true))
        for (always in listOf(false, true)) {
            assertEquals("Paste may run commands", pasteConfirmation("hello\n", always))
        }
    }

    @Test fun directoryPathsDecodeOnlyFileUrisAndRejectHiddenControls() {
        assertEquals("/my repo/a+b", directoryPath("file://remote/my%20repo/a+b"))
        assertEquals("/my%20repo", directoryPath("/my%20repo"))
        for (invalid in listOf("", "relative", "https://example.org/tmp", "file:///tmp/%", "file:///tmp/%0A",
            "/tmp/\u202e", "/tmp/\u2028", "/tmp/\u2029")) {
            assertNull(directoryPath(invalid))
        }
    }

    @Test fun dialogPreviewsExposeHiddenControls() {
        assertEquals("a\\u202eb\\u000a", preview("a\u202eb\n"))
        assertEquals("one… (truncated)", preview("onetwo", 3))
    }

    @Test fun onlyExplicitWebDestinationsCanOpen() {
        for (uri in listOf(
            "javascript:alert(1)", "intent://example.org", "file:///tmp/x", "content://example.org",
            "https://example.org@evil.com", "https:///path", "https://example.org/\u202eevil",
            "https://example.org/\n", "https://example.org\\@evil.com",
        )) assertNull(uri, webLink(uri))
        val web = "HTTPS://example.org:8080/a?b=c#fragment"
        assertEquals(web, webLink(web))
    }

    @Test fun plainTextTapChoosesTheRightAddress() {
        val text = "文 (https://a.org). See https://b.org/wiki/Foo_(bar)."
        assertEquals("https://a.org", addressAt(text, 5))
        assertEquals("https://b.org/wiki/Foo_(bar)", addressAt(text, text.indexOf("Foo")))
        assertNull(addressAt(text, 0))
    }
}

class HistorySearchTest {
    @Test fun historySnippetsDropPartialEmojiAtEitherEdge() {
        assertEquals("hello", "🌍hello🌍".historySlice(1, 8))
        assertEquals("hello🌍", "🌍hello🌍".historySlice(2, 9))
        assertEquals("", "🌍".historySlice(0, 1))
    }

    @Test fun historyMatchesAreLiteralAndUseUtf16Offsets() {
        val text = "🌍É.*\né.* é1"
        assertEquals(listOf(6, 2), historyMatches(text, "é.*"))
        assertEquals(emptyList<Int>(), historyMatches(text, ""))
        assertEquals(emptyList<Int>(), historyMatches(text, "missing"))
    }

    @Test fun frequentMatchesKeepTheNewestResultsAndAnOverflowIndicator() {
        val matches = historyMatches("a".repeat(9000), "aa")
        assertEquals(1001, matches.size)
        assertEquals(8998, matches.first())
        assertEquals(6998, matches.last())
    }
}

class OutputSelectionTest {
    @Test fun startsAboveAWrappedPromptAndSkipsBlankRows() {
        val screen = "  abc" + "def  " + "     " + "long " + "❯    "
        val wraps = booleanArrayOf(true, false, false, true, false)
        assertEquals(2..7, outputLine(5, wraps, 4) { screen[it] != ' ' })
        assertEquals(15..20, outputLine(5, wraps, -1) { screen[it] != ' ' })
    }

    @Test fun singleLineAndEmptyScreens() {
        assertEquals(1..3, outputLine(5, BooleanArray(1), 0) { it in 1..3 })
        assertNull(outputLine(5, BooleanArray(1), 0) { false })
    }
}
