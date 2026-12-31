package com.chmouel.chouterm

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val fonts = listOf("JetBrains Mono Nerd Font", "System monospace")

@Composable
internal fun Settings(initial: Appearance, save: (Appearance) -> Unit, model: TerminalModel, library: Library, saveFile: (ByteArray) -> Unit, dismiss: () -> Unit) {
    var style by remember { mutableStateOf(initial) }
    var size by remember { mutableFloatStateOf(initial.size.toFloat()) }
    var page by rememberSaveable { mutableStateOf("") }
    var choosingFont by remember { mutableStateOf(false) }
    fun apply(value: Appearance) {
        style = value
        save(value)
    }
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    FullScreen(dismiss) {
        Page("Settings", dismiss) {
            Section("Appearance")
            Choice("Theme", listOf("Dark", "Light"), if (style.light) 1 else 0) { apply(style.copy(light = it == 1)) }
            ListItem(headlineContent = { Text("Font") },
                supportingContent = { Text(fonts[if (style.systemFont) 1 else 0]) },
                modifier = Modifier.clickable { choosingFont = true })
            ListItem(headlineContent = { Text("Font size") },
                trailingContent = { TextButton(onClick = { page = "size" }) { Text("${size.roundToInt()} sp") } },
                supportingContent = {
                    Slider(size, { size = it }, valueRange = fontSizes.first.toFloat()..fontSizes.last.toFloat(),
                        steps = fontSizes.last - fontSizes.first - 1,
                        onValueChangeFinished = { apply(style.copy(size = size.roundToInt())) })
                })
            Link("Line height", "${style.lineHeightPercent}%") { page = "height" }
            val mono = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_regular)) }
            Surface(Modifier.padding(horizontal = 16.dp).fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                color = if (style.light) Color(0xfffafafa) else Color(0xff101318)) {
                Text("~/src $ ssh build.local\nbuild ~ $ ", Modifier.padding(16.dp),
                    color = if (style.light) Color(0xff1f2328) else Color(0xffdee3e9),
                    fontFamily = if (style.systemFont) FontFamily.Monospace else mono, fontSize = size.roundToInt().sp,
                    lineHeight = (1.3f * style.lineHeightPercent / 100).em)
            }
            Section("Terminal")
            Choice("Cursor", listOf("Bar", "Block", "Line"), style.cursor) { apply(style.copy(cursor = it)) }
            Link("Scrollback lines", style.history.toString()) { page = "history" }
            Choice("Resize terminal for keyboard", KeyboardResize.entries.map { it.name }, style.keyboardResize.ordinal) {
                apply(style.copy(keyboardResize = KeyboardResize.entries[it]))
            }
            Text(when (style.keyboardResize) {
                KeyboardResize.Off -> "Keep the terminal size fixed and scroll to show the cursor."
                KeyboardResize.Auto -> "Resize full-screen apps like Vim. In a shell, scroll to show the cursor."
                KeyboardResize.Always -> "Fit every terminal above the keyboard."
            }, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Section("Input")
            Link("Gestures", "Swipes, taps and action wheel") { page = "gestures" }
            val primary = library.primaryKeyboard
            Choice("Primary keyboard", KeyboardBar.entries.map { it.label }, primary.ordinal) {
                model.keyboardBars(KeyboardBar.entries[it], library.secondaryEnabled)
            }
            Choice("Secondary keyboard", listOf(primary.other.label, "Off"), if (library.secondaryEnabled) 0 else 1) {
                model.keyboardBars(primary, it == 0)
            }
            if (library.secondaryEnabled) Text("Swipe down on the shortcut bar to switch keyboards.",
                Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Link("Custom keyboard", "Keys, shortcuts and terminal prefix") { page = "keyboard" }
            Link("Dictation languages", "Choose languages and download offline models") { page = "dictation" }
            Link("Snippets", when (val n = library.snippets.size) { 0 -> "None saved"; 1 -> "1 saved"; else -> "$n saved" }) {
                page = "snippets"
            }
            Section("Connections")
            Link("Background sessions", backgroundDescription(library.backgroundMinutes)) { page = "background" }
            Section("Security")
            Link("SSH keys", when (val n = library.keys.size) { 0 -> "None imported"; 1 -> "1 key"; else -> "$n keys" }) {
                page = "keys"
            }
            Link("Backup and restore", "Hosts and SSH keys") { page = "backup" }
            Section("About")
            ListItem(headlineContent = { Text("ChouTerm") }, supportingContent = { Text("Version $version") })
            Spacer(Modifier.height(16.dp))
        }
    }
    when (page) {
        "size" -> NumberDialog("Font size (sp)", style.size, fontSizes, listOf(10, 14, 18), { page = "" }) {
            size = it.toFloat()
            apply(style.copy(size = it))
        }
        "height" -> NumberDialog("Line height (%)", style.lineHeightPercent, lineHeights, listOf(100, 125, 150), { page = "" }) {
            apply(style.copy(lineHeightPercent = it))
        }
        "history" -> NumberDialog("Scrollback lines", style.history, scrollbackLines, listOf(1000, 10000, 50000), { page = "" }) {
            apply(style.copy(history = it))
        }
        "gestures" -> GestureSettings(library, model::gestures, model::wheel,
            hostColors[model.selected.collectAsState().value?.host?.color ?: 0]) { page = "" }
        "background" -> BackgroundDialog(library.backgroundMinutes, { page = "" }) {
            model.backgroundMinutes(it)
            page = ""
        }
        "keyboard" -> KeyboardEditor(library, model.selected.collectAsState().value?.host, model::keyboard) { page = "" }
        "dictation" -> DictationDialog(dismiss = { page = "" })
        "snippets" -> Snippets(library.snippets, model::snippets, null) { page = "" }
        "backup" -> BackupPage(model, library, saveFile) { page = "" }
        "keys" -> KeyList(model, library) { page = "" }
    }
    if (choosingFont) AlertDialog(onDismissRequest = { choosingFont = false }, title = { Text("Font") }, text = {
        Column {
            fonts.forEachIndexed { index, label ->
                val selected = style.systemFont == (index == 1)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton) {
                    apply(style.copy(systemFont = index == 1))
                    choosingFont = false
                }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, null)
                    Text(label, Modifier.padding(start = 16.dp))
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { choosingFont = false }) { Text("Cancel") } })
}

@Composable
private fun NumberDialog(title: String, initial: Int, range: IntRange, presets: List<Int>, dismiss: () -> Unit, save: (Int) -> Unit) {
    var input by rememberSaveable { mutableStateOf(initial.toString()) }
    val value = input.toIntOrNull()?.takeIf { it in range }
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(input, { if (it.all(Char::isDigit)) input = it },
                Modifier.fillMaxWidth(), label = { Text(title) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = value == null, supportingText = { Text("Enter ${range.first}–${range.last}") })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (preset in presets) {
                    FilterChip(value == preset, { input = preset.toString() }, { Text(preset.toString()) })
                }
            }
        }
    }, confirmButton = {
        Button(enabled = value != null, onClick = {
            value?.let(save)
            dismiss()
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

@Composable
private fun BackgroundDialog(initial: Int, dismiss: () -> Unit, save: (Int) -> Unit) {
    var mode by rememberSaveable { mutableIntStateOf(initial) }
    var minutes by rememberSaveable {
        mutableStateOf((if (initial > 0) initial else BackgroundSessions.DEFAULT_MINUTES).toString())
    }
    val value = if (mode > 0) minutes.toIntOrNull()?.takeIf { it > 0 } else mode
    AlertDialog(onDismissRequest = dismiss, title = { Text("Background sessions") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
            val options = listOf(BackgroundSessions.OFF to "Off", BackgroundSessions.DEFAULT_MINUTES to "Disconnect after",
                BackgroundSessions.UNLIMITED to "No time limit")
            for ((option, label) in options) {
                val checked = if (option > 0) mode > 0 else mode == option
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(checked, role = Role.RadioButton) { mode = option },
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(checked, null)
                    Text(label, Modifier.padding(start = 16.dp))
                }
                if (option > 0 && checked) OutlinedTextField(minutes,
                    { if (it.all(Char::isDigit)) minutes = it },
                    Modifier.padding(start = 36.dp).fillMaxWidth(), label = { Text("Minutes") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = value == null, supportingText = {
                        if (value == null) Text("Enter a positive number of minutes.")
                    })
            }
            Text(when (mode) {
                BackgroundSessions.OFF -> "Leaving ChouTerm disconnects all sessions, including when you open a file picker."
                BackgroundSessions.UNLIMITED -> "Sessions stay connected until you disconnect or the connection is lost."
                else -> "Returning to ChouTerm resets the timer for all sessions."
            }, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }, confirmButton = {
        Button(enabled = value != null, onClick = { value?.let(save) }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

@Composable
private fun Choice(title: String, options: List<String>, selected: Int, select: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, label ->
                SegmentedButton(index == selected, { select(index) }, SegmentedButtonDefaults.itemShape(index, options.size)) {
                    Text(label)
                }
            }
        }
    }
}

@Composable
private fun Link(title: String, detail: String, open: () -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(detail) },
        trailingContent = { Glyph(R.drawable.ic_chevron_right, null) }, modifier = Modifier.clickable(onClick = open))
}
