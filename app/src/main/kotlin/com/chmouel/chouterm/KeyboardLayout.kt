package com.chmouel.chouterm

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.util.UUID

internal enum class KeySize(val label: String, val height: Int, val width: Int, val pad: Int,
    val radius: Int, val font: Float, val symbol: Int) {
    Minimal("Min", 24, 28, 5, 6, 10.5f, 13),
    Compact("S", 28, 32, 6, 7, 11f, 14),
    Normal("M", 32, 36, 8, 8, 12f, 15),
    Large("L", 38, 44, 10, 9, 13.5f, 17),
}

internal val symbols = listOf("pipe", "tilde", "slash", "dash", "underscore", "equals", "plus", "backslash",
    "squote", "dquote", "semicolon", "colon", "bang", "question", "at", "hash", "dollar", "percent", "caret",
    "amp", "star", "lparen", "rparen", "lbracket", "rbracket", "lbrace", "rbrace", "lt", "gt", "backtick")
    .map { "sym_$it" }.zip("|~/-_=+\\'\";:!?@#\$%^&*()[]{}<>\u0060".map { it.toString() }).toMap()

internal val keyCodes = mapOf("esc" to 120, "tab" to 64, "enter" to 58, "backspace" to 53,
    "home" to 71, "end" to 69, "pgup" to 74, "pgdn" to 73, "arrow_left" to 76,
    "arrow_down" to 75, "arrow_up" to 78, "arrow_right" to 77, "insert" to 72, "delete" to 68) +
    (1..12).associate { "f$it" to 120 + it }

internal val keyLabels = mapOf("keyboard" to "⌨", "dictate" to "Mic", "agent" to "Agent", "hints" to "Hints", "git_changes" to "Git", "esc" to "Esc", "tab" to "Tab", "enter" to "↵",
    "ctrl" to "Ctrl", "shift" to "Shift", "alt" to "Alt", "paste" to "Paste", "pasteboard" to "Pasteboard", "autocomplete" to "Lock",
    "snippets" to "✂", "copy_output" to "Out", "backspace" to "⌫", "home" to "Home", "end" to "End",
    "arrow_up" to "↑", "arrow_down" to "↓", "arrow_left" to "←", "arrow_right" to "→",
    "pgup" to "PgUp", "pgdn" to "PgDn", "insert" to "Ins", "delete" to "Del", "prefix" to "Prefix", "spacer" to "Spacer") +
    (1..12).associate { "f$it" to "F$it" } + symbols

internal data class KeyboardLayout(
    val rows: List<List<ToolbarKey>>,
    val size: KeySize = KeySize.Normal,
    val prefix: String = "ctrl+b",
    val bindings: Map<String, String> = defaultBindings,
) {
    fun json() = rows.joinToString(",\n  ", "[\n  ", "\n]") { row -> JSONArray(row.map { it.json() }).toString() }

    fun configJson(): String {
        val config = "{\n  \"prefix\": " + JSONObject.quote(prefix)
        val rows = ",\n  \"rows\": " + json() + "\n}"
        val keys = ",\n  \"bindings\": " + JSONObject(bindings).toString(2).replace("\n", "\n  ")
        val sizing = ",\n  \"size\": " + JSONObject.quote(size.name)
        val includeKeys = bindings != defaultBindings || config.length + sizing.length + keys.length + rows.length <= 65536
        val body = if (includeKeys) keys + rows else rows
        // Previously saved layouts may already use the full limit. Hosts also stores the size separately.
        return if (config.length + sizing.length + body.length <= 65536) config + sizing + body else config + body
    }

    fun columns() = List(maxOf(rows[0].size, rows[1].size)) { rows[0].getOrNull(it) to rows[1].getOrNull(it) }

    companion object {
        val defaultWithoutMic = KeyboardLayout(listOf(
            "keyboard esc tab shift sym_slash sym_dash autocomplete home arrow_up end".split(" ").map { ToolbarKey(namedAction(it)) } +
                listOf(ToolbarKey(KeyAction.Literal("\u0004"), "^D"), ToolbarKey(namedAction("backspace")), ToolbarKey(namedAction("alt"))),
            "enter ctrl new_tab prev_tab next_tab prefix goto arrow_left arrow_down arrow_right".split(" ").map { ToolbarKey(namedAction(it)) } +
                listOf(ToolbarKey(KeyAction.Literal("\u0003"), "^C"), ToolbarKey(namedAction("snippets")), ToolbarKey(namedAction("paste"))),
        ))

        val default = defaultWithoutMic.copy(rows = defaultWithoutMic.rows.map { row ->
            if (row.none { it.control == "autocomplete" }) row else row.map {
                if (it.control == "autocomplete") ToolbarKey(namedAction("dictate")) else it
            } + ToolbarKey(namedAction("autocomplete"))
        })

        val sshDefault = default.copy(rows = default.rows.map { row ->
            row.map { key ->
                if ((key.action as? KeyAction.Herdr)?.entry?.id == "prefix") ToolbarKey(namedAction("search")) else key
            }
        })

        fun parse(json: String, size: KeySize = KeySize.Normal, prefix: String = "ctrl+b"): KeyboardLayout {
            require(json.length <= 65536) { "Layout exceeds 64 KiB" }
            var resolved = prefix
            var keySize = size
            var bindings = defaultBindings
            val rows = JsonReader(StringReader(json)).use { reader ->
                val result = if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                    reader.beginObject()
                    var keys: List<List<ToolbarKey>>? = null
                    val seen = mutableSetOf<String>()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        require(seen.add(name)) { "Duplicate field $name" }
                        when (name) {
                            "prefix" -> {
                                require(reader.peek() == JsonToken.STRING) { "Prefix must be a string" }
                                resolved = reader.nextString()
                            }
                            "size" -> keySize = KeySize.valueOf(reader.nextString())
                            "bindings" -> bindings = readBindings(reader)
                            "rows" -> keys = readRows(reader)
                            else -> error("Unknown field $name")
                        }
                    }
                    reader.endObject()
                    requireNotNull(keys) { "Missing rows" }
                } else readRows(reader)
                require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected text after layout" }
                result
            }
            require(resolved.isNotEmpty() && resolved.length <= 32) { "Enter a prefix of 1–32 characters" }
            prefixBytes(resolved)
            val layout = KeyboardLayout(rows, keySize, resolved, bindings)
            require(layout.configJson().length <= 65536) { "Encoded layout exceeds 64 KiB" }
            return layout
        }

        private fun readBindings(reader: JsonReader) = buildMap {
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(bindingKey.matches(key) && key !in this) { "Invalid or duplicate shortcut $key" }
                require(reader.peek() == JsonToken.STRING) { "Expected a Herdr action for $key" }
                val action = reader.nextString()
                require(action in herdrActions) { "Unsupported Herdr action $action" }
                put(key, action)
            }
            reader.endObject()
        }

        private fun readKey(reader: JsonReader): ToolbarKey {
            if (reader.peek() == JsonToken.STRING) return ToolbarKey(namedAction(reader.nextString()))
            reader.beginObject()
            var label: String? = null
            var icon: String? = null
            var action: KeyAction? = null
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (name == "shortcut") {
                    require(action == null) { "Expected one action" }
                    reader.beginArray()
                    val steps = mutableListOf<KeyStep>()
                    while (reader.hasNext()) {
                        require(reader.peek() == JsonToken.STRING && steps.size < 64) { "Expected up to 64 shortcut steps" }
                        steps.add(KeyStep.parse(reader.nextString()))
                    }
                    reader.endArray()
                    require(steps.isNotEmpty()) { "Empty shortcut" }
                    action = KeyAction.Shortcut(steps)
                    continue
                }
                require(reader.peek() == JsonToken.STRING) { "Expected a string for $name" }
                val value = reader.nextString()
                when (name) {
                    "label" -> {
                        require(label == null && icon == null && value.isNotBlank() && value.length <= 64) { "Invalid or duplicate label" }
                        label = value
                    }
                    "icon" -> {
                        require(icon == null && label == null && value in keyboardIcons) { "Invalid or duplicate icon" }
                        icon = value
                    }
                    else -> {
                        require(action == null && value.isNotEmpty()) { "Expected one action" }
                        action = when (name) {
                            "key" -> namedAction(value)
                            "send" -> sentAction(value)
                            "text" -> KeyAction.Literal(value)
                            "snippet" -> KeyAction.LinkedSnippet(value)
                            "action" -> {
                                require(value in herdrActions) { "Unsupported Herdr action $value" }
                                KeyAction.Herdr(value)
                            }
                            else -> throw IllegalArgumentException("Unknown field $name")
                        }
                    }
                }
            }
            reader.endObject()
            return ToolbarKey(requireNotNull(action) { "Missing action" }, label, icon)
        }

        private fun readRows(reader: JsonReader): List<List<ToolbarKey>> {
            reader.beginArray()
            val parsed = List(2) { row ->
                require(reader.peek() == JsonToken.BEGIN_ARRAY) { "Expected two rows of keys" }
                reader.beginArray()
                val keys = mutableListOf<ToolbarKey>()
                while (reader.hasNext()) {
                    val where = "Row ${row + 1}, key ${keys.size + 1}"
                    require(keys.size < 100) { "Up to 100 keys per row" }
                    try {
                        keys.add(readKey(reader))
                    } catch (e: IllegalArgumentException) {
                        throw IllegalArgumentException("$where — ${e.message}", e)
                    }
                }
                reader.endArray()
                keys.toList()
            }
            require(!reader.hasNext()) { "Expected exactly two rows" }
            reader.endArray()
            return parsed
        }
    }
}

internal fun decodeKeys(text: String) = Regex("""\\(u[0-9a-fA-F]{4}|x[0-9a-fA-F]{2}|[rnt\\])""").replace(text) {
    when (val code = it.groupValues[1]) {
        "r" -> "\r"
        "n" -> "\n"
        "t" -> "\t"
        "\\" -> "\\"
        else -> code.drop(1).toInt(16).toChar().toString()
    }
}

internal fun encodeKeys(text: String) = buildString {
    for (c in text) append(when (c) {
        '\\' -> "\\\\"
        '\r' -> "\\r"
        '\n' -> "\\n"
        '\t' -> "\\t"
        else -> if (c.isISOControl()) "\\u" + c.code.toString(16).padStart(4, '0') else c.toString()
    })
}

internal data class Snippet(val id: String = UUID.randomUUID().toString(), val title: String = "",
    val command: String = "", val sendEnter: Boolean = true) {
    fun payload(): String {
        val normalized = command.replace("\r\n", "\r").replace('\n', '\r')
        return if (sendEnter && !normalized.endsWith('\r')) normalized + "\r" else normalized
    }
}

internal fun prefixSequence(value: String, prefix: String): String {
    if (!value.startsWith("prefix+")) return value
    val suffix = value.removePrefix("prefix+")
    return prefixBytes(prefix) + when (suffix) {
        "enter" -> "\r"
        "space" -> " "
        "tab" -> "\t"
        "esc" -> "\u001b"
        else -> suffix
    }
}

internal fun prefixBytes(prefix: String): String {
    if (prefix.startsWith("ctrl+", ignoreCase = true)) {
        val key = prefix.drop(5).uppercase()
        require(key.length == 1 && key[0] in '@'..'_') { "Use ctrl+a through ctrl+z or a literal sequence" }
        return (key[0].code and 31).toChar().toString()
    }
    return prefix
}
