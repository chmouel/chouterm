package com.chmouel.chouterm

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

private val positions = listOf("Top", "Upper right", "Lower right", "Bottom", "Lower left", "Upper left")

@Composable
internal fun WheelSettings(actions: List<WheelAction>, accent: Color, save: (List<WheelAction>) -> Unit, dismiss: () -> Unit) {
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    FullScreen(dismiss) {
        Page("Action wheel", dismiss) {
            Text("Tap a position to change its action. You can also hold a slice in the terminal.",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            fun select(index: Int?) {
                if (index == null) dismiss() else editing = index
            }
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                if (maxWidth >= minWheelDiameter.dp) {
                    WheelFace(actions, accent, false, editing, { true }, ::select, ::select,
                        Modifier.size(maxWidth.coerceAtMost(maxWheelDiameter.dp)).pointerInput(Unit) {
                            detectTapGestures { point ->
                                val radius = size.width / 2f
                                val center = Offset(radius, radius)
                                if ((point - center).getDistance() <= radius) select(WheelBounds(center, radius).slot(point))
                            }
                        })
                } else Column {
                    actions.forEachIndexed { index, action ->
                        ListItem(supportingContent = { Text(positions[index]) },
                            leadingContent = { KeyIcon(action.icon, null, 24.dp) },
                            modifier = Modifier.clickable { editing = index }) { Text(action.label) }
                    }
                }
            }
            TextButton(onClick = { save(defaultWheel) }, enabled = actions != defaultWheel,
                modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Restore defaults") }
        }
    }
    editing?.let { slot -> WheelPicker(actions, slot, save) { editing = null } }
}

@Composable
internal fun WheelPicker(actions: List<WheelAction>, slot: Int, save: (List<WheelAction>) -> Unit, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(positions[slot]) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
            for (action in WheelAction.entries) {
                val checked = actions[slot] == action
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(checked, role = Role.RadioButton) {
                    save(actions.toMutableList().apply { set(slot, action) })
                    dismiss()
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    KeyIcon(action.icon, null, 22.dp)
                    Text(action.label, Modifier.weight(1f))
                    RadioButton(checked, null)
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
