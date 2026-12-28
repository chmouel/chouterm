package com.chmouel.chouterm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalActionsTest {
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
