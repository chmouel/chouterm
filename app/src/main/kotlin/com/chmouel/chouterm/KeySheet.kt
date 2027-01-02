package com.chmouel.chouterm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class Picker { Action, Appearance, Icon, Label }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeySheet(original: ToolbarKey?, layout: KeyboardLayout, snippets: List<Snippet>, accent: Color,
    core: Boolean, canDuplicate: Boolean, dismiss: () -> Unit, remove: () -> Unit,
    duplicate: (ToolbarKey) -> Unit, spacer: Boolean = false, done: (ToolbarKey) -> Unit) {
    var draft by remember { mutableStateOf(original) }
    var page by remember { mutableStateOf(if (original == null) Picker.Action else Picker.Appearance) }
    var discard by remember { mutableStateOf(false) }
    val item = draft
    val action = item?.action
    val valid = when (action) {
        null -> false
        is KeyAction.Literal -> action.text.isNotEmpty()
        is KeyAction.Shortcut -> action.steps.isNotEmpty()
        is KeyAction.LinkedSnippet -> action.resolve(snippets) != null
        else -> true
    } && (item?.label == null || item.label.isNotBlank())
    fun close() {
        if (draft != original) discard = true else dismiss()
    }
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded), confirmValueChange = {
        if (it == SheetValue.Hidden && draft != original) {
            discard = true
            false
        } else true
    })
    ModalBottomSheet(onDismissRequest = ::close, sheetState = sheet) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.9f).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (page != Picker.Appearance && item != null) {
                    IconButton(onClick = { page = Picker.Appearance }) { Glyph(R.drawable.ic_arrow_back, "Back") }
                } else IconButton(onClick = ::close) { Glyph(R.drawable.ic_close, "Cancel") }
                if (item != null) KeyFace(item, layout.size, snippets, accent, Modifier.widthIn(max = 124.dp))
                Text(when (page) {
                    Picker.Action -> "Choose action"
                    Picker.Icon -> "Icon"
                    Picker.Label -> "Label"
                    Picker.Appearance -> if (original == null) "New key" else "Edit key"
                }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                if (page != Picker.Action && item != null) {
                    TextButton(enabled = valid, onClick = { done(item) }) { Text("Done") }
                }
            }
            if (page == Picker.Action) {
                ActionPicker(layout.bindings, snippets, core, spacer) { next ->
                    draft = if (item == null || next == KeyAction.Control("spacer")) ToolbarKey(next) else item.copy(action = next)
                    page = Picker.Appearance
                }
            } else if (item != null) {
                if (page == Picker.Icon) {
                    IconPicker(item) { draft = item.copy(icon = it, label = null); page = Picker.Appearance }
                } else Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Action", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Text(when (action) {
                                is KeyAction.Literal -> "Send text"
                                is KeyAction.Shortcut -> "Shortcut"
                                else -> item.action.description(snippets)
                            }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (item.missing(snippets)) Text("Choose another snippet to use this key.",
                                color = MaterialTheme.colorScheme.error)
                            if (action is KeyAction.Herdr && !core && !action.supportsSsh)
                                Text("Requires Herdr Core", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(onClick = { page = Picker.Action }) { Text("Change action") }
                    }
                    if (action is KeyAction.Literal) OutlinedTextField(action.text,
                        { draft = item.copy(action = KeyAction.Literal(it)) }, Modifier.fillMaxWidth(),
                        label = { Text("Text to send") }, maxLines = 5)
                    if (item.control != "spacer") {
                        Text("Appearance", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(item.icon == null && item.label == null, {
                                draft = item.copy(icon = null, label = null)
                                page = Picker.Appearance
                            }, { Text("Suggested") })
                            FilterChip(item.icon != null, { page = Picker.Icon }, { Text("Icon") })
                            FilterChip(page == Picker.Label || item.label != null, { page = Picker.Label }, { Text("Label") })
                        }
                        if (page == Picker.Label || item.label != null) {
                            OutlinedTextField(item.label.orEmpty(), { value ->
                                if (value.length <= 64) draft = item.copy(label = value, icon = null)
                            }, Modifier.fillMaxWidth(), label = { Text("Key label") }, singleLine = true,
                                isError = item.label?.isBlank() == true)
                        }
                    }
                    if (original != null) {
                        Row {
                            TextButton(enabled = valid && canDuplicate, onClick = { duplicate(item) }) { Text("Duplicate") }
                            TextButton(onClick = remove) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                    if (action is KeyAction.Shortcut) ShortcutBuilder(action.steps) {
                        draft = item.copy(action = KeyAction.Shortcut(it))
                    }
                }
            }
        }
    }
    if (discard) Confirm("Discard key changes?", "This key has unsaved changes.", "Discard", { discard = false }, dismiss)
}

private fun KeyAction.group() = when (this) {
    is KeyAction.Herdr -> when (command.substringBefore('.')) {
        "tab" -> "Tab"
        "pane" -> "Pane"
        "agent" -> "Agent"
        "terminal" -> "History"
        else -> "Workspace"
    }
    is KeyAction.Control -> if (id in symbols) "Symbols" else if (id == "spacer") "Layout" else "Terminal"
    is KeyAction.Literal -> "Text"
    is KeyAction.LinkedSnippet -> "Saved snippets"
    is KeyAction.Shortcut -> "Shortcut"
}

internal fun actionChoices(query: String, bindings: Map<String, String>, snippets: List<Snippet>,
    spacer: Boolean = false): Map<String, List<KeyAction>> {
    val result = mutableListOf<KeyAction>()
    val words = query.lowercase().trim().split(Regex("\\s+"))
    fun matches(text: String) = words.all { it in text.lowercase() }
    matchingActions(query, bindings, null).mapTo(result) { KeyAction.Herdr(it) }
    keyLabels.forEach { (id, label) ->
        if (id == "spacer" && !spacer) return@forEach
        val action = KeyAction.Control(id)
        if (matches("${action.group()} ${action.description(snippets)} $id $label")) result.add(action)
    }
    if (matches("Send literal text")) result.add(KeyAction.Literal(""))
    snippets.filter { matches("Saved snippet ${it.title} ${it.command}") }.mapTo(result) { KeyAction.LinkedSnippet(it.id) }
    if (matches("Keyboard shortcut sequence macro")) result.add(KeyAction.Shortcut(emptyList()))
    return result.groupBy { it.group() }
}

@Composable
private fun ActionPicker(bindings: Map<String, String>, snippets: List<Snippet>, core: Boolean, spacer: Boolean,
    pick: (KeyAction) -> Unit) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    val choices = remember(query, bindings, snippets, spacer) { actionChoices(query, bindings, snippets, spacer) }
    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search actions") },
        singleLine = true, leadingIcon = { KeyIcon(search, null) })
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (group in listOf("All", "Herdr", "Terminal", "Text", "Snippets", "Shortcut")) {
            FilterChip(filter == group, { filter = group }, { Text(group) })
        }
    }
    val visible = choices.filterValues {
        when (filter) {
            "All" -> true
            "Herdr" -> it.first() is KeyAction.Herdr
            "Terminal" -> it.first() is KeyAction.Control
            "Text" -> it.first() is KeyAction.Literal
            "Snippets" -> it.first() is KeyAction.LinkedSnippet
            else -> it.first() is KeyAction.Shortcut
        }
    }
    if (visible.isEmpty()) Text(if (filter == "Snippets" && snippets.isEmpty()) "Save a snippet in Settings first." else "No matches")
    key(query, filter) {
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            visible.forEach { (name, actions) ->
                item {
                    Text(if (actions.first() is KeyAction.Herdr) "Herdr · $name" else name,
                        Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                }
                items(actions) { action ->
                    val enabled = core || action !is KeyAction.Herdr || action.supportsSsh
                    val tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .45f)
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { pick(action) }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val icon = action.suggestedIcon() ?: when (action) {
                            is KeyAction.Literal -> "text"
                            is KeyAction.Shortcut -> "shortcut"
                            is KeyAction.LinkedSnippet -> "snippets"
                            else -> null
                        }
                        if (icon != null) KeyIcon(keyIcon(icon)!!, null, 22.dp, tint)
                        else if (action is KeyAction.Control) Text(keyLabels.getValue(action.id), color = tint)
                        Column {
                            Text(when (action) {
                                is KeyAction.Literal -> "Send text"
                                is KeyAction.Shortcut -> "Build shortcut"
                                else -> action.description(snippets)
                            }, color = tint)
                            if (!enabled) Text("Requires Herdr Core", style = MaterialTheme.typography.bodySmall, color = tint)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IconPicker(item: ToolbarKey, pick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val suggested = item.action.suggestedIcon() ?: when (item.action) {
        is KeyAction.Literal -> "text"
        is KeyAction.LinkedSnippet -> "snippets"
        is KeyAction.Shortcut -> "shortcut"
        is KeyAction.Herdr -> if (item.action.command.startsWith("tab.")) "new_tab" else "goto"
        is KeyAction.Control -> "keyboard"
    }
    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search icons") },
        singleLine = true, leadingIcon = { KeyIcon(search, null) })
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        val groups = mapOf("Suggested" to listOf(suggested)) + iconGroups
        for ((group, icons) in groups) {
            val matches = icons.filter { "$group ${it.replace('_', ' ')}".contains(query.trim(), true) }
            if (matches.isEmpty()) continue
            Text(group, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (id in matches) {
                    val selected = id == item.icon || item.icon == null && id == suggested
                    IconButton(onClick = { pick(id) }, modifier = Modifier.size(48.dp)
                        .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            RoundedCornerShape(12.dp))) {
                        KeyIcon(keyIcon(id)!!, id.replace('_', ' '), 24.dp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShortcutBuilder(steps: List<KeyStep>, change: (List<KeyStep>) -> Unit) {
    var selected by remember { mutableIntStateOf(steps.size) }
    var mods by remember { mutableIntStateOf(0) }
    fun select(index: Int) {
        selected = index
        mods = steps.getOrNull(index)?.mods ?: 0
    }
    fun move(offset: Int) {
        val next = selected + offset
        change(steps.toMutableList().apply { add(next, removeAt(selected)) })
        selected = next
    }
    HorizontalDivider()
    Text("Sequence", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEachIndexed { index, step ->
            FilterChip(selected == index, { select(index) }, { Text("${index + 1}  ${step.label}") })
        }
        if (steps.size < 64) FilterChip(selected == steps.size, { select(steps.size) }, { Text("+ Step") })
    }
    if (selected < steps.size) {
        Row {
            TextButton(enabled = selected > 0, onClick = { move(-1) }) { Text("Earlier") }
            TextButton(enabled = selected < steps.lastIndex, onClick = { move(1) }) { Text("Later") }
            TextButton(onClick = {
                change(steps.toMutableList().apply { removeAt(selected) })
                selected = steps.size - 1
                mods = 0
            }) { Text("Remove step") }
        }
    }
    Text(if (selected < steps.size) "Choose a replacement for step ${selected + 1}."
        else "Choose modifiers, then tap a key to add a step.", style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        modifierBits.forEach { (id, bit) ->
            FilterChip(mods and bit != 0, { mods = mods xor bit }, { Text(keyLabels.getValue(id)) })
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        shortcutKeys.forEach { id ->
            val step = KeyStep(id, mods)
            Box(Modifier.padding(vertical = 2.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.shapes.small)
                .clickable(enabled = selected < 64) {
                    val next = steps.toMutableList()
                    if (selected < steps.size) next[selected] = step else next.add(step)
                    change(next)
                    selected = next.size
                    mods = 0
                }.semantics { contentDescription = step.label }
                .sizeIn(minWidth = 40.dp, minHeight = 42.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                Text(KeyStep(id).label)
            }
        }
    }
}
