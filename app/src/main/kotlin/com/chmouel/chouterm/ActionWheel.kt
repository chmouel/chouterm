package com.chmouel.chouterm

import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.*

internal data class WheelRequest(val target: InputTarget, val bounds: WheelBounds)

internal data class WheelBounds(val center: Offset, val radius: Float) {
    fun slot(point: Offset, count: Int = 6): Int? {
        val delta = point - center
        if (delta.getDistance() !in radius * .29f..radius) return null
        val angle = atan2(delta.x, -delta.y)
        return ((angle * count / (2 * PI)).roundToInt() + count) % count
    }
}

internal const val minWheelDiameter = 288
internal const val maxWheelDiameter = 440

internal fun wheelBounds(width: Int, height: Int, density: Float, tap: Offset, cursor: Int?, line: Int): WheelBounds? {
    val margin = 8 * density
    val minimum = minWheelDiameter * density
    var top = margin
    var bottom = height - margin
    var diameter = minOf(width - 2 * margin, bottom - top, maxWheelDiameter * density)
    if (diameter < minimum) return null
    // Keep a visible prompt clear when the wheel fits on either side of it.
    if (cursor != null && cursor in 0 until height) {
        val above = cursor - margin
        val below = cursor + line + margin
        if (above - top >= minimum && (tap.y < cursor || bottom - below < minimum)) bottom = above
        else if (bottom - below >= minimum) top = below
        diameter = min(diameter, bottom - top)
    }
    val radius = diameter / 2
    val x = tap.x.coerceIn(margin + radius, max(margin + radius, width - margin - radius))
    val y = tap.y.coerceIn(top + radius, max(top + radius, bottom - radius))
    return WheelBounds(Offset(x, y), radius)
}

@Composable
internal fun ActionWheel(view: TerminalView, request: WheelRequest, actions: List<WheelAction>, accent: Color,
    enabled: (WheelAction) -> Boolean, edit: (Int) -> Unit, execute: (WheelAction) -> Unit) {
    val root = LocalView.current
    val bounds = remember(request, root) {
        val origin = IntArray(2).also(view::getLocationInWindow)
        val window = IntArray(2).also(root::getLocationInWindow)
        val offset = Offset((origin[0] - window[0]).toFloat(), (origin[1] - window[1]).toFloat())
        request.bounds.copy(center = request.bounds.center + offset)
    }
    BackHandler { view.dismissWheel() }
    // Back must dismiss the wheel before the IME gets a chance to hide.
    if (Build.VERSION.SDK_INT >= 33) DisposableEffect(view) {
        val dispatcher = view.findOnBackInvokedDispatcher()
        val callback = OnBackInvokedCallback(view::dismissWheel)
        dispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        onDispose { dispatcher?.unregisterOnBackInvokedCallback(callback) }
    }
    val haptic = LocalHapticFeedback.current
    var selected by remember(request) { mutableStateOf<Int?>(null) }
    val choose by rememberUpdatedState { index: Int? ->
        if (view.wheel === request) {
            view.dismissWheel()
            if (index != null && enabled(actions[index])) execute(actions[index])
        }
    }
    val assign by rememberUpdatedState { index: Int ->
        if (view.wheel === request) {
            view.dismissWheel()
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            edit(index)
        }
    }
    Box(contentAlignment = AbsoluteAlignment.TopLeft, modifier = Modifier.fillMaxSize().pointerInput(request, actions.size) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val first = bounds.slot(down.position, actions.size)
            val outside = (down.position - bounds.center).getDistance() > bounds.radius
            selected = first
            val hold = first?.let { Runnable { assign(it) } }
            if (hold != null) view.postDelayed(hold, viewConfiguration.longPressTimeoutMillis)
            try {
                while (true) {
                    val changes = awaitPointerEvent().changes
                    val change = changes.singleOrNull()
                    if (change == null || change.id != down.id || change.isConsumed) {
                        changes.forEach { it.consume() }
                        break
                    }
                    change.consume()
                    if (hold != null && (change.position - down.position).getDistance() > viewConfiguration.touchSlop)
                        view.removeCallbacks(hold)
                    selected = if (outside) null else bounds.slot(change.position, actions.size)
                    if (!change.pressed) {
                        choose(selected)
                        break
                    }
                }
            } finally {
                if (hold != null) view.removeCallbacks(hold)
                selected = null
            }
        }
    }) {
        val position = bounds.center - Offset(bounds.radius, bounds.radius)
        WheelFace(actions, accent, !request.target.session.host.core, selected, enabled, choose, assign,
            Modifier.absoluteOffset { IntOffset(position.x.roundToInt(), position.y.roundToInt()) }
                .size(with(LocalDensity.current) { (bounds.radius * 2).toDp() }))
    }
}

private fun wedge(radius: Float, outer: Float, count: Int): Path {
    val inner = radius * .29f
    val gap = radius * .012f
    val corner = radius * .042f
    val half = (PI / count).toFloat()
    fun edge(r: Float) = Offset(sin(half) * r - gap, -cos(half) * r)
    fun Offset.left() = copy(x = -x)
    fun arc(r: Float, angle: Float) = Offset(r * sin(angle), -r * cos(angle))
    val a = half - (gap + corner) / outer
    val b = half - (gap + corner) / inner
    return Path().apply {
        fun curve(control: Offset, end: Offset) = quadraticTo(control.x, control.y, end.x, end.y)
        val start = edge(inner + corner).left()
        moveTo(start.x, start.y)
        val end = edge(outer - corner).left()
        lineTo(end.x, end.y)
        curve(edge(outer).left(), arc(outer, -a))
        arcToRad(Rect(Offset.Zero, outer), -PI.toFloat() / 2 - a, 2 * a, false)
        curve(edge(outer), edge(outer - corner))
        lineTo(-start.x, start.y)
        curve(edge(inner), arc(inner, b))
        arcToRad(Rect(Offset.Zero, inner), -PI.toFloat() / 2 + b, -2 * b, false)
        curve(edge(inner).left(), start)
        close()
    }
}

@Composable
internal fun WheelFace(actions: List<WheelAction>, accent: Color, ssh: Boolean, selected: Int?,
    enabled: (WheelAction) -> Boolean, choose: (Int?) -> Unit, edit: (Int) -> Unit, modifier: Modifier,
    snippets: List<Snippet> = emptyList(), showLabels: Boolean = true) {
    val base = Color(0xff101318)
    val ink = Color(0xfff6faf7)
    val surface = accent.copy(alpha = .08f).compositeOver(base)
    val rim = accent.copy(alpha = .42f).compositeOver(surface)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val radius = constraints.maxWidth / 2f
        val normal = remember(radius, actions.size) { wedge(radius, radius * .95f, actions.size) }
        val grown = remember(radius, actions.size) { wedge(radius, radius * .99f, actions.size) }
        val active = selected?.takeIf { enabled(actions[it]) }
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(Color(0xff0b0e12), radius * .94f)
            drawCircle(base, radius * .25f)
            for (i in actions.indices) rotate(i * 360f / actions.size) {
                val path = if (i == active) grown else normal
                translate(left = center.x, top = center.y) {
                    drawPath(path, if (i == active) accent else surface)
                    drawPath(path, if (i == active) accent else rim, style = Stroke(.65.dp.toPx()))
                }
                if (i == active) drawArc(accent, -90f - 180f / actions.size + 4f, 360f / actions.size - 8f, false, center - Offset(radius * .255f, radius * .255f),
                    Size(radius * .51f, radius * .51f), style = Stroke(2.dp.toPx()))
            }
        }
        val unit = maxWidth / 2
        val icon = (unit * minOf(.23f, 1.65f / actions.size)).coerceAtMost(46.dp)
        val font = with(LocalDensity.current) { (unit * minOf(.087f, .72f / actions.size)).coerceAtMost(18.dp).toSp() }
        actions.forEachIndexed { index, action ->
            val angle = index * 2 * PI / actions.size
            val labelRadius = if (actions.size > 6) .72f else .635f
            val distance = radius * (labelRadius + if (index == active) .03f else 0f)
            val label = action.displayLabel(ssh, snippets)
            val available = enabled(action)
            val color = when {
                index == active -> base
                !available -> ink.copy(alpha = .42f)
                else -> ink
            }
            Column(Modifier.absoluteOffset {
                IntOffset((sin(angle) * distance).roundToInt(), (-cos(angle) * distance).roundToInt())
            }.width(unit * minOf(.62f, (2 * labelRadius * sin(PI / actions.size) * .78).toFloat())).clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                if (available) onClick { choose(index); true } else disabled()
                onLongClick("Change action") { edit(index); true }
            }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                KeyIcon(action.icon, null, icon, if (available && index != active) accent else color)
                if (showLabels) BasicText(label, style = TextStyle(color = color, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    autoSize = TextAutoSize.StepBased(minFontSize = font * .75f, maxFontSize = font, stepSize = .5.sp))
            }
        }
        Box(Modifier.size(unit * .49f).clearAndSetSemantics {
            contentDescription = "Dismiss"
            role = Role.Button
            onClick { choose(null); true }
        }, contentAlignment = Alignment.Center) {
            KeyIcon("M5 5L19 19 M19 5L5 19", null, icon * .85f, ink)
        }
    }
}
