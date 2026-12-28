package com.chmouel.chouterm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val tabFrame = "M3 5H21V19H3Z "
private const val lockBody = "M5 10H19V21H5Z M12 14V17 "

internal fun keyIcon(id: String, active: Boolean = false): String? = when (id) {
    "home" -> "M3 5V19 M21 12H7 M13 6L7 12L13 18"
    "end" -> "M21 5V19 M3 12H17 M11 6L17 12L11 18"
    "arrow_left" -> "M21 12H3 M10 5L3 12L10 19"
    "arrow_right" -> "M3 12H21 M14 5L21 12L14 19"
    "arrow_up" -> "M12 21V3 M5 10L12 3L19 10"
    "arrow_down" -> "M12 3V21 M5 14L12 21L19 14"
    "pgup" -> "M5 11L12 4L19 11 M5 20L12 13L19 20"
    "pgdn" -> "M5 4L12 11L19 4 M5 13L12 20L19 13"
    "enter" -> "M20 5V14H4 M10 8L4 14L10 20"
    "shift" -> "M3 12L12 3L21 12H16V20H8V12Z"
    "backspace" -> "M2 12L8 5H22V19H8Z M12 9L18 15 M12 15L18 9"
    "delete" -> "M22 12L16 5H2V19H16Z M6 9L12 15 M6 15L12 9"
    "keyboard" -> "M2 5H22V19H2Z M6 9H6.1 M10 9H10.1 M14 9H14.1 M18 9H18.1 M6 12H6.1 M10 12H10.1 M14 12H14.1 M18 12H18.1 M8 15.5H16"
    "autocomplete" -> lockBody + if (active) "M8 10V7A4 4 0 0 1 16 7V10" else "M8 10V7A4 4 0 0 1 16 7"
    "paste" -> "M8 5H4V21H20V5H16 M8 3H16V7H8Z M8 12H16 M8 16H13"
    "copy_output" -> "M8 8H21V21H8Z M4 16H3V3H16V4"
    "snippets" -> "M8 7A3 3 0 1 1 2 7A3 3 0 1 1 8 7 M8 17A3 3 0 1 1 2 17A3 3 0 1 1 8 17 M8 8L21 19 M8 16L21 5"
    "new_tab" -> tabFrame + "M8 12H16 M12 8V16"
    "prev_tab" -> tabFrame + "M14 8L10 12L14 16"
    "next_tab" -> tabFrame + "M10 8L14 12L10 16"
    "next_pane" -> tabFrame + "M10 5V19 M14 9L17 12L14 15"
    "goto" -> "M7 3H21V17H7Z M3 7V21H17 M11 8H17 M11 12H17"
    else -> null
}

@Composable
internal fun KeyIcon(data: String, description: String?, side: Dp = 18.dp, color: Color = LocalContentColor.current) {
    val path = remember(data) { PathParser().parsePathString(data).toPath() }
    Canvas(Modifier.size(side).semantics { if (description != null) contentDescription = description }) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
