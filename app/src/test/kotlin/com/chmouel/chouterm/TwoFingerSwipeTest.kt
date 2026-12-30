package com.chmouel.chouterm

import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class TwoFingerSwipeTest {
    private fun event(x1: Float, x2: Float, dy: Float = 0f, reversed: Boolean = false, dy2: Float = dy): MotionEvent {
        val ids = if (reversed) listOf(7, 3) else listOf(3, 7)
        return MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE, 2,
            ids.map { MotionEvent.PointerProperties().apply { id = it } }.toTypedArray(),
            ids.map { MotionEvent.PointerCoords().apply {
                x = if (it == 3) x1 else x2
                y = if (it == 3) 150f + dy else 190f + dy2
            } }.toTypedArray(), 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    @Test fun followsFingerIdsAndUsesTheFinalDirection() {
        val swipe = TwoFingerSwipe(event(200f, 400f), 2f)
        swipe.track(event(165f, 370f))
        assertTrue(swipe.swiping)
        assertNull(swipe.action)
        swipe.track(event(60f, 275f, 16f, reversed = true))
        assertEquals("next_workspace", swipe.action)
        swipe.track(event(195f, 390f))
        assertNull(swipe.action)
        swipe.track(event(326f, 540f))
        assertEquals("prev_workspace", swipe.action)
        swipe.track(MotionEvent.obtain(0, 20, MotionEvent.ACTION_MOVE, 0f, 0f, 0))
        assertNull(swipe.action)
    }

    @Test fun verticalSwipesChangeHostsOnlyAfterBothFingersTravelTogether() {
        val swipe = TwoFingerSwipe(event(200f, 400f), 2f)
        swipe.track(event(198f, 403f, -38f))
        assertTrue(swipe.swiping)
        assertNull(swipe.action)
        swipe.track(event(210f, 417f, -140f, reversed = true, dy2 = -122f))
        assertEquals("next_host", swipe.action)
        swipe.track(event(200f, 400f, -12f))
        assertNull(swipe.action)
        swipe.track(event(190f, 398f, 120f))
        assertEquals("prev_host", swipe.action)
    }

    @Test fun remappedSwipesCycleAgentsInBothDirectionsAndCanBeDisabled() {
        val bindings = defaultGestures + (TerminalGesture.TwoHorizontal to GestureAction.Off) +
            (TerminalGesture.TwoVertical to GestureAction.Agent)
        val swipe = TwoFingerSwipe(event(200f, 400f), 1f, bindings)
        swipe.track(event(200f, 400f, -80f))
        assertEquals("next_agent", swipe.action)
        swipe.track(event(200f, 400f, 80f))
        assertEquals("prev_agent", swipe.action)
        swipe.track(event(100f, 300f))
        assertNull(swipe.action)
        assertTrue(swipe.swiping)
    }

    @Test fun pinchesSingleFingerDragsAndDiagonalsDoNotNavigate() {
        val swipe = TwoFingerSwipe(event(200f, 400f), 1f)
        for (move in listOf(event(280f, 330f), event(80f, 520f), event(200f, 550f),
            event(200f, 400f, -90f, dy2 = 90f), event(200f, 400f, 120f, dy2 = 0f), event(280f, 480f, 90f))) {
            swipe.track(move)
            assertFalse(swipe.swiping)
            assertNull(swipe.action)
        }
    }

    private fun threeEvent(x1: Float, x2: Float, x3: Float, dy: Float = 0f, reversed: Boolean = false): MotionEvent {
        val ids = if (reversed) listOf(9, 7, 3) else listOf(3, 7, 9)
        return MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE, 3,
            ids.map { MotionEvent.PointerProperties().apply { id = it } }.toTypedArray(),
            ids.map { MotionEvent.PointerCoords().apply {
                x = when (it) { 3 -> x1; 7 -> x2; else -> x3 }
                y = when (it) { 3 -> 150f + dy; 7 -> 190f + dy; else -> 230f + dy }
            } }.toTypedArray(), 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    @Test fun threeFingerHorizontalSwipesSwitchAgentsByDefault() {
        val swipe = ThreeFingerSwipe(threeEvent(200f, 300f, 400f), 2f)
        swipe.track(threeEvent(160f, 260f, 360f))
        assertNull(swipe.action)
        swipe.track(threeEvent(60f, 165f, 265f, 12f, reversed = true))
        assertEquals("next_agent", swipe.action)
        swipe.track(threeEvent(330f, 435f, 535f))
        assertEquals("prev_agent", swipe.action)
        swipe.track(threeEvent(200f, 300f, 400f, -150f))
        assertNull(swipe.action)
    }
}
