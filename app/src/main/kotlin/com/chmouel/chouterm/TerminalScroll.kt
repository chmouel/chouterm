package com.chmouel.chouterm

import android.content.Context
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

internal class TerminalScroll(
    val channel: Long,
    private val cellHeight: Int,
    private val pan: (Int) -> Int = { 0 },
    private val speedPercent: Int = 100,
) {
    private var pixels = 0f
    private var glide: OverScroller? = null
    private var previousY = 0
    @Volatile var stopped = false
    @Volatile private var edge = 0
    private var direction = 0
    private var mouse: Boolean? = null
    val atEdge get() = edge != 0 && edge == direction
    val gliding get() = !stopped && !atEdge && glide?.isFinished == false

    fun lines(delta: Float): Int {
        pixels += delta * (speedPercent / 100f)
        pixels -= pan(pixels.toInt())
        val count = (pixels / cellHeight).toInt()
        pixels -= count * cellHeight
        return count
    }

    fun fling(context: Context, height: Int, vx: Float, vy: Float): Boolean {
        val speed = abs(vy)
        if (stopped || speed < 250 * context.resources.displayMetrics.density || speed <= abs(vx)) return false
        val limit = minOf(height * 3, cellHeight * 96)
        direction = -vy.sign.toInt()
        glide = OverScroller(context).apply {
            fling(0, 0, 0, -vy.roundToInt(), 0, 0, -limit, limit)
        }
        return true
    }

    fun nextLines(): Int {
        val scroller = glide ?: return 0
        if (!gliding || !scroller.computeScrollOffset()) return 0
        val delta = scroller.currY - previousY
        previousY = scroller.currY
        // A late frame shouldn't dump a backlog of wheel events into a remote TUI.
        return lines(delta.toFloat()).coerceIn(-4, 4)
    }

    fun scrolled(lines: Int, more: Boolean) {
        edge = if (more) 0 else lines.sign
    }

    // Called on the terminal worker. Never turn a local drag into remote wheel input.
    fun accepts(remote: Boolean): Boolean {
        if (mouse == null) mouse = remote
        if (mouse != remote) stopped = true
        return !stopped
    }
}
