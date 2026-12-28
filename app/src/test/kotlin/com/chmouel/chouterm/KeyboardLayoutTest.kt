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
            """[[{"label":"x","send":"hello","action":"space.next"}],[]]""",
            """[[{"label":"x","action":"machine.exec"}],[]]""",
            """{"bindings":{"prefix+k":"tab.next","prefix+k":"tab.prev"},"rows":[[],[]]}""",
            """{"bindings":{"prefix+k":"mod.open:unknown"},"rows":[[],[]]}""",
            """{"bindings":{"prefix+":"tab.next"},"rows":[[],[]]}""",
            """[["prefix+"],[]]""", """[["ctrl"],[]]x""")) {
            assertTrue(invalid, runCatching { KeyboardLayout.parse(invalid) }.isFailure)
        }
    }

    @Test fun herdrActionsAndLiteralKeysStayDistinct() {
        val config = KeyboardLayout.parse("""{
            "prefix":"\u0060", "bindings":{"prefix+k":"tab.prev","prefix+shift-x":"space.next"},
            "rows":[["prefix",{"label":"WK","action":"space.prev"}],[{"label":"P","send":"prefix+k"}]]
        }""")
        val macro = config.rows.first().last()
        assertNull(macro.send)
        assertEquals("prev_workspace", herdrActions.getValue(macro.action!!).id)
        assertEquals("tab.prev", config.bindings[prefixBinding("k")])
        assertEquals("space.next", config.bindings[prefixBinding("X")])
        assertEquals("\u0060k", prefixSequence(config.rows.last().first().send!!, config.prefix))
        assertEquals(config, KeyboardLayout.parse(config.configJson()))
    }

    @Test fun paletteSearchMatchesLabelsAndCommandNames() {
        assertEquals("space.prev", defaultBindings[prefixBinding("k")])
        assertEquals("tab.next", defaultBindings[prefixBinding(" ")])
        assertEquals("agent.next", defaultBindings[prefixBinding("\r")])
        assertEquals(listOf("space.prev"), matchingActions("WORK prev", defaultBindings, null))
        assertEquals(listOf("tab.select:3"), matchingActions("tab.select:3", emptyMap(), null))
        assertTrue(matchingActions("missing", defaultBindings, null).isEmpty())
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
        val layout = KeyboardLayout.parse("""[["prefix+k"],[{"label":"WK","action":"space.prev"}]]""", KeySize.Compact, "\u0002")
            .copy(bindings = mapOf("prefix+z" to "tab.new"))
        val snippet = Snippet(title = "Status", command = "git status\r\n")
        assertEquals("git status\r", snippet.payload())
        assertEquals("ls", snippet.copy(command = "ls", sendEnter = false).payload())
        val library = Library(keyboard = layout, snippets = listOf(snippet))
        val store = Hosts(RuntimeEnvironment.getApplication())
        store.save(library)
        assertEquals(library, store.load())
    }
}
