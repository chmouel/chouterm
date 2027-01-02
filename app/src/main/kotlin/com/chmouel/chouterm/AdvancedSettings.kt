package com.chmouel.chouterm

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun AdvancedSettings(style: Appearance, save: (Appearance) -> Unit, library: Library,
    model: TerminalModel, editAgentShortcut: (AgentMark) -> Unit, dismiss: () -> Unit) {
    var dictation by rememberSaveable { mutableStateOf(false) }
    var agentList by rememberSaveable { mutableStateOf(false) }
    var hostId by rememberSaveable { mutableStateOf<String?>(null) }
    FullScreen(dismiss) {
        Page("Advanced", dismiss) {
            DisplaySettings(style, save)
            Section("Scrolling")
            Measurement("Scrollback", "lines", style.history, scrollbackLines, listOf(1000, 10000, 50000)) {
                save(style.copy(history = it))
            }
            Measurement("Scroll sensitivity", "%", style.scrollPercent, scrollSpeeds, listOf(50, 100, 200)) {
                save(style.copy(scrollPercent = it))
            }
            Toggle("Scroll to bottom on output", style.followOutput) { save(style.copy(followOutput = it)) }
            Section("Input")
            Link("Agent shortcuts", "Commands and keys for each detected agent") { agentList = true }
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
            Link("Dictation languages", "Choose languages and download offline models") { dictation = true }
            Choice("Resize terminal for keyboard", KeyboardResize.entries.map { it.name }, style.keyboardResize.ordinal) {
                save(style.copy(keyboardResize = KeyboardResize.entries[it]))
            }
            Text(when (style.keyboardResize) {
                KeyboardResize.Off -> "Keep the terminal size fixed and scroll to show the cursor."
                KeyboardResize.Auto -> "Resize full-screen apps like Vim. In a shell, scroll to show the cursor."
                KeyboardResize.Always -> "Fit every terminal above the keyboard."
            }, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Section("Clipboard")
            Toggle("Copy on selection", style.copyOnSelect) { save(style.copy(copyOnSelect = it)) }
            Choice("Confirm paste", listOf("Control characters", "Always"), if (style.confirmAll) 1 else 0) {
                save(style.copy(confirmAll = it == 1))
            }
            Section("Alerts")
            Choice("Terminal bell", Bell.entries.map { it.name }, style.bell.ordinal) { save(style.copy(bell = Bell.entries[it])) }
            if (library.hosts.isNotEmpty()) Section("Host appearance")
            for (host in library.hosts) {
                val mode = if (host.id in library.hostStyles) "Custom" else "Default"
                Link(host.name, "${host.user}@${host.endpoint} · $mode") { hostId = host.id }
            }
        }
    }
    if (agentList) FullScreen({ agentList = false }) {
        Page("Agent shortcuts", { agentList = false }) {
            Text("Customize the menu shown for each agent.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (agent in AgentMark.entries) {
                val config = library.agentShortcutsFor(agent)
                ListItem(headlineContent = { Text(agent.label) },
                    supportingContent = { Text(if (config == agent.defaultShortcuts()) "Default shortcuts" else "Custom shortcuts") },
                    leadingContent = { AgentIcon(agent, Modifier.size(24.dp)) },
                    trailingContent = { Glyph(R.drawable.ic_chevron_right, null) },
                    modifier = Modifier.clickable {
                        agentList = false
                        editAgentShortcut(agent)
                    })
            }
        }
    }
    if (dictation) DictationDialog(dismiss = { dictation = false })
    library.hosts.find { it.id == hostId }?.let { host ->
        val custom = library.hostStyles[host.id]
        FullScreen({ hostId = null }) {
            Page(host.name, { hostId = null }) {
                Toggle("Use custom appearance", custom != null) { model.hostStyle(host.id, if (it) style else null) }
                if (custom == null) TerminalPreview(style)
                else DisplaySettings(custom, { model.hostStyle(host.id, it) }, host = true)
            }
        }
    }
}

@Composable
private fun Toggle(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    ListItem(headlineContent = { Text(title) }, trailingContent = { Switch(checked, null) },
        modifier = Modifier.toggleable(checked, role = Role.Switch, onValueChange = change))
}

@Composable
private fun DisplaySettings(style: Appearance, save: (Appearance) -> Unit, host: Boolean = false) {
    var palette by rememberSaveable { mutableStateOf(false) }
    Section("Appearance")
    TerminalPreview(style)
    if (host) {
        Choice("Terminal theme", listOf("Dark", "Light"), if (style.light) 1 else 0) { save(style.copy(light = it == 1)) }
        Measurement("Font size", "sp", style.size, fontSizes, listOf(10, 14, 18)) { save(style.copy(size = it)) }
    }
    Choice("Font", listOf("JetBrains Mono", "System"), if (style.systemFont) 1 else 0) { save(style.copy(systemFont = it == 1)) }
    Link("Color palette", "Text, background and 16 ANSI colors") { palette = true }
    if (palette) Palette(style, save) { palette = false }
    Measurement("Line height", "%", style.lineHeightPercent, lineHeights, listOf(100, 125, 150)) {
        save(style.copy(lineHeightPercent = it))
    }
    Measurement("Character spacing", "dp", style.spacing, characterSpacing, listOf(0, 1, 2)) { save(style.copy(spacing = it)) }
    Measurement("Side padding", "dp", style.padding, sidePadding, listOf(0, 4, 12)) { save(style.copy(padding = it)) }
    Section("Cursor")
    Choice("Shape", listOf("Bar", "Block", "Line"), style.cursor) { save(style.copy(cursor = it)) }
    Toggle("Blink cursor", style.blink) { save(style.copy(blink = it)) }
    if (style.blink) Measurement("Blink interval", "ms", style.blinkMs, blinkIntervals, listOf(250, 500, 750)) {
        save(style.copy(blinkMs = it))
    }
}

@Composable
private fun Measurement(label: String, unit: String, value: Int, range: IntRange, presets: List<Int>, save: (Int) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    Link(label, if (unit == "%") "$value%" else "$value $unit") { editing = true }
    if (editing) NumberDialog("$label ($unit)", value, range, presets, { editing = false }, save)
}

private val ansi = listOf("Black", "Red", "Green", "Yellow", "Blue", "Magenta", "Cyan", "White")
private val colorNames = listOf("Text", "Background") + ansi + ansi.map { "Bright ${it.lowercase()}" }
// Ghostty's built-in ANSI colors, used only for the swatch preview.
private val ansiDefaults = listOf(0x1d1f21, 0xcc6666, 0xb5bd68, 0xf0c674, 0x81a2be, 0xb294bb, 0x8abeb7, 0xc5c8c6,
    0x666666, 0xd54e53, 0xb9ca4a, 0xe7c547, 0x7aa6da, 0xc397d8, 0x70c0b1, 0xeaeaea)

@Composable
private fun Palette(style: Appearance, save: (Appearance) -> Unit, dismiss: () -> Unit) {
    var editing by rememberSaveable { mutableIntStateOf(-1) }
    val defaults = listOf(style.foreground, style.background) + ansiDefaults
    fun hex(index: Int) = "#%06X".format(style.colors[index].takeIf { it >= 0 } ?: defaults[index])
    FullScreen(dismiss) {
        Page("Color palette", dismiss) {
            TerminalPreview(style)
            for ((index, name) in colorNames.withIndex()) {
                if (index == 2) Section("ANSI colors")
                if (index == 10) Section("Bright ANSI colors")
                val rgb = style.colors[index].takeIf { it >= 0 } ?: defaults[index]
                ListItem(headlineContent = { Text(name) }, supportingContent = { Text(hex(index)) },
                    leadingContent = { Surface(Modifier.size(32.dp), shape = MaterialTheme.shapes.small,
                        color = Color(rgb or 0xff000000.toInt()), border = ButtonDefaults.outlinedButtonBorder(enabled = true)) {} },
                    modifier = Modifier.clickable { editing = index })
            }
        }
    }
    if (editing >= 0) {
        var input by rememberSaveable(editing) { mutableStateOf(hex(editing)) }
        val digits = input.removePrefix("#")
        val rgb = digits.takeIf { it.length == 6 && it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' } }?.toIntOrNull(16)
        fun set(value: Int) {
            save(style.copy(colors = style.colors.toMutableList().apply { set(editing, value) }))
            editing = -1
        }
        AlertDialog(onDismissRequest = { editing = -1 }, title = { Text(colorNames[editing]) }, text = {
            Column {
                OutlinedTextField(input, { input = it }, singleLine = true, label = { Text("#RRGGBB") }, isError = rgb == null,
                    trailingIcon = { if (rgb != null) Surface(Modifier.size(24.dp), color = Color(rgb or 0xff000000.toInt())) {} })
                TextButton(onClick = { set(-1) }) { Text("Use default") }
            }
        }, confirmButton = {
            Button(enabled = rgb != null, onClick = { rgb?.let(::set) }) { Text("Save") }
        }, dismissButton = { TextButton(onClick = { editing = -1 }) { Text("Cancel") } })
    }
}
