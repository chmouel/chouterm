package com.chmouel.chouterm

import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w390dp-h740dp-mdpi", shadows = [TestSession::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActionWheelTest {
    @Test fun everySlotIsReachableForSixThroughTwelveActions() {
        val bounds = WheelBounds(Offset(200f, 200f), 150f)
        for (count in 6..12) {
            for (index in 0 until count) {
                val angle = index * 2 * kotlin.math.PI / count
                val point = bounds.center + Offset(
                    (kotlin.math.sin(angle) * 100).toFloat(),
                    (-kotlin.math.cos(angle) * 100).toFloat())
                assertEquals(index, bounds.slot(point, count))
            }
            assertNull(bounds.slot(bounds.center, count))
            assertNull(bounds.slot(Offset(200f, 400f), count))
        }
    }

    @Test fun tracksWidthClampsAtEdgesAndLeavesRoomForThePrompt() {
        val edge = Offset(0f, 900f)
        val tablet = wheelBounds(1200, 1600, 2f, edge, null, 40)!!
        assertEquals(440f, tablet.radius)
        val large = wheelBounds(800, 1200, 2f, edge, 1000, 40)!!
        assertEquals(384f, large.radius)
        assertEquals(Offset(400f, 600f), large.center)
        val compact = wheelBounds(800, 608, 2f, edge, 560, 40)!!
        assertEquals(288f, compact.radius)
        assertEquals(Offset(304f, 304f), compact.center)
        assertNull(wheelBounds(607, 900, 2f, edge, null, 40))
        assertNull(wheelBounds(800, 607, 2f, edge, null, 40))
    }

    @Test fun twoFingerTapDefaultsToKeyboardAndDoubleTapKeepsTheWheel() {
        assertEquals(GestureAction.Keyboard, defaultGestures[TerminalGesture.TwoTap])
        assertEquals("keyboard", TerminalGesture.TwoTap.default.command(true))
        assertEquals("wheel", TerminalGesture.DoubleTap.default.command(true))
    }

    private val main = shadowOf(Looper.getMainLooper())
    private fun idle(ms: Long = 80) = main.idleFor(Duration.ofMillis(ms))
    private val actions = mutableListOf<WheelAction>()
    private val edits = mutableListOf<Int>()
    private val navigation = mutableListOf<String>()
    private val wheelGestures = defaultGestures + (TerminalGesture.TwoTap to GestureAction.Wheel)

    private val keys = mutableListOf<KeyAction>()

    private fun terminal(test: (TerminalView, ComponentActivity) -> Unit) {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)
            val session = TerminalSession(Profile("Test", "test", 22, "user", 0))
            session.state.value = ShellState.Active
            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, navigation::add)
            view.bind(0, false, wheelGestures)
            activity.setContent {
                Column(Modifier.fillMaxSize().padding(top = 40.dp)) {
                    AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                    TerminalKeyboard(KeyboardLayout.default, emptyList(), view, hostColors[0], false, keys::add)
                }
                view.wheel?.let { request ->
                    // Pinned 6-slot layout: slot angles are position-sensitive.
                    val wheel = listOf(WheelAction.NewTab, WheelAction.Workspaces, WheelAction(WheelBuiltin.GitChanges),
                        WheelAction.CopyOutput, WheelAction.Upload, WheelAction.Hosts)
                    ActionWheel(view, request, wheel, hostColors[0], { it != WheelAction.Upload },
                        { edits.add(it) }, { actions.add(it) })
                }
            }
            idle()
            test(view, activity)
        }
    }

    @Test fun rapidShortcutTapsSendBothKeysImmediately() = terminal { view, activity ->
        val origin = IntArray(2).also(view::getLocationInWindow)
        repeat(2) { index ->
            val down = SystemClock.uptimeMillis()
            for (type in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), type,
                    origin[0] + 60f, origin[1] + view.height + 20f, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                activity.dispatchTouchEvent(event)
                event.recycle()
                idle(30)
            }
            assertEquals(List(index + 1) { KeyAction.Control("esc") }, keys)
            assertNull(view.wheel)
        }
    }

    private fun tap(view: TerminalView, dx: Float = 0f, dx2: Float = dx, afterLift: Float = 0f,
        duration: Long = 80, beforeUp: () -> Unit = {}) {
        val down = SystemClock.uptimeMillis()
        fun touch(type: Int, elapsed: Long, x: Float, second: Float? = null) {
            val xs = listOfNotNull(x, second)
            val event = MotionEvent.obtain(down, down + elapsed, type, xs.size,
                Array(xs.size) { MotionEvent.PointerProperties().apply { id = it } },
                Array(xs.size) { MotionEvent.PointerCoords().apply { this.x = xs[it]; y = 220f } },
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            view.onTouchEvent(event)
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, 0, 140f)
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 10, 140f, 250f)
        touch(MotionEvent.ACTION_MOVE, 25, 140f + dx, 250f + dx2)
        touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 50, 140f, 250f)
        assertNull(view.wheel)
        beforeUp()
        touch(MotionEvent.ACTION_UP, duration, 140f + afterLift)
        idle()
    }

    @Test fun opensOnLastLiftOnlyForAQuickStationaryPair() = terminal { view, _ ->
        tap(view, dx = 32f)
        tap(view, dx = -24f, dx2 = 24f)
        tap(view, afterLift = 28f)
        tap(view, duration = 450)
        tap(view) { view.bind(0, true, defaultGestures) }
        view.bind(0, false, defaultGestures + (TerminalGesture.TwoTap to GestureAction.Off))
        tap(view)
        assertNull(view.wheel)
        view.bind(0, false, defaultGestures + (TerminalGesture.TwoTap to GestureAction.Host))
        tap(view)
        assertEquals(listOf("next_host"), navigation)
        view.bind(0, false, wheelGestures)
        tap(view)
        assertEquals(Offset(195f, 220f), view.wheel!!.bounds.center)
        view.bind(1, false, defaultGestures)
        assertNull(view.wheel)
    }

    @Test fun backDismissesBeforeTheKeyboardAndIgnoresDisconnectedTargets() = terminal { view, _ ->
        val back = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)
        tap(view)
        assertTrue(view.onKeyPreIme(back.keyCode, back))
        assertNull(view.wheel)
        tap(view)
        view.wheel!!.target.session.state.value = ShellState.Ended("Disconnected")
        assertFalse(view.onKeyPreIme(back.keyCode, back))
        assertTrue(actions.isEmpty())
    }

    @Test fun tapSlideCancelAndReassignNeverPassThroughToTheTerminal() = terminal { view, activity ->
        val origin = IntArray(2).also(view::getLocationInWindow)
        val center = 220
        fun touch(type: Int, x: Int, y: Int) {
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, type, origin[0] + x.toFloat(), origin[1] + center + y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.dispatchTouchEvent(event)
            event.recycle()
            idle()
        }
        fun press(x: Int, y: Int) {
            tap(view)
            assertNotNull(view.wheel)
            touch(MotionEvent.ACTION_DOWN, x, y)
            touch(MotionEvent.ACTION_UP, x, y)
            assertNull(view.wheel)
        }
        press(195, 0)
        press(5, -215)
        press(85, 60)
        tap(view)
        touch(MotionEvent.ACTION_DOWN, 195, 0)
        touch(MotionEvent.ACTION_MOVE, 195, 110)
        touch(MotionEvent.ACTION_UP, 195, 0)
        assertTrue(actions.isEmpty())
        press(305, 60)
        tap(view)
        touch(MotionEvent.ACTION_DOWN, 195, 0)
        touch(MotionEvent.ACTION_MOVE, 195, 110)
        touch(MotionEvent.ACTION_UP, 195, 110)
        tap(view)
        touch(MotionEvent.ACTION_DOWN, 195, -120)
        idle(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 200)
        assertEquals(listOf(0), edits)
        touch(MotionEvent.ACTION_UP, 195, -120)
        assertEquals(listOf(WheelAction(WheelBuiltin.GitChanges), WheelAction.CopyOutput), actions)
        assertTrue(navigation.isEmpty())
    }
}
