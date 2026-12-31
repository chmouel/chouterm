package com.chmouel.chouterm

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE, qualifiers = "w390dp-mdpi")
class HerdrToolbarTest {
    @Test fun verticalSwipesToggleEitherRowWithoutPressingKeysOrInterceptingPaging() {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        val alternate = mutableStateOf(false)
        val composing = mutableStateOf(false)
        val actions = mutableListOf<KeyAction>()
        val layout = KeyboardLayout.default
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setContent {
                val swipe = Modifier.padding(top = 220.dp).toolbarSwipe(alternate.value) { alternate.value = !alternate.value }
                if (alternate.value) {
                    HerdrKeyBar(0, 0, composing.value, Color.Green, { fail("Unexpected composer") }, { fail("Unexpected keyboard") },
                        { actions.add(it) }, swipe)
                } else Column(swipe) {
                    KeyboardGrid(layout, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) { _, key ->
                        KeyFace(key, layout.size, emptyList(), Color.Green, Modifier.fillMaxWidth().clickable { actions.add(key.action) })
                    }
                }
            }
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(200))
            val origin = IntArray(2)
            activity.findViewById<View>(android.R.id.content).getLocationInWindow(origin)
            origin[1] += 220
            fun gesture(x: Int, y: Int, dx: Int = 0, dy: Int = 0, cancel: Boolean = false, popup: View? = null,
                outside: View? = null) {
                val down = SystemClock.uptimeMillis()
                if (outside != null) {
                    val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
                    outside.dispatchTouchEvent(event)
                    event.recycle()
                }
                fun touch(type: Int, step: Int) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), type,
                        (if (popup == null) origin[0] else 0) + x + dx * step / 8f,
                        (if (popup == null) origin[1] else 0) + y + dy * step / 8f, 0)
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    if (popup == null) activity.dispatchTouchEvent(event) else popup.dispatchTouchEvent(event)
                    event.recycle()
                    main.idleFor(Duration.ofMillis(20))
                }
                touch(MotionEvent.ACTION_DOWN, 0)
                if (dx != 0 || dy != 0) for (i in 1..8) touch(MotionEvent.ACTION_MOVE, i)
                touch(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, 8)
                main.idleFor(Duration.ofMillis(700))
            }
            gesture(22, 16, dy = 50, cancel = true)
            gesture(22, 51, dy = -40)
            assertFalse(alternate.value)
            gesture(22, 51, dy = 48)
            assertTrue(alternate.value)
            assertTrue(actions.isEmpty())
            for (x in listOf(29, 62, 95, 127, 160, 196)) gesture(x, 26)
            assertEquals(listOf("esc", "shift", "ctrl", "alt", "tab").map { KeyAction.Control(it) } +
                KeyAction.Shortcut(listOf(KeyStep("tab", 1))), actions)
            actions.clear()
            gesture(232, 26)
            val pad = WindowInspector.getGlobalWindowViews().single { it !== activity.window.decorView }
            for (y in listOf(30, 75)) for (x in listOf(32, 85, 136)) gesture(x, y, popup = pad)
            assertEquals(listOf("home", "arrow_up", "end", "arrow_left", "arrow_down", "arrow_right")
                .map { KeyAction.Control(it) }, actions)
            gesture(232, 26, outside = pad)
            assertFalse(pad.isAttachedToWindow)
            assertEquals(listOf(activity.window.decorView), WindowInspector.getGlobalWindowViews())
            gesture(232, 26)
            assertEquals(2, WindowInspector.getGlobalWindowViews().size)
            gesture(232, 26)
            assertEquals(listOf(activity.window.decorView), WindowInspector.getGlobalWindowViews())
            gesture(274, 26)
            assertEquals(KeyAction.Control("enter"), actions.last())
            fun nextPage() {
                actions.clear()
                gesture(215, 25, dx = -183)
                for (x in listOf(33, 72, 111, 150, 189, 228)) gesture(x, 26)
            }
            nextPage()
            val shortcuts = listOf("c", "d", "z", "l").map { KeyAction.Shortcut(listOf(KeyStep(it, 2))) }
            assertEquals(shortcuts + listOf(KeyAction.Literal("|"), KeyAction.Literal("~")), actions)
            nextPage()
            assertEquals(listOf(KeyAction.Literal("/"), KeyAction.Literal("-"), KeyAction.Control("home"),
                KeyAction.Control("end"), KeyAction.Control("pgup"), KeyAction.Control("pgdn")), actions)
            actions.clear()
            gesture(363, 24)
            composing.value = true
            main.idleFor(Duration.ofMillis(100))
            gesture(363, 24)
            assertEquals(List(2) { KeyAction.Control("dictate") }, actions)
            actions.clear()
            gesture(355, 24, dy = 58)
            assertFalse(alternate.value)
            gesture(22, 16, dy = 50)
            assertTrue(alternate.value)
            assertTrue(actions.isEmpty())
        }
    }
}
