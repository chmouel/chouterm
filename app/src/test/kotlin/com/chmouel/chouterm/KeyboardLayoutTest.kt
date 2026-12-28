package com.chmouel.chouterm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class KeyboardLayoutTest {
    @Test fun whipitLayoutRoundTripsAndAlignsNavigation() {
        val layout = KeyboardLayout.default
        assertEquals(layout, KeyboardLayout.parse(layout.json()))
        val columns = layout.columns()
        assertEquals(13, columns.size)
        assertEquals("arrow_up", columns[8].first?.id)
        assertEquals("arrow_down", columns[8].second?.id)
        assertEquals("\u0003", columns[10].second?.send)
        assertEquals("\u0060", symbols["sym_backtick"])
        val mixed = KeyboardLayout.parse("""[["esc","arrow_up","tab","end"],["snippets"]]""")
        assertEquals(listOf("esc", "arrow_up", "end", "tab"), mixed.columns().map { it.first?.id })
    }

    @Test fun invalidInputIsRejected() {
        for (invalid in listOf("[]", "[[],[],[]]", """[["nope"],[]]""", """[[{"label":"x"}],[]]""",
            """[["prefix+"],[]]""", """[["ctrl"],[]]x""")) {
            assertTrue(invalid, runCatching { KeyboardLayout.parse(invalid) }.isFailure)
        }
    }

    @Test fun standalonePrefixKeyUsesTheConfiguredPrefix() {
        val key = KeyboardLayout.default.rows.last().single { it.id == "prefix" }
        assertEquals("PF", key.label)
        assertEquals("\u0002", prefixBytes(KeyboardLayout.default.prefix))
        val custom = KeyboardLayout.parse("""{"prefix":"`","rows":[["prefix"],["sym_backtick"]]}""")
        assertEquals(key, custom.rows.first().single())
        assertEquals("`", prefixBytes(custom.prefix))
        assertEquals("`", custom.rows.last().single().label)
    }

    @Test fun escapeSequencesAndPrefixes() {
        assertEquals("\u001b[A\r\n\t\\", decodeKeys("""\x1b[A\r\n\t\\"""))
        assertEquals("\u0002k", prefixSequence("prefix+k", KeyboardLayout.default.prefix))
        val config = KeyboardLayout.parse("""{"prefix":"ctrl+a","rows":[["prefix+k"],[]]}""")
        assertEquals("\u0001k", prefixSequence("prefix+k", config.prefix))
        assertEquals(config, KeyboardLayout.parse(config.configJson()))
        assertEquals("\u0002k", prefixSequence("prefix+k", "\u0002"))
        assertEquals("\u0060\r", prefixSequence("prefix+enter", "\u0060"))
        assertEquals("echo prefix+k", prefixSequence("echo prefix+k", "\u0060"))
        assertEquals("\u001b\\\n", decodeKeys(encodeKeys("\u001b\\\n")))
    }

    @Test fun snippetsAndKeyboardPersist() = runBlocking {
        val layout = KeyboardLayout.parse("""[["prefix+k"],[{"label":"WK","send":"prefix+k"}]]""", KeySize.Compact, "\u0002")
        val snippet = Snippet(title = "Status", command = "git status\r\n")
        assertEquals("git status\r", snippet.payload())
        assertEquals("ls", snippet.copy(command = "ls", sendEnter = false).payload())
        val library = Library(keyboard = layout, snippets = listOf(snippet))
        val store = Hosts(RuntimeEnvironment.getApplication())
        store.save(library)
        assertEquals(library, store.load())
    }
}
