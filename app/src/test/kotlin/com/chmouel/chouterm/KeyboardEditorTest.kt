package com.chmouel.chouterm

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class KeyboardEditorTest {
    private val columns = listOf(0f, 42f, 84f, 126f).map { Rect(it, 0f, it + 40, 32f) }
    private val layout = KeyboardLayout(listOf(listOf("esc", "arrow_up", "tab", "arrow_up"), listOf("ctrl", "alt"))
        .map { row -> row.map { ToolbarKey(namedAction(it)) } })

    private fun drop(from: Slot, x: Float, y: Float, scroll: Int = 0): KeyboardLayout {
        val drag = KeyDrag(from, columns, Offset(20f, 16f), Offset(x, y))
        return layout.insert(from, drag.destination(layout, scroll, 70))
    }

    private fun KeyboardLayout.ids(row: Int) = rows[row].map { it.control }

    @Test fun dragMovesRatherThanSwapsIncludingAfterScrolling() {
        val moved = drop(Slot(0, 0), 110f, 16f)
        assertEquals(listOf("arrow_up", "tab", "esc", "arrow_up"), moved.ids(0))
        assertEquals(listOf("arrow_up", "tab", "arrow_up", "esc"), drop(Slot(0, 0), 110f, 16f, 84).ids(0))
        assertEquals(listOf("tab", "esc", "arrow_up", "arrow_up"), drop(Slot(0, 2), 0f, 16f).ids(0))
        assertEquals(layout.rows[0], layout.columns().mapNotNull { it.first })
        assertEquals(moved.rows[1], moved.columns().mapNotNull { it.second })
    }

    @Test fun dragToOtherRowAtStartMiddleAndEnd() {
        val from = Slot(0, 2)
        assertEquals(listOf("tab", "ctrl", "alt"), drop(from, 0f, 45f).ids(1))
        val moved = drop(from, 40f, 45f)
        assertEquals(listOf("ctrl", "tab", "alt"), moved.ids(1))
        assertEquals(listOf("esc", "arrow_up", "arrow_up"), moved.ids(0))
        assertEquals(listOf("ctrl", "alt", "tab"), drop(from, 220f, 45f).ids(1))
        assertEquals(listOf("esc", "alt", "arrow_up", "tab", "arrow_up"), drop(Slot(1, 1), 35f, 16f).ids(0))
    }

    @Test fun emptyRowsAcceptInsertionAndCancelLeavesSourceUntouched() {
        val empty = layout.copy(rows = listOf(layout.rows.first(), emptyList()))
        val drag = KeyDrag(Slot(0, 2), columns, Offset(20f, 16f), Offset(85f, 50f))
        val to = drag.destination(empty, 0, 70)
        assertEquals(Slot(1, 0), to)
        assertEquals(listOf("tab"), empty.insert(drag.from, to).ids(1))
        assertSame(empty, empty.insert(drag.from, null))
        assertSame(layout, drop(Slot(0, 2), 24f, -100f))
        assertEquals(listOf("esc", "arrow_up", "tab", "arrow_up"), empty.ids(0))
    }

    @Test fun actionPickerSearchesGroupsAndRetainsExplicitAppearance() {
        val choices = actionChoices("", defaultBindings, emptyList())
        assertEquals(listOf("Workspace", "Tab", "Pane", "Agent"), choices.keys.take(4))
        val action = actionChoices("WORK prev", defaultBindings, emptyList()).values.flatten().single()
        assertEquals(KeyAction.Herdr("space.prev"), action)
        val label = ToolbarKey(action, "WK")
        assertEquals("WK", label.copy(action = KeyAction.Control("enter")).label)
        val icon = ToolbarKey(action, icon = "star")
        assertEquals("star", icon.copy(action = KeyAction.Literal("git status")).icon)
        assertEquals(KeyAction.Control("esc"), actionChoices("escape", defaultBindings, emptyList()).getValue("Terminal").single())
    }
}
