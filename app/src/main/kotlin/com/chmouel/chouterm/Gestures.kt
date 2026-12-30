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
        Off, Wheel -> null
        Keyboard -> "keyboard"
        else -> (if (forward) "next_" else "prev_") + name.lowercase()
    }
}

internal enum class TerminalGesture(val label: String, @DrawableRes val image: Int?, val default: GestureAction) {
    OneHorizontal("One finger · Left or right", R.drawable.gesture_swipe, GestureAction.Tab),
    TwoHorizontal("Two fingers · Left or right", R.drawable.gesture_two_horizontal, GestureAction.Workspace),
    TwoVertical("Two fingers · Up or down", R.drawable.gesture_two_vertical, GestureAction.Host),
    ThreeHorizontal("Three fingers · Left or right", null, GestureAction.Agent),
    DoubleTap("Double-tap", R.drawable.gesture_double_tap, GestureAction.Keyboard),
    TwoTap("Two-finger tap", null, GestureAction.Wheel);

    val actions get() = GestureAction.entries.filter { it != GestureAction.Wheel || this == TwoTap }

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
                            gesture.image?.let {
                                Image(painterResource(it), null, Modifier.size(76.dp).clip(MaterialTheme.shapes.medium))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(gesture.label, style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(gesture.describe(action), style = MaterialTheme.typography.titleMedium,
                                    color = if (action == GestureAction.Off) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.primary)
                            }
                            if (gesture == TerminalGesture.TwoTap) {
                                TextButton(onClick = { wheelSettings = true }) { Text("Edit wheel") }
                            }
                            Glyph(R.drawable.ic_chevron_right, null)
                        }
                    }
                }
                Text("Swipe left or up to go forward, right or down to go back.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { save(defaultGestures) }, enabled = bindings != defaultGestures,
                    modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Restore defaults") }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
    if (wheelSettings) WheelSettings(library.wheel, accent, saveWheel) { wheelSettings = false }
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
                                GestureAction.Agent -> "Live Herdr agents on this host"
                                GestureAction.Workspace -> "Herdr workspaces on this host"
                                GestureAction.Host -> "Connected hosts only"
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
