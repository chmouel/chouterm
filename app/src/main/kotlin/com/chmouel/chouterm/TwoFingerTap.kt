package com.chmouel.chouterm

import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.ui.geometry.Offset

// Track both contacts through the last lift. Returning to the start after a drag isn't a tap.
internal class TwoFingerTap(down: MotionEvent, val target: InputTarget, private val slop: Int) {
    private val start = down.eventTime
    private val firstId = down.getPointerId(0)
    private val first = Offset(down.x, down.y)
    private var secondId = -1
    private var second = Offset.Zero
    val center get() = (first + second) / 2f
    val paired get() = secondId != -1

    fun track(event: MotionEvent): Boolean {
        if (event.eventTime - start > ViewConfiguration.getDoubleTapTimeout()) return false
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            if (paired || event.pointerCount != 2) return false
            secondId = event.getPointerId(event.actionIndex)
            second = Offset(event.getX(event.actionIndex), event.getY(event.actionIndex))
        }
        for (i in 0 until event.pointerCount) {
            val origin = when (event.getPointerId(i)) {
                firstId -> first
                secondId -> second
                else -> return false
            }
            for (h in 0 until event.historySize) {
                val point = Offset(event.getHistoricalX(i, h), event.getHistoricalY(i, h))
                if ((point - origin).getDistance() > slop) return false
            }
            if ((Offset(event.getX(i), event.getY(i)) - origin).getDistance() > slop) return false
        }
        return true
    }
}
