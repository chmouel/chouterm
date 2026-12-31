package com.chmouel.chouterm

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class TerminalScrollTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test fun sensitivityScalesFractionalDragsInBothDirections() {
        val slow = TerminalScroll(1, 20, speedPercent = 50)
        assertEquals(0, slow.lines(20f))
        assertEquals(1, slow.lines(20f))
        val fast = TerminalScroll(1, 20, speedPercent = 250)
        assertEquals(-2, fast.lines(-20f))
        assertEquals(-3, fast.lines(-20f))
    }

    @Test fun slowDragsKeepFractionalLinesAndDoNotCoast() {
        val scroll = TerminalScroll(1, 20)
        assertEquals(0, scroll.lines(15f))
        assertEquals(1, scroll.lines(7f))
        assertEquals(0, scroll.lines(-20f))
        assertEquals(-1, scroll.lines(-2f))
        assertFalse(scroll.fling(context, 500, 0f, 50f))
        assertFalse(scroll.fling(context, 500, 3000f, 1400f))
    }

    @Test fun flicksCoastInTheDragDirectionWithBoundedWheelEvents() {
        for (direction in listOf(1, -1)) {
            val scroll = TerminalScroll(1, 20)
            assertTrue(scroll.fling(context, 500, 0f, direction * 5000f))
            var total = 0
            repeat(180) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(16))
                val distance = -direction * scroll.nextLines()
                assertTrue(distance in 0..4)
                total += distance
            }
            assertTrue(total in 10..75)
            assertFalse(scroll.gliding)
        }
    }

    @Test fun reachingAnEdgeOnlyBlocksMomentumTowardsThatEdge() {
        for (edge in listOf(-1, 1)) {
            val away = TerminalScroll(1, 20)
            away.scrolled(3 * edge, more = false)
            assertTrue(away.fling(context, 500, 0f, edge * 3000f))
            ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            assertTrue(away.nextLines() * edge < 0)
            away.scrolled(-edge, more = false)
            assertFalse(away.gliding)
            assertEquals(0, away.nextLines())

            val towards = TerminalScroll(1, 20)
            towards.scrolled(edge, more = false)
            towards.fling(context, 500, 0f, -edge * 3000f)
            assertFalse(towards.gliding)
        }
    }

    @Test fun cancellationAndMouseModeChangesStopFlicks() {
        for (remote in listOf(false, true)) {
            val scroll = TerminalScroll(1, 20)
            assertTrue(scroll.accepts(remote))
            assertTrue(scroll.fling(context, 500, 0f, 3000f))
            assertTrue(scroll.gliding)
            scroll.stopped = true
            ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            assertEquals(0, scroll.nextLines())
            assertFalse(scroll.gliding)

            val drag = TerminalScroll(1, 20)
            assertTrue(drag.accepts(remote))
            assertFalse(drag.accepts(!remote))
            assertFalse(drag.accepts(remote))
        }
    }
}
