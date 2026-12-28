package com.chmouel.chouterm

internal enum class KeyboardResize {
    Off, Auto, Always;

    fun gridHeight(visible: Int, overlap: Int, alternate: Boolean): Int =
        if (this == Always || this == Auto && alternate) visible else visible + overlap
}

// The grid can extend below the keyboard. Drawing and hit testing share this translation.
internal class KeyboardViewport {
    private var visible = 0
    private var cellHeight = 0
    private var overflow = 0
    private var manual = false
    var topInset = 0
        private set

    fun layout(height: Int, rows: Int, cell: Int, cursor: Int) {
        visible = height
        cellHeight = cell
        val spare = height - rows * cell
        overflow = (-spare).coerceAtLeast(0)
        if (overflow == 0) {
            manual = false
            topInset = spare / 2
        } else {
            topInset = topInset.coerceIn(-overflow, 0)
            follow(cursor)
        }
    }

    fun follow(cursor: Int, resume: Boolean = false) {
        if (resume) manual = false
        if (manual || overflow == 0 || cursor < 0) return
        val bottom = (cursor + 1) * cellHeight
        // Preserve the status lines below a prompt near the bottom of the grid.
        val trailing = visible + overflow - bottom
        topInset = if (trailing in 0..2 * cellHeight && trailing + cellHeight <= visible) {
            -overflow
        } else {
            (visible - bottom).coerceIn(-overflow, 0)
        }
    }

    // Consume only the covered part of the grid before scrolling history or sending wheel input.
    fun pan(delta: Int): Int {
        if (overflow == 0 || delta == 0) return 0
        val before = topInset
        topInset = (before - delta).coerceIn(-overflow, 0)
        if (topInset != before) manual = true
        return before - topInset
    }
}
