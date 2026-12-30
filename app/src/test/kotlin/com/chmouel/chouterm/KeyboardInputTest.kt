package com.chmouel.chouterm

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class KeyboardInputTest {
    @Test fun shortcutEncodesEveryStepInOrderOrDropsTheWholeBatch() {
        val shortcut = KeyAction.Shortcut(listOf(KeyStep("x", 2), KeyStep("f", 2), KeyStep("arrow_up", 4)))
        val events = mutableListOf<String>()
        val batch = shortcut.encode { code, mods, text, base ->
            events.add("$code/$mods/${text.decodeToString()}/$base")
            if (code == 78) byteArrayOf(27, 91, 65) else byteArrayOf((base and 31).toByte())
        }
        assertEquals(listOf("43/2/x/120", "25/2/f/102", "78/4//0"), events)
        assertArrayEquals(byteArrayOf(24, 6, 27, 91, 65), batch)
        assertTrue(shortcut.encode { code, _, _, _ -> if (code == 25) byteArrayOf() else byteArrayOf(1) }.isEmpty())
    }

    @Test fun everyPickerKeyHasAnEncoding() {
        val shortcut = KeyAction.Shortcut(shortcutKeys.map { KeyStep(it, 1) })
        assertEquals(shortcutKeys.size, shortcut.encode { code, _, _, _ ->
            assertTrue(code > 0)
            byteArrayOf(1)
        }.size)
    }

    @Test fun snippetFollowsIdThroughEditsAndDeletion() {
        val item = Snippet(title = "Status", command = "ls")
        val link = KeyAction.LinkedSnippet(item.id)
        assertEquals("ls\r", link.resolve(listOf(item))?.payload())
        val edited = item.copy(title = "List", command = "ls -l", sendEnter = false)
        assertEquals("ls -l", link.resolve(listOf(edited))?.payload())
        assertEquals("List", ToolbarKey(link).suggestedLabel(listOf(edited)))
        val replacement = listOf(Snippet(title = "Status", command = "other"))
        assertNull(link.resolve(replacement))
        assertTrue(ToolbarKey(link, icon = "star").missing(replacement))
    }

    @Test fun sshKeepsTabCommandsAndPicker() {
        assertEquals(setOf("tab.new", "tab.prev", "tab.next", "mod.open:picker"),
            herdrActions.keys.filter { KeyAction.Herdr(it).supportsSsh }.toSet())
    }

    @Test fun staleTargetsCannotSendAfterSwitchOrDisconnect() {
        val host = Profile("Test", "demo", 22, "user", 0, backend = Backend.Herdr)
        val session = TerminalSession(host)
        val pane = CoreLayout("demo", 1, emptyList(), CoreFocus("demo", "tab", "pane", "shell", 1), 7, null)
        session.layout.value = pane
        session.state.value = ShellState.Active
        val target = session.inputTarget()
        assertTrue(target.current())
        session.layout.value = pane.copy(channel = 8)
        assertFalse(target.current())
        session.invalidateInput()
        session.layout.value = pane
        assertFalse(target.current())
        val next = session.inputTarget()
        session.state.value = ShellState.Ended("Disconnected")
        assertFalse(next.current())
        session.shortcut(next, KeyAction.Shortcut(listOf(KeyStep("x", 2))))
        val ssh = TerminalSession(host.copy(backend = Backend.SSH))
        ssh.state.value = ShellState.Active
        val shell = ssh.inputTarget()
        assertTrue(shell.current())
        ssh.state.value = ShellState.Ended("Disconnected")
        assertFalse(shell.current())
    }
}
