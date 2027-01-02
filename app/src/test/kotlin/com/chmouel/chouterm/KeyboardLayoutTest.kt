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
    @Test fun whipitLayoutRoundTripsWithoutRearrangingNavigation() {
        val layout = KeyboardLayout.default
        assertEquals(layout, KeyboardLayout.parse(layout.json()))
        val columns = layout.columns()
        assertEquals(14, columns.size)
        assertEquals("dictate", columns[6].first?.control)
        assertEquals("dictate", KeyboardLayout.sshDefault.columns()[6].first?.control)
        assertEquals("arrow_up", columns[8].first?.control)
        assertEquals("arrow_down", columns[8].second?.control)
        assertEquals(KeyAction.Literal("\u0003"), columns[10].second?.action)
        assertEquals("\u0060", symbols["sym_backtick"])
        val mixed = KeyboardLayout.parse("""[["esc","arrow_up","tab","end"],["snippets"]]""")
        assertEquals(listOf("esc", "arrow_up", "tab", "end"), mixed.columns().map { it.first?.control })
    }

    @Test fun allActionsAndAppearancesRoundTrip() {
        val layout = KeyboardLayout.parse("""[
            [{"key":"esc","label":"戻る 🌍"},{"action":"tab.new","icon":"star"},{"text":"prefix+x"}],
            [{"snippet":"id"},{"shortcut":["ctrl+x","ctrl+f","shift+alt+arrow_up"]},"prev_workspace"]
        ]""")
        assertEquals("戻る 🌍", layout.rows.first()[0].label)
        assertEquals("star", layout.rows.first()[1].icon)
        assertEquals(KeyAction.Literal("prefix+x"), layout.rows.first()[2].action)
        assertEquals(KeyAction.LinkedSnippet("id"), layout.rows.last()[0].action)
        assertEquals(KeyAction.Shortcut(listOf(KeyStep("x", 2), KeyStep("f", 2), KeyStep("arrow_up", 5))),
            layout.rows.last()[1].action)
        assertEquals(KeyAction.Herdr("space.prev"), layout.rows.last()[2].action)
        assertEquals(layout, KeyboardLayout.parse(layout.configJson()))
        for (command in herdrActions.keys) {
            val key = ToolbarKey(KeyAction.Herdr(command))
            assertEquals(key, KeyboardLayout.parse("""[["${key.json()}"],[]]""").rows[0].single())
        }
        for (icon in keyboardIcons) assertNotNull(icon, keyIcon(icon))
    }

    @Test fun longImportedPrefixMacroSurvivesAppearanceChanges() {
        val sequence = "prefix+" + "a".repeat(90)
        val layout = KeyboardLayout.parse("""[[{"send":"$sequence","label":"custom"}],[]]""")
        for (icon in listOf(null, "play")) {
            val changed = layout.changeRows { it[0][0] = it[0][0].copy(label = null, icon = icon) }
            assertEquals(changed, KeyboardLayout.parse(changed.configJson()))
        }
    }

    @Test fun invalidInputIsRejected() {
        for (invalid in listOf("[]", "[[],[],[]]", """[["nope"],[]]""", """[[{"label":"x"}],[]]""",
            """[[{"label":"x","send":"hello","action":"space.next"}],[]]""",
            """[[{"label":"x","action":"machine.exec"}],[]]""",
            """[[{"icon":"unknown","key":"esc"}],[]]""", """[[{"shortcut":[]}],[]]""",
            """[[{"shortcut":["ctrl+paste"]}],[]]""", """[[{"snippet":"","icon":"star"}],[]]""",
            """[[{"shortcut":["ctrl+ctrl+x"]}],[]]""", """[[{"key":"esc","key":"tab"}],[]]""",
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
        assertEquals("WK", macro.label)
        assertEquals("prev_workspace", (macro.action as KeyAction.Herdr).entry.id)
        assertEquals("tab.prev", config.bindings[prefixBinding("k")])
        assertEquals("space.next", config.bindings[prefixBinding("X")])
        assertEquals("\u0060k", prefixSequence(config.rows.last().first().control!!, config.prefix))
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
        val key = KeyboardLayout.default.rows.last().single { it.control == "prefix" }
        assertEquals("prefix", key.action.suggestedIcon())
        assertEquals("\u0002", prefixBytes(KeyboardLayout.default.prefix))
        val custom = KeyboardLayout.parse("""{"prefix":"`","rows":[["prefix"],["sym_backtick"]]}""")
        assertEquals(key, custom.rows.first().single())
        assertEquals("`", prefixBytes(custom.prefix))
        assertEquals("`", custom.rows.last().single().suggestedLabel(emptyList()))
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

    @Test fun microphoneIsSearchableAndCanBeSavedAsACustomKey() {
        val action = KeyAction.Control("dictate")
        for (query in listOf("mic", "voice", "dictate")) {
            assertTrue(action in actionChoices(query, emptyMap(), emptyList()).getValue("Terminal"))
        }
        val layout = KeyboardLayout.parse("""[["dictate"],[]]""")
        assertEquals(action, layout.rows.first().single().action)
        assertEquals(layout, KeyboardLayout.parse(layout.configJson()))
    }

    @Test fun gitChangesCanBeSavedAsALocalKeyAndWheelAction() {
        val action = actionChoices("Git Changes", emptyMap(), emptyList()).getValue("Terminal").single()
        assertEquals(KeyAction.Control("git_changes"), action)
        val layout = KeyboardLayout(listOf(listOf(ToolbarKey(action)), emptyList()))
        assertEquals(layout, KeyboardLayout.parse(layout.configJson()))
        val wheel = WheelAction(WheelBuiltin.GitChanges)
        assertEquals(wheel, parseWheelAction(wheelActionJson(wheel), WheelAction.NewTab))
        assertTrue(wheel.available(null, 1, false))
    }

    @Test fun agentsViewCanBeOpenedFromAKeyOrWheel() {
        val action = actionChoices("Open agents", emptyMap(), emptyList()).getValue("Agent").single() as KeyAction.Herdr
        assertEquals(KeyAction.Herdr("agent.list"), action)
        assertFalse(action.supportsSsh)
        val keyLayout = KeyboardLayout(listOf(listOf(ToolbarKey(action)), emptyList()))
        assertEquals(keyLayout, KeyboardLayout.parse(keyLayout.configJson()))

        val wheel = WheelAction.Agents
        assertEquals(wheel, parseWheelAction(wheelActionJson(wheel), WheelAction.NewTab))
        assertFalse(wheel.available(null, 1, false))
        assertTrue(wheel.available(CoreLayout("", 1, emptyList(), null, 0, null), 1, false))
    }

    @Test fun spacersAlignKeysAcrossRowsAndStayOutOfOtherPickers() {
        val layout = KeyboardLayout.parse("""[["esc","spacer","arrow_up"],["tab","arrow_left","arrow_down"]]""")
        assertEquals(layout, KeyboardLayout.parse(layout.configJson()))
        assertEquals("spacer", layout.columns()[1].first?.control)
        assertEquals("arrow_left", layout.columns()[1].second?.control)
        assertEquals("arrow_up" to "arrow_down", layout.columns()[2].let { it.first?.control to it.second?.control })
        val spacer = KeyAction.Control("spacer")
        assertFalse(spacer in actionChoices("spacer", emptyMap(), emptyList()).values.flatten())
        assertEquals(listOf(spacer), actionChoices("spacer", emptyMap(), emptyList(), spacer = true).getValue("Layout"))
    }

    @Test fun savedStockKeyboardGetsTheMicWithoutChangingEditedLayouts() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        store.save(Library(keyboard = KeyboardLayout.defaultWithoutMic))
        assertEquals(KeyboardLayout.default, store.load().keyboard)
        val edited = KeyboardLayout.defaultWithoutMic.copy(size = KeySize.Large)
        store.save(Library(keyboard = edited))
        assertEquals(edited, store.load().keyboard)
    }

    @Test fun snippetsAndKeyboardPersist() = runBlocking {
        val layout = KeyboardLayout.parse("""[["prefix+k",{"snippet":"id"},{"key":"esc","icon":"star"}],[{"label":"WK","action":"space.prev"},{"shortcut":["ctrl+x","ctrl+f"]}]]""", KeySize.Compact, "\u0002")
            .copy(bindings = mapOf("prefix+z" to "tab.new"))
        val snippet = Snippet(title = "Status", command = "git status\r\n")
        assertEquals("git status\r", snippet.payload())
        assertEquals("ls", snippet.copy(command = "ls", sendEnter = false).payload())
        assertEquals(layout, KeyboardLayout.parse(layout.configJson()))
        val library = Library(keyboard = layout, snippets = listOf(snippet))
        val store = Hosts(RuntimeEnvironment.getApplication())
        assertEquals(KeyboardBar.Custom, library.primaryKeyboard)
        assertTrue(library.secondaryEnabled)
        for (primary in KeyboardBar.entries) for (enabled in listOf(false, true)) {
            val settings = library.copy(primaryKeyboard = primary, secondaryEnabled = enabled)
            store.save(settings)
            assertEquals(settings, store.load())
        }
    }
}
