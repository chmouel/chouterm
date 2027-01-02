package com.chmouel.chouterm

import org.json.JSONObject

internal enum class WheelBuiltin(val label: String, val icon: String) {
    NewTab("New tab", "M7 3H17Q21 3 21 7V17Q21 21 17 21H7Q3 21 3 17V7Q3 3 7 3Z M8 12H16 M12 8V16"),
    Workspaces("Workspaces", stack),
    NewWorkspace("New workspace", keyIcon("new_workspace")!!),
    Search("Search", search),
    CopyOutput("Copy output", "M6 7H14Q17 7 17 10V19Q17 22 14 22H6Q3 22 3 19V10Q3 7 6 7Z " +
        "M7 7V5Q7 2 10 2H18Q21 2 21 5V14Q21 17 18 17H17"),
    Upload("Upload", "M12 15V3 M7 8L12 3L17 8 M3 14V17Q3 21 7 21H17Q21 21 21 17V14"),
    Hosts("Hosts", "M5 3H19Q22 3 22 6V8Q22 11 19 11H5Q2 11 2 8V6Q2 3 5 3Z M6 7H6.1 M18 7H18.1 " +
        "M5 14H19Q22 14 22 17V18Q22 21 19 21H5Q2 21 2 18V17Q2 14 5 14Z M6 17.5H6.1 M18 17.5H18.1"),
    Keyboard("Keyboard", keyboardIcon),
    Dictate("Dictate", keyIcon("dictate")!!),
    Snippets("Snippets", keyIcon("snippets")!!),
    NextTab("Next tab", keyIcon("next_tab")!!),
    NextPane("Next pane", keyIcon("next_pane")!!),
    NextAgent("Next agent", keyIcon("next_agent")!!),
    Agents("Agents", keyIcon("agents")!!),
    Commands("Commands", keyIcon("prefix")!!),
    GitChanges("Git Changes", keyIcon("branch")!!),
    Hints("Hints", keyIcon("hints")!!);

    fun label(ssh: Boolean) = if (ssh && this == NewTab) "New shell" else label

    fun available(layout: CoreLayout?, shellCount: Int, uploading: Boolean) = when (this) {
        NewTab -> layout == null || layout.shared
        NewWorkspace -> layout?.canCreateWorkspace == true
        Upload -> !uploading
        NextTab -> (layout?.tabs?.size ?: shellCount) > 1
        NextPane -> layout != null && layout.tabs.any { it.id == layout.focus?.tab && it.panes.size > 1 }
        NextAgent -> layout?.nextAgent(1) != null
        Agents -> layout != null
        Commands -> layout != null
        else -> true
    }
}

internal data class WheelAction(val builtin: WheelBuiltin? = null, val key: ToolbarKey? = null) {
    init { require((builtin == null) != (key == null)) }
    val label get() = builtin?.label ?: key?.let { it.label ?: it.action.description(emptyList()) } ?: ""
    val icon get() = builtin?.icon ?: key?.icon?.let(::keyIcon) ?: key?.action?.suggestedIcon()?.let(::keyIcon)
        ?: key?.action?.let { when (it) {
            is KeyAction.Literal -> keyIcon("text")
            is KeyAction.Shortcut -> keyIcon("shortcut")
            is KeyAction.LinkedSnippet -> keyIcon("snippets")
            else -> null
        } } ?: keyIcon("text")!!
    fun label(ssh: Boolean) = builtin?.label(ssh) ?: label
    fun displayLabel(ssh: Boolean, snippets: List<Snippet>) = builtin?.label(ssh)
        ?: key?.label ?: key?.action?.description(snippets).orEmpty()
    fun available(layout: CoreLayout?, shellCount: Int, uploading: Boolean) =
        when {
            builtin != null -> builtin.available(layout, shellCount, uploading)
            key?.control == "agent" -> layout?.focusedAgent != null
            key?.action is KeyAction.Herdr -> layout != null || key.action.supportsSsh
            else -> true
        }

    companion object {
        val NewTab = WheelAction(WheelBuiltin.NewTab)
        val Workspaces = WheelAction(WheelBuiltin.Workspaces)
        val NewWorkspace = WheelAction(WheelBuiltin.NewWorkspace)
        val Search = WheelAction(WheelBuiltin.Search)
        val CopyOutput = WheelAction(WheelBuiltin.CopyOutput)
        val Upload = WheelAction(WheelBuiltin.Upload)
        val Hosts = WheelAction(WheelBuiltin.Hosts)
        val Keyboard = WheelAction(WheelBuiltin.Keyboard)
        val Dictate = WheelAction(WheelBuiltin.Dictate)
        val Snippets = WheelAction(WheelBuiltin.Snippets)
        val NextTab = WheelAction(WheelBuiltin.NextTab)
        val NextPane = WheelAction(WheelBuiltin.NextPane)
        val NextAgent = WheelAction(WheelBuiltin.NextAgent)
        val Agents = WheelAction(WheelBuiltin.Agents)
        val Commands = WheelAction(WheelBuiltin.Commands)
        val Hints = WheelAction(WheelBuiltin.Hints)
    }
}

internal fun wheelActionJson(action: WheelAction): Any = action.builtin?.name ?: JSONObject().put("key", action.key!!.json())

internal fun parseWheelAction(value: Any?, fallback: WheelAction): WheelAction = try {
    when (value) {
        is String -> WheelBuiltin.entries.find { it.name == value }?.let { WheelAction(it) } ?: fallback
        is JSONObject -> {
            val raw = value.get("key")
            val item = if (raw is String) ToolbarKey(namedAction(raw)) else {
                val data = raw as JSONObject
                val label = data.optString("label").takeIf { data.has("label") }
                val icon = data.optString("icon").takeIf { data.has("icon") }
                val action = when {
                    data.has("shortcut") -> KeyAction.Shortcut((data.getJSONArray("shortcut").let { arr ->
                        List(arr.length()) { KeyStep.parse(arr.getString(it)) }
                    }).also { require(it.isNotEmpty()) })
                    data.has("key") -> namedAction(data.getString("key"))
                    data.has("send") -> sentAction(data.getString("send"))
                    data.has("text") -> KeyAction.Literal(data.getString("text"))
                    data.has("snippet") -> KeyAction.LinkedSnippet(data.getString("snippet"))
                    data.has("action") -> KeyAction.Herdr(data.getString("action"))
                    else -> error("Missing action")
                }
                ToolbarKey(action, label, icon)
            }
            WheelAction(key = item)
        }
        else -> fallback
    }
} catch (_: Exception) { fallback }

internal val previousDefaultWheel = listOf(WheelAction.NewTab, WheelAction.Workspaces, WheelAction(WheelBuiltin.GitChanges),
    WheelAction.CopyOutput, WheelAction.Upload, WheelAction.Hosts)

internal val defaultWheel = listOf(WheelAction.NewTab, WheelAction.Workspaces, WheelAction.NewWorkspace, WheelAction(WheelBuiltin.GitChanges),
    WheelAction.CopyOutput, WheelAction.Upload, WheelAction.Hosts)

internal val sshDefaultWheel = listOf(WheelAction.NewTab, WheelAction.Keyboard, WheelAction(WheelBuiltin.GitChanges),
    WheelAction.CopyOutput, WheelAction.Upload, WheelAction.Hosts)

internal fun wheelFor(host: Profile, wheel: List<WheelAction>) =
    if (!host.core && wheel == defaultWheel) sshDefaultWheel else wheel
