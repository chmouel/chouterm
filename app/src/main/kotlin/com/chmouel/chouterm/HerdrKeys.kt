package com.chmouel.chouterm

import java.util.Locale

internal data class HerdrAction(val label: String, val id: String)

// Only expose commands that ChouTerm can handle in the current Core session.
internal val herdrActions = buildMap {
    put("mod.open:picker", HerdrAction("Jump to workspace, tab or agent", "goto"))
    put("space.prev", HerdrAction("Previous workspace", "prev_workspace"))
    put("space.next", HerdrAction("Next workspace", "next_workspace"))
    put("space.new", HerdrAction("New workspace", "new_workspace"))
    put("tab.prev", HerdrAction("Previous tab", "prev_tab"))
    put("tab.next", HerdrAction("Next tab", "next_tab"))
    put("tab.new", HerdrAction("New tab", "new_tab"))
    put("tab.move", HerdrAction("Move tab to workspace", "move_tab"))
    put("tab.close", HerdrAction("Close tab", "close_tab"))
    put("pane.next", HerdrAction("Next pane", "next_pane"))
    put("agent.prev", HerdrAction("Previous agent", "prev_agent"))
    put("agent.next", HerdrAction("Next agent", "next_agent"))
    put("agent.list", HerdrAction("Open agents", "agents"))
    put("terminal.search", HerdrAction("Search history", "search"))
    for (n in 1..9) {
        put("tab.select:$n", HerdrAction("Go to tab $n", "tab.select:$n"))
        put("space.select:$n", HerdrAction("Go to workspace $n", "space.select:$n"))
    }
}

internal val defaultBindings = mapOf(
    "prefix+k" to "space.prev", "prefix+j" to "space.next",
    "prefix+p" to "tab.prev", "prefix+space" to "tab.next", "prefix+c" to "tab.new",
    "prefix+o" to "pane.next", "prefix+i" to "agent.prev", "prefix+enter" to "agent.next",
    "prefix+h" to "mod.open:picker", "prefix+m" to "tab.move",
)

internal val bindingKey = Regex("""prefix\+(shift-[a-z]|[a-z0-9\p{Punct}]|space|enter)""")

internal fun prefixBinding(key: String) = "prefix+" + when (key) {
    " " -> "space"
    "\n", "\r" -> "enter"
    else -> if (key.singleOrNull()?.isUpperCase() == true) "shift-" + key.lowercase(Locale.ROOT) else key
}

internal fun matchingActions(query: String, bindings: Map<String, String>, layout: CoreLayout?): List<String> {
    val words = query.lowercase(Locale.ROOT).trim().split(Regex("\\s+"))
    return herdrActions.filter { (name, action) ->
        val n = name.substringAfter(':', "").toIntOrNull()
        if (layout != null && n != null) {
            val count = if (name.startsWith("tab.")) layout.tabs.size else layout.spaces.size
            if (n > count) return@filter false
        }
        val text = (action.label + " " + name).lowercase(Locale.ROOT)
        words.all { it in text } || bindings[prefixBinding(query)] == name
    }.keys.toList()
}
