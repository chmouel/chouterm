package com.chmouel.chouterm

import org.json.JSONObject

internal data class CorePane(val id: String, val terminal: String, val title: String, val created: Long)
internal data class CoreTab(val id: String, val title: String, val panes: List<CorePane>)

internal data class CoreFocus(val space: String, val tab: String, val pane: String, val terminal: String, val created: Long) {
    fun encode(): String = JSONObject().put("space", space).put("tab", tab)
        .put("pane", pane).put("terminal", terminal).put("created", created).toString()
}

internal data class CoreLayout(
    val space: String,
    val version: Long,
    val shared: Boolean,
    val tabs: List<CoreTab>,
    val focus: CoreFocus?,
    val channel: Long,
    val notice: String?,
) {
    fun target(tab: CoreTab, pane: CorePane) = CoreFocus(space, tab.id, pane.id, pane.terminal, pane.created)

    companion object {
        fun decode(packet: ByteArray): CoreLayout {
            val root = JSONObject(packet.decodeToString(1))
            val layout = root.getJSONObject("layout")
            val items = layout.getJSONArray("tabs")
            val tabs = List(items.length()) { index ->
                val tab = items.getJSONObject(index)
                val panes = tab.getJSONArray("panes")
                CoreTab(tab.getString("id"), tab.getString("title"), List(panes.length()) {
                    val pane = panes.getJSONObject(it)
                    CorePane(pane.getString("id"), pane.getString("terminal"), pane.getString("title"), pane.getLong("created"))
                })
            }
            val focus = root.optJSONObject("focus")?.let {
                CoreFocus(it.getString("space"), it.getString("tab"), it.getString("pane"), it.getString("terminal"), it.getLong("created"))
            }
            return CoreLayout(layout.getString("space"), layout.getLong("version"), layout.getBoolean("shared"),
                tabs, focus, root.getLong("channel"), root.optString("notice").takeUnless { root.isNull("notice") })
        }
    }
}
