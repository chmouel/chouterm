package com.chmouel.chouterm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val lockBody = "M5 10H19V21H5Z M12 14V17 "
internal const val keyboardIcon = "M2 5H22V19H2Z M6 9H6.1 M10 9H10.1 M14 9H14.1 M18 9H18.1 M6 12H6.1 M10 12H10.1 M14 12H14.1 M18 12H18.1 M8 15.5H16"

internal val iconGroups = mapOf(
    "Herdr" to listOf("goto", "prev_workspace", "next_workspace", "new_workspace", "prev_tab", "next_tab",
        "new_tab", "move_tab", "close_tab", "next_pane", "prev_agent", "next_agent", "agents", "agent", "search"),
    "Terminal" to listOf("keyboard", "dictate", "hints", "prefix", "shortcut", "autocomplete", "paste", "copy_output", "snippets",
        "enter", "shift", "backspace", "delete", "text"),
    "Navigation" to listOf("home", "end", "arrow_left", "arrow_right", "arrow_up", "arrow_down", "pgup", "pgdn"),
    "Tools" to listOf("star", "folder", "code", "branch", "play", "stop", "refresh", "check"),
)
internal val keyboardIcons = iconGroups.values.flatten().toSet()

internal fun KeyAction.suggestedIcon(): String? = when (this) {
    is KeyAction.Control -> if (id == "git_changes") "branch" else id.takeIf { it in keyboardIcons }
    is KeyAction.Herdr -> entry.id.takeIf { it in keyboardIcons }
    is KeyAction.Literal, is KeyAction.LinkedSnippet, is KeyAction.Shortcut -> null
}

private const val tabOutline = "M3 4H21V20H3Z M3 8H21 "
private const val workspace = "M2 7L12 2L22 7L12 12Z M2 12L12 17L22 12 "
private const val agentHead = "M4 6H20V16H4Z M12 2V6 M9 10V12 M15 10V12 "

internal fun keyIcon(id: String, active: Boolean = false): String? = when (id) {
    "goto" -> stack
    "search" -> search
    "agent" -> robot
    "agents" -> robot
    "prev_agent" -> agentHead + "M9 19L6 21L9 23 M6 21H18"
    "next_agent" -> agentHead + "M15 19L18 21L15 23 M6 21H18"
    "prev_workspace" -> workspace + "M8 18L4 21L8 23 M4 21H19"
    "next_workspace" -> workspace + "M16 18L20 21L16 23 M5 21H20"
    "new_workspace" -> "M2 7L12 2L22 7L12 12Z M2 12L9 16 M12 18H22 M17 13V23"
    "prev_tab" -> tabOutline + "M11 11L8 14L11 17 M8 14H16"
    "next_tab" -> tabOutline + "M13 11L16 14L13 17 M8 14H16"
    "new_tab" -> tabOutline + "M12 11V17 M9 14H15"
    "close_tab" -> tabOutline + "M9 11L15 17 M15 11L9 17"
    "move_tab" -> "M10 19H3V5H21V10 M3 9H21 M12 16H22 M18 12L22 16L18 20"
    "next_pane" -> "M2 4H22V20H2Z M11 4V20 M15 9L18 12L15 15"
    "prefix" -> "M4 5L11 12L4 19 M12 19H21"
    "shortcut" -> "M8 8H16V16H8Z M8 8H5A3 3 0 1 1 8 5Z M16 8V5A3 3 0 1 1 19 8Z M8 16V19A3 3 0 1 1 5 16Z M16 16H19A3 3 0 1 1 16 19Z"
    "text" -> "M4 7V4H20V7 M12 4V20 M8 20H16"
    "star" -> "M12 2L15 9L22 10L17 15L18 22L12 18L6 22L7 15L2 10L9 9Z"
    "folder" -> "M2 5H9L12 8H22V20H2Z"
    "code" -> "M7 6L2 12L7 18 M17 6L22 12L17 18 M14 4L10 20"
    "branch" -> "M6 3V21 M6 15Q6 10 12 10T18 3 M15 3H21 M3 3H9 M3 21H9"
    "play" -> "M6 3L21 12L6 21Z"
    "stop" -> "M5 5H19V19H5Z"
    "refresh" -> "M21 11A9 9 0 1 0 19 18 M21 4V11H14"
    "check" -> "M3 12L9 18L21 5"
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
    "keyboard" -> keyboardIcon
    "dictate" -> "M9 5A3 3 0 0 1 15 5V11A3 3 0 0 1 9 11Z M5 11A7 7 0 0 0 19 11 M12 18V22"
    "hints" -> "M4 8V5Q4 4 5 4H8 M16 4H19Q20 4 20 5V8 M20 16V19Q20 20 19 20H16 M8 20H5Q4 20 4 19V16"
    "autocomplete" -> lockBody + if (active) "M8 10V7A4 4 0 0 1 16 7V10" else "M8 10V7A4 4 0 0 1 16 7"
    "paste", "pasteboard" -> "M8 5H4V21H20V5H16 M8 3H16V7H8Z M8 12H16 M8 16H13"
    "copy_output" -> "M8 8H21V21H8Z M4 16H3V3H16V4"
    "snippets" -> "M8 7A3 3 0 1 1 2 7A3 3 0 1 1 8 7 M8 17A3 3 0 1 1 2 17A3 3 0 1 1 8 17 M8 8L21 19 M8 16L21 5"
    else -> null
}

@Composable
internal fun KeyIcon(data: String, description: String?, side: Dp = 18.dp, color: Color = LocalContentColor.current,
    filled: Boolean = false) {
    val path = remember(data, filled) {
        PathParser().parsePathString(data).toPath().apply { if (filled) fillType = PathFillType.EvenOdd }
    }
    Canvas(Modifier.size(side).semantics { if (description != null) contentDescription = description }) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(path, color, style = if (filled) Fill else Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
