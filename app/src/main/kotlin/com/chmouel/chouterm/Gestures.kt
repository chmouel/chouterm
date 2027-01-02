package com.chmouel.chouterm

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

internal enum class GestureAction(val swipe: String, val tap: String = swipe) {
    Tab("Switch tabs", "Next tab"),
    Workspace("Switch workspaces", "Next workspace"),
    Host("Switch hosts", "Next host"),
    Agent("Switch agents", "Next agent"),
    Keyboard("Toggle keyboard"),
    Wheel("Action wheel"),
    Off("Off");

    fun command(forward: Boolean): String? = when (this) {
        Off -> null
        Wheel -> "wheel"
        Keyboard -> "keyboard"
        else -> (if (forward) "next_" else "prev_") + name.lowercase()
    }
}

internal enum class TerminalGesture(val label: String, @DrawableRes val image: Int, val default: GestureAction) {
    OneHorizontal("One finger · Left or right", R.drawable.gesture_swipe, GestureAction.Tab),
    TwoHorizontal("Two fingers · Left or right", R.drawable.gesture_two_horizontal, GestureAction.Workspace),
    TwoVertical("Two fingers · Up or down", R.drawable.gesture_two_vertical, GestureAction.Host),
    DoubleTap("Double-tap", R.drawable.gesture_double_tap, GestureAction.Wheel),
    TwoTap("Two-finger tap", R.drawable.gesture_two_tap, GestureAction.Keyboard);

    val actions get() = GestureAction.entries

    fun describe(action: GestureAction) = if (this == DoubleTap || this == TwoTap) action.tap else action.swipe
}

internal val defaultGestures = TerminalGesture.entries.associateWith { it.default }

@Composable
internal fun GestureSettings(library: Library, save: (Map<TerminalGesture, GestureAction>) -> Unit,
    saveWheel: (List<WheelAction>) -> Unit, accent: Color, dismiss: () -> Unit) {
    val bindings = library.gestures
    var wheelSettings by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<TerminalGesture?>(null) }
    FullScreen(dismiss) {
        Page("Gestures", dismiss) {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Choose what each gesture does on the terminal.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (gesture in TerminalGesture.entries) {
                    val action = bindings.getValue(gesture)
                    Surface(onClick = { editing = gesture }, shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Image(painterResource(gesture.image), null, Modifier.size(76.dp).clip(MaterialTheme.shapes.medium))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(gesture.label, style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(gesture.describe(action), style = MaterialTheme.typography.titleMedium,
                                    color = if (action == GestureAction.Off) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.primary)
                            }
                            Glyph(R.drawable.ic_chevron_right, null)
                        }
                    }
                }
                Text("Swipe left or up to go forward, right or down to go back.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(onClick = { wheelSettings = true }, shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.size(76.dp).clearAndSetSemantics {}) {
                            WheelFace(library.wheel, accent, false, null, { true }, {}, {},
                                Modifier.fillMaxSize(), showLabels = false)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Action wheel", style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Edit wheel", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        Glyph(R.drawable.ic_chevron_right, null)
                    }
                }
                TextButton(onClick = { save(defaultGestures) }, enabled = bindings != defaultGestures,
                    modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Restore defaults") }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
    if (wheelSettings) WheelSettings(library.wheel, library.keyboard, library.snippets, accent, saveWheel) { wheelSettings = false }
    editing?.let { gesture ->
        AlertDialog(onDismissRequest = { editing = null }, title = { Text(gesture.label) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                for (action in gesture.actions) {
                    val selected = bindings[gesture] == action
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(selected, role = Role.RadioButton) {
                        save(bindings + (gesture to action))
                        editing = null
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected, null)
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(gesture.describe(action), style = MaterialTheme.typography.bodyLarge)
                            val detail = when (action) {
                                GestureAction.Agent -> "Live agents on this host"
                                GestureAction.Workspace -> "Workspaces on this host"
                                GestureAction.Host -> "Connected hosts only"
                                GestureAction.Wheel -> "Opens at the center of the terminal"
                                else -> null
                            }
                            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } })
    }
}
