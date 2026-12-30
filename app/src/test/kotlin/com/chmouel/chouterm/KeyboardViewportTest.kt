package com.chmouel.chouterm

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardViewportTest {
    @Test fun rexFitsTheActualPtyWithoutChangingTheRequestedSize() {
        val phone = Grid(60, 40, 16, 32)
        assertEquals(Grid(120, 45, 8, 16), phone.fit(120, 45))
        assertEquals(Grid(40, 80, 8, 16), phone.fit(40, 80))
        assertEquals(Grid(40, 24, 16, 32), phone.fit(40, 24))
        assertEquals(phone, phone.fit(60, 40))
    }

    @Test fun autoKeepsTheShellGridStableThroughoutKeyboardAnimation() {
        val mode = Appearance().keyboardResize
        assertEquals(KeyboardResize.Auto, mode)
        for (overlap in listOf(0, 76, 254, 400, 163, 0)) {
            val visible = 1000 - overlap
            assertEquals(1000, mode.gridHeight(visible, overlap, alternate = false))
            assertEquals(visible, mode.gridHeight(visible, overlap, alternate = true))
            for (alternate in listOf(false, true)) {
                assertEquals(1000, KeyboardResize.Off.gridHeight(visible, overlap, alternate))
                assertEquals(visible, KeyboardResize.Always.gridHeight(visible, overlap, alternate))
            }
        }
        assertEquals(500, mode.gridHeight(300, 200, alternate = false))
    }

    @Test fun cursorStaysVisibleAndTouchesMapBackToItsRow() {
        val view = KeyboardViewport()
        view.layout(606, 30, 20, 29)
        assertEquals(3, view.topInset)
        view.layout(311, 30, 20, 29)
        assertEquals(-289, view.topInset)
        assertEquals(29, (310 - view.topInset) / 20)
        view.follow(27)
        assertEquals(-289, view.topInset)
        assertEquals(0, view.pan(5))
        view.follow(2)
        assertEquals(0, view.topInset)
        view.follow(19)
        assertEquals(-89, view.topInset)
        view.follow(-1)
        assertEquals(-89, view.topInset)
        view.layout(606, 30, 20, 19)
        assertEquals(3, view.topInset)
    }

    @Test fun keyboardKeepsTextBelowTheCursorVisibleWithoutScrollingThroughBlankRows() {
        var lastText = 29
        val view = KeyboardViewport { lastText }
        for (height in listOf(600, 546, 415, 311)) {
            view.layout(height, 30, 20, cursor = 25)
            assertEquals(height, view.topInset + 30 * 20)
        }
        lastText = 28
        view.follow(25)
        assertEquals(311, view.topInset + 29 * 20)
        lastText = 24
        view.follow(25)
        assertEquals(311, view.topInset + 26 * 20)
        lastText = 29
        view.follow(25)
        assertEquals(311, view.topInset + 30 * 20)
        view.pan(-40)
        view.follow(25)
        assertEquals(-249, view.topInset)
        view.follow(25, resume = true)
        assertEquals(-289, view.topInset)
    }

    @Test fun cursorTakesPriorityWhenTheLastLineIsTooFarBelowIt() {
        val view = KeyboardViewport { 29 }
        view.layout(99, 30, 20, cursor = 25)
        assertEquals(99, view.topInset + 26 * 20)
        view.layout(100, 30, 20, cursor = 25)
        assertEquals(0, view.topInset + 25 * 20)
        assertEquals(100, view.topInset + 30 * 20)
    }

    @Test fun swipesRevealCoveredRowsBeforeSendingWheelEventsAndTypingResumesTracking() {
        val view = KeyboardViewport()
        view.layout(315, 30, 20, 29)
        val drag = TerminalScroll(1, 20, view::pan)
        assertEquals(0, drag.lines(-112f))
        view.follow(29)
        assertEquals(-173, view.topInset)
        assertEquals(-1, drag.lines(-193f))
        assertEquals(0, view.topInset)
        assertEquals(1, drag.lines(305f))
        assertEquals(-285, view.topInset)
        view.pan(-200)
        view.follow(29, resume = true)
        assertEquals(-285, view.topInset)
        view.layout(315, 15, 20, 14)
        assertEquals(7, view.topInset)
        assertEquals(0, view.pan(-20))
    }
}
