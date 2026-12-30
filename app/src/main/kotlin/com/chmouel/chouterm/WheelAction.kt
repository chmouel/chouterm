package com.chmouel.chouterm

internal enum class WheelAction(val label: String, val icon: String) {
    NewTab("New tab", "M7 3H17Q21 3 21 7V17Q21 21 17 21H7Q3 21 3 17V7Q3 3 7 3Z M8 12H16 M12 8V16"),
    Workspaces("Workspaces", stack),
    Search("Search", search),
    CopyOutput("Copy output", "M6 7H14Q17 7 17 10V19Q17 22 14 22H6Q3 22 3 19V10Q3 7 6 7Z " +
        "M7 7V5Q7 2 10 2H18Q21 2 21 5V14Q21 17 18 17H17"),
    Upload("Upload", "M12 15V3 M7 8L12 3L17 8 M3 14V17Q3 21 7 21H17Q21 21 21 17V14"),
    Hosts("Hosts", "M5 3H19Q22 3 22 6V8Q22 11 19 11H5Q2 11 2 8V6Q2 3 5 3Z M6 7H6.1 M18 7H18.1 " +
        "M5 14H19Q22 14 22 17V18Q22 21 19 21H5Q2 21 2 18V17Q2 14 5 14Z M6 17.5H6.1 M18 17.5H18.1"),
    Keyboard("Keyboard", keyboardIcon),
    Snippets("Snippets", keyIcon("snippets")!!),
    NextTab("Next tab", keyIcon("next_tab")!!),
    NextPane("Next pane", keyIcon("next_pane")!!),
    NextAgent("Next agent", keyIcon("next_agent")!!),
    Commands("Commands", keyIcon("prefix")!!);

    fun label(ssh: Boolean) = if (ssh && this == NewTab) "New shell" else label

    fun available(layout: CoreLayout?, shellCount: Int, uploading: Boolean) = when (this) {
        NewTab -> layout == null || layout.shared
        Upload -> !uploading
        NextTab -> (layout?.tabs?.size ?: shellCount) > 1
        NextPane -> layout != null && layout.tabs.any { it.id == layout.focus?.tab && it.panes.size > 1 }
        NextAgent -> layout?.nextAgent(1) != null
        Commands -> layout != null
        else -> true
    }
}

internal val defaultWheel = listOf(WheelAction.NewTab, WheelAction.Workspaces, WheelAction.Search,
    WheelAction.CopyOutput, WheelAction.Upload, WheelAction.Hosts)
