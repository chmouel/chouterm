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

private fun position(index: Int, count: Int) = if (count == 6) positions[index] else "Action ${index + 1}"

@Composable
internal fun WheelSettings(actions: List<WheelAction>, keyboard: KeyboardLayout, snippets: List<Snippet>, accent: Color,
    save: (List<WheelAction>) -> Unit, dismiss: () -> Unit) {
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
                        Modifier.size(maxWidth.coerceAtMost(maxWheelDiameter.dp)).pointerInput(actions.size) {
                            detectTapGestures { point ->
                                val radius = size.width / 2f
                                val center = Offset(radius, radius)
                                if ((point - center).getDistance() <= radius) select(WheelBounds(center, radius).slot(point, actions.size))
                            }
                        }, snippets)
                } else Column {
                    actions.forEachIndexed { index, action ->
                        ListItem(supportingContent = { Text(position(index, actions.size)) },
                            leadingContent = { KeyIcon(action.icon, null, 24.dp) },
                            modifier = Modifier.clickable { editing = index }) { Text(action.displayLabel(false, snippets)) }
                    }
                }
            }
            Row(Modifier.align(Alignment.CenterHorizontally)) {
                TextButton(onClick = { save(actions + WheelAction(WheelBuiltin.entries.first { builtin -> actions.none { it.builtin == builtin } })) }, enabled = actions.size < 12) {
                    Text("Add action")
                }
                TextButton(onClick = { save(actions.dropLast(1)) }, enabled = actions.size > 6) {
                    Text("Remove last action")
                }
            }
            TextButton(onClick = { save(defaultWheel) }, enabled = actions != defaultWheel,
                modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Restore defaults") }
        }
    }
    editing?.let { slot -> WheelPicker(actions, slot, keyboard, snippets, accent, save) { editing = null } }
}

@Composable
internal fun WheelPicker(actions: List<WheelAction>, slot: Int, keyboard: KeyboardLayout, snippets: List<Snippet>,
    accent: Color, save: (List<WheelAction>) -> Unit, dismiss: () -> Unit) {
    var editingKey by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(position(slot, actions.size)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
            TextButton(onClick = { editingKey = true }) {
                Text(if (actions[slot].key == null) "Choose a keyboard action" else "Edit keyboard action")
            }
            for (action in WheelBuiltin.entries.map { WheelAction(builtin = it) }) {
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
    if (editingKey) KeySheet(actions[slot].key, keyboard, snippets, accent, true, false,
        dismiss = { editingKey = false }, remove = { editingKey = false }, duplicate = {}, done = { key ->
            val saved = if (key.action is KeyAction.LinkedSnippet && key.label == null)
                key.copy(label = key.action.description(snippets)) else key
            save(actions.toMutableList().apply { set(slot, WheelAction(key = saved)) })
            editingKey = false
            dismiss()
        })
}
