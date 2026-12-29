package com.chmouel.chouterm

internal enum class KeyboardResize {
    Off, Auto, Always;

    fun gridHeight(visible: Int, overlap: Int, alternate: Boolean): Int =
        if (this == Always || this == Auto && alternate) visible else visible + overlap
}

// The grid can extend below the keyboard. Drawing and hit testing share this translation.
internal class KeyboardViewport(private val lastTextRow: () -> Int = { -1 }) {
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
        val lastRow = (visible + overflow) / cellHeight - 1
        // Keep the bottom steady near the prompt, including longer footers when they fit.
        val end = if (lastRow - cursor in 0..2) lastRow else lastTextRow()
        val anchor = if (end >= cursor && end - cursor < visible / cellHeight) end else cursor
        topInset = (visible - (anchor + 1) * cellHeight).coerceIn(-overflow, 0)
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
