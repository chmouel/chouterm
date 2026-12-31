package com.chmouel.chouterm

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w390dp-h740dp-mdpi",
    shadows = [HintsTestSession::class, HintsTestNative::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PasteboardInputTest {
    @Test fun pasteUsesExactTextAndConfirmationCannotRetargetOrReplay() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)
            val session = TerminalSession(Profile("Demo", "example.test", 22, "demo", 0))
            session.state.value = ShellState.Active
            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContentView(view)
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(200))
            val transport = Shadow.extract<HintsTestSession>(session)
            transport.emitLines(listOf("demo" to false))
            main.idleFor(Duration.ofMillis(100))
            val actions = TerminalActions(view, session)
            ReflectionHelpers.setField(view, "selection", TerminalSelection(view, session, actions, transport.grid, 0))
            view.openPasteboard()
            assertNull(view.selection)
            val target = requireNotNull(view.pasteboardTarget)
            assertEquals(session.inputTarget(), target)
            view.pasteFromPasteboard(target, "from history") { fail("Single-line paste must not prompt") }
            assertEquals("from history", transport.pasted.single().second)
            assertEquals(target, transport.pasted.single().first)
            assertNull(view.pasteboardTarget)
            transport.pasted.clear()
            actions.paste(session.inputTarget(), "  echo hello  ", { fail("Single-line paste must not prompt") })
            assertEquals("  echo hello  ", transport.pasted.single().second)
            var confirm: (() -> Unit)? = null
            val text = "first\r\n\tsecond\n"
            actions.paste(session.inputTarget(), text, { confirm = it })
            assertNotNull(confirm)
            assertEquals(1, transport.pasted.size)
            confirm!!()
            assertEquals(text, transport.pasted.last().second)

            actions.paste(session.inputTarget(), "stale\n", { confirm = it })
            session.invalidateInput()
            confirm!!()
            assertEquals(2, transport.pasted.size)
            actions.paste(session.inputTarget(), "disconnect\n", { confirm = it })
            session.state.value = ShellState.Ended("Disconnected")
            confirm!!()
            session.invalidateInput()
            session.state.value = ShellState.Active
            confirm!!()
            assertEquals(2, transport.pasted.size)

            val strict = TerminalView(activity, session, Appearance(systemFont = true, confirmAll = true), { 0 }, {}, {})
            activity.setContentView(strict)
            main.idleFor(Duration.ofMillis(200))
            confirm = null
            strict.pasteFromPasteboard(session.inputTarget(), "single line") { confirm = it }
            assertNotNull(confirm)
            assertEquals(2, transport.pasted.size)
            session.invalidateInput()
            confirm!!()
            assertEquals(2, transport.pasted.size)

            confirm = null
            ShadowToast.reset()
            actions.paste(session.inputTarget(), "é".repeat(TerminalActions.MAX_BYTES / 2 + 1), { confirm = it })
            assertNull(confirm)
            assertEquals("Paste too large", ShadowToast.getTextOfLatestToast())
            assertEquals(2, transport.pasted.size)
        }
    }
}
