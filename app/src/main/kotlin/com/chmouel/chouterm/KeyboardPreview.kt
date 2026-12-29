package com.chmouel.chouterm

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal fun KeyboardLayout.changeRows(change: (List<MutableList<ToolbarKey>>) -> Unit) =
    copy(rows = rows.map { it.toMutableList() }.also(change))

internal fun KeyboardLayout.insert(from: Slot, to: Slot?): KeyboardLayout {
    if (to == null || from == to || (from.row != to.row && rows[to.row].size >= 100)) return this
    return changeRows { it[to.row].add(to.index, it[from.row].removeAt(from.index)) }
}

// The drag uses the original column edges, independent of animated translations.
internal data class KeyDrag(val from: Slot, val columns: List<Rect>, val grab: Offset, val pointer: Offset,
    val moved: Boolean = false) {
    val bounds get() = columns[from.index]
    val origin get() = pointer - grab

    fun destination(layout: KeyboardLayout, scroll: Int, height: Int): Slot? {
        if (pointer.y !in -bounds.height..height + bounds.height) return null
        val row = if (pointer.y < height / 2f) 0 else 1
        if (row != from.row && layout.rows[row].size >= 100) return null
        val center = origin.x + bounds.width / 2 + scroll
        val index = layout.rows[row].indices.count { i ->
            (row != from.row || i != from.index) && center > columns[i].center.x
        }
        return Slot(row, index)
    }

    fun shift(slot: Slot, target: Slot?, gap: Float): Float {
        if (target == null) return 0f
        var index = slot.index
        if (slot.row == from.row && index > from.index) index--
        if (slot.row == target.row && index >= target.index) index++
        return (index - slot.index) * (bounds.width + gap)
    }
}

@Composable
internal fun KeyboardPreview(layout: KeyboardLayout, snippets: List<Snippet>, accent: Color,
    edit: (Slot) -> Unit, change: (KeyboardLayout) -> Unit) {
    val scroll = rememberScrollState()
    val widths = remember { mutableMapOf<Int, Int>() }
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val gap = with(density) { 2.dp.roundToPx().toFloat() }
    val edge = with(density) { 36.dp.toPx() }
    val shape = RoundedCornerShape(layout.size.radius.dp)
    var drag by remember(layout) { mutableStateOf<KeyDrag?>(null) }
    var height by remember { mutableIntStateOf(0) }
    val held = drag
    val target by remember(layout) {
        derivedStateOf { drag?.destination(layout, scroll.value, height) }
    }
    val direction = when {
        held?.moved != true || target == null -> 0
        held.pointer.x < edge -> -1
        held.pointer.x > scroll.viewportSize - edge -> 1
        else -> 0
    }
    LaunchedEffect(direction) {
        if (direction != 0) while (true) {
            withFrameNanos { }
            if (scroll.scrollBy(direction * gap * 2) == 0f) break
        }
    }
    Box(Modifier.fillMaxWidth().clipToBounds().pointerInput(layout) {
        detectDragGesturesAfterLongPress(
            onDragStart = { point ->
                val row = if (point.y < size.height / 2f) 0 else 1
                val x = point.x + scroll.value
                var left = 4.dp.toPx()
                val columns = List(layout.rows.maxOf { it.size }) { i ->
                    val right = left + widths.getValue(i)
                    Rect(left, 0f, right, layout.size.height.dp.toPx()).also { left = right + gap }
                }
                val index = columns.indexOfFirst { x in it.left..it.right }
                if (index in layout.rows[row].indices) {
                    val bounds = columns[index]
                    val top = gap + row * (bounds.height + gap)
                    height = size.height
                    drag = KeyDrag(Slot(row, index), columns, Offset(x - bounds.left, point.y - top), point)
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                }
            },
            onDrag = { event, _ ->
                event.consume()
                drag = drag?.copy(pointer = event.position, moved = true)
            },
            onDragCancel = { drag = null },
            onDragEnd = {
                drag?.let { change(layout.insert(it.from, it.destination(layout, scroll.value, size.height))) }
                drag = null
            },
        )
    }) {
        val extra = if (held != null && target != null && target?.row != held.from.row) with(density) { (held.bounds.width + gap).toDp() } else 0.dp
        KeyboardGrid(layout, Modifier.fillMaxWidth().horizontalScroll(scroll, enabled = held == null)
            .padding(end = extra), widths) { slot, item ->
            val shift = animateFloatAsState(held?.shift(slot, target, gap) ?: 0f, spring(stiffness = 650f), label = "Key position")
            KeyFace(item, layout.size, snippets, accent, Modifier.fillMaxWidth()
                .graphicsLayer {
                    translationX = if (held == null) 0f else shift.value
                    alpha = if (held?.from == slot) 0f else 1f
                }.clickable(enabled = held == null) { edit(slot) })
        }
        if (held != null) {
            val width = with(density) { held.bounds.width.toDp() }
            target?.let { target ->
                val next = if (target.row == held.from.row && target.index >= held.from.index) target.index + 1 else target.index
                val left = held.columns.getOrNull(next)?.left ?: (held.columns.last().right + gap)
                val x = left - (if (target.row == held.from.row && next > held.from.index) held.bounds.width + gap else 0f)
                val y = gap + target.row * (held.bounds.height + gap)
                Spacer(Modifier.offset { IntOffset(x.roundToInt() - scroll.value, y.roundToInt()) }
                    .size(width, layout.size.height.dp).background(accent.copy(alpha = .14f), shape)
                    .border(1.dp, accent, shape))
            }
            KeyFace(layout.rows[held.from.row][held.from.index], layout.size, snippets, accent,
                Modifier.offset { IntOffset(held.origin.x.roundToInt(), held.origin.y.roundToInt()) }
                    .width(width).shadow(5.dp, shape).border(1.dp, MaterialTheme.colorScheme.primary, shape))
        }
    }
}
