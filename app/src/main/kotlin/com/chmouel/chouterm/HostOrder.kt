package com.chmouel.chouterm

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

@Composable
internal fun ReorderHosts(hosts: List<Profile>, connected: Set<String>, scroll: ScrollState, move: (String, Int) -> Unit) {
    val ids = remember(hosts) { hosts.map { it.id } }
    val initials = remember(hosts) { hostInitials(hosts) }
    val heights = remember(hosts.size) { IntArray(hosts.size) }
    var header by remember { mutableIntStateOf(0) }
    var held by remember(ids) { mutableIntStateOf(-1) }
    var center by remember { mutableFloatStateOf(0f) }
    fun midpoint(index: Int) = header + (0 until index).sumOf { heights[it] } + heights[index] / 2f

    // Measure the insertion point with the dragged row removed, independent of animations.
    fun destination(): Int {
        val insertion = center + scroll.value - heights[held] / 2f
        var top = header
        var target = 0
        for (i in heights.indices) {
            if (i == held) continue
            if (insertion <= top + heights[i] / 2f) break
            target++
            top += heights[i]
        }
        return target
    }

    val edge = with(LocalDensity.current) { 40.dp.toPx() }
    val direction by remember(ids, edge) {
        derivedStateOf {
            when {
                held < 0 -> 0
                center < edge -> -1
                center > scroll.viewportSize - edge -> 1
                else -> 0
            }
        }
    }
    LaunchedEffect(direction) {
        if (direction != 0) while (true) {
            withFrameNanos { }
            if (scroll.scrollBy(direction * edge / 10) == 0f) break
        }
    }

    Text("Connected hosts appear first in the host list.", Modifier.onSizeChanged { header = it.height }
        .padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    val target by remember(ids) { derivedStateOf { if (held < 0) -1 else destination() } }
    hosts.forEachIndexed { index, host ->
        val shift = when {
            index > held && index <= target -> -heights[held]
            index < held && index >= target -> heights[held]
            else -> 0
        }
        val offset = animateFloatAsState(shift.toFloat(), label = "Host position")
        ListItem(content = { Text(host.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text("${host.user}@${host.endpoint}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingContent = { HostListAvatar(host, initials[host.id], host.id in connected) },
            trailingContent = {
                Glyph(R.drawable.ic_drag_tab, "Move ${host.name}", Modifier.size(48.dp).pointerInput(ids) {
                    detectVerticalDragGestures(
                        onDragStart = {
                            if (held < 0) {
                                held = index
                                center = midpoint(index) - scroll.value
                            }
                        },
                        onVerticalDrag = { change, delta ->
                            change.consume()
                            if (held == index) center += delta
                        },
                        onDragEnd = {
                            if (held == index) {
                                move(host.id, destination())
                                held = -1
                            }
                        },
                        onDragCancel = { if (held == index) held = -1 },
                    )
                }.padding(12.dp))
            }, modifier = Modifier.onSizeChanged { heights[index] = it.height }
                .zIndex(if (index == held) 1f else 0f)
                .graphicsLayer {
                    translationY = when {
                        held < 0 -> 0f
                        held == index -> center + scroll.value - midpoint(index)
                        else -> offset.value
                    }
                    shadowElevation = if (held == index) 8.dp.toPx() else 0f
                }.semantics {
                    customActions = buildList {
                        if (index > 0) add(CustomAccessibilityAction("Move up") { move(host.id, index - 1); true })
                        if (index < hosts.lastIndex) add(CustomAccessibilityAction("Move down") { move(host.id, index + 1); true })
                    }
                })
    }
}
