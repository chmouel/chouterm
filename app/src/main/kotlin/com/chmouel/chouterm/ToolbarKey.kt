package com.chmouel.chouterm

import org.json.JSONArray
import org.json.JSONObject

internal val modifierBits = mapOf("ctrl" to 2, "shift" to 1, "alt" to 4)
internal val shortcutKeys = ('a'..'z').map { it.toString() } + ('0'..'9').map { it.toString() } +
    "space" + keyCodes.keys + symbols.keys

internal data class KeyStep(val key: String, val mods: Int = 0) {
    private val modifiers get() = modifierBits.filterValues { mods and it != 0 }.keys
    fun json() = (modifiers + key).joinToString("+")
    val label get() = (modifiers.map { keyLabels.getValue(it) } +
        (keyLabels[key] ?: key.replaceFirstChar { it.uppercase() })).joinToString("+")

    companion object {
        fun parse(value: String): KeyStep {
            require(value.length <= 40) { "Shortcut step too long" }
            val parts = value.split('+')
            val mods = parts.dropLast(1)
            require(parts.last() in shortcutKeys && mods.all { it in modifierBits } && mods.distinct() == mods) {
                "Invalid shortcut step $value"
            }
            return KeyStep(parts.last(), mods.sumOf { modifierBits.getValue(it) })
        }
    }
}

internal sealed interface KeyAction {
    data class Control(val id: String) : KeyAction
    data class Herdr(val command: String) : KeyAction {
        val entry get() = herdrActions.getValue(command)
        val supportsSsh get() = entry.id in setOf("new_tab", "prev_tab", "next_tab", "goto")
    }
    data class Literal(val text: String) : KeyAction
    data class LinkedSnippet(val id: String, val sendEnter: Boolean? = null) : KeyAction {
        fun resolve(snippets: List<Snippet>) = snippets.find { it.id == id }
    }
    data class Shortcut(val steps: List<KeyStep>) : KeyAction
}

internal fun namedAction(id: String): KeyAction {
    require(id.length <= 64)
    val command = herdrActions.entries.find { it.value.id == id }
    if (command != null) return KeyAction.Herdr(command.key)
    require(id in keyLabels || (id.startsWith("prefix+") && id.length > 7)) { "Unknown key $id" }
    return KeyAction.Control(id)
}

internal fun sentAction(value: String): KeyAction {
    require(value.isNotEmpty() && value != "prefix+") { "Missing sequence" }
    return if (value.startsWith("prefix+")) KeyAction.Control(value) else KeyAction.Literal(value)
}

internal fun KeyAction.description(snippets: List<Snippet>): String = when (this) {
    is KeyAction.Control -> when (id) {
        "keyboard" -> "Toggle keyboard"
        "dictate" -> "Dictate message with offline voice input"
        "agent" -> "Agent shortcuts"
        "hints" -> "Hints"
        "git_changes" -> "Git Changes"
        "autocomplete" -> "Toggle suggestions"
        "esc" -> "Escape"
        "pgup" -> "Page up"
        "pgdn" -> "Page down"
        "prefix" -> "Terminal prefix or Herdr commands"
        else -> id.removePrefix("sym_").replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
    is KeyAction.Herdr -> entry.label
    is KeyAction.Literal -> "Send " + encodeKeys(text.take(64))
    is KeyAction.LinkedSnippet -> resolve(snippets)?.let { "Snippet · ${it.title}" } ?: "Missing snippet"
    is KeyAction.Shortcut -> steps.joinToString(" → ") { it.label }
}

internal data class ToolbarKey(val action: KeyAction, val label: String? = null, val icon: String? = null) {
    val control get() = (action as? KeyAction.Control)?.id
    fun missing(snippets: List<Snippet>) = action is KeyAction.LinkedSnippet && action.resolve(snippets) == null

    fun suggestedLabel(snippets: List<Snippet>): String = when (action) {
        is KeyAction.Control -> keyLabels[action.id] ?: action.id
        is KeyAction.Literal -> encodeKeys(action.text.take(64))
        is KeyAction.LinkedSnippet -> action.resolve(snippets)?.title ?: "Missing snippet"
        else -> action.description(snippets)
    }

    fun json(): Any {
        val data = JSONObject().put("label", label).put("icon", icon)
        return when (action) {
            is KeyAction.Control -> when {
                action.id.startsWith("prefix+") && (label != null || icon != null || action.id.length > 64) -> data.put("send", action.id)
                label == null && icon == null -> action.id
                else -> data.put("key", action.id)
            }
            is KeyAction.Herdr -> if (label == null && icon == null) action.entry.id else data.put("action", action.command)
            is KeyAction.Literal -> data.put(if (action.text.startsWith("prefix+")) "text" else "send", action.text)
            is KeyAction.LinkedSnippet -> data.put("snippet", action.id)
            is KeyAction.Shortcut -> data.put("shortcut", JSONArray(action.steps.map { it.json() }))
        }
    }
}
