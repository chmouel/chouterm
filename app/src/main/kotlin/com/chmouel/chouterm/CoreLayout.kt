package com.chmouel.chouterm

import org.json.JSONObject

internal data class CoreAlert(
    val terminal: String,
    val created: Long,
    val kind: String,
    val title: String,
    val message: String,
) {
    val source get() = if (kind == "terminal") AlertSource.Terminal else AlertSource.Agent
    val body get() = message.ifEmpty {
        when (kind) {
            "blocked" -> "Agent needs attention"
            "done" -> "Agent finished"
            else -> ""
        }
    }
}

internal data class CoreDelivery(val nonce: String, val reason: String) {
    val sent get() = reason == "sent"
}

internal data class CorePacket(
    val layout: CoreLayout,
    val alerts: List<CoreAlert>,
    val deliveries: List<CoreDelivery> = emptyList(),
)

internal data class CorePane(val id: String, val terminal: String, val title: String, val created: Long,
    val agent: String?, val status: String, val cwd: String?) {
    val attention get() = status == "blocked" || status == "done"
}

internal data class CoreTab(val id: String, val title: String, val panes: List<CorePane>)

internal data class CoreFocus(val space: String, val tab: String, val pane: String, val terminal: String, val created: Long) {
    fun json() = JSONObject().put("space", space).put("tab", tab)
        .put("pane", pane).put("terminal", terminal).put("created", created)
    fun encode(): String = json().toString()
}

internal data class Destination(val focus: CoreFocus, val workspace: String, val tab: CoreTab, val pane: CorePane) {
    fun matches(query: String) = listOf(workspace, tab.title, pane.title, pane.agent.orEmpty())
        .any { it.contains(query, ignoreCase = true) }
}

internal data class CoreSpace(val id: String, val title: String, val shared: Boolean, val tabs: List<CoreTab>,
    val folder: String? = null) {
    val destinations = tabs.flatMap { tab ->
        tab.panes.map { pane ->
            Destination(CoreFocus(id, tab.id, pane.id, pane.terminal, pane.created), title, tab, pane)
        }
    }

    fun resume(last: CoreFocus?) = destinations.find { it.focus == last } ?: destinations.first()
}

internal data class CoreLayout(
    val space: String,
    val version: Long,
    val spaces: List<CoreSpace>,
    val focus: CoreFocus?,
    val channel: Long,
    val notice: String?,
    val idle: List<Long> = emptyList(),
    private val emptySpaces: List<CoreSpace> = emptyList(),
    val canCreateWorkspace: Boolean = false,
) {
    fun workspaceNames() = (spaces + emptySpaces).mapTo(mutableSetOf()) { it.title.lowercase() }
    val current = spaces.find { it.id == space }
    val tabs get() = current?.tabs.orEmpty()
    val shared get() = current?.shared == true

    val agents get() = spaces.flatMap { space -> space.destinations.filter { it.pane.agent != null } }

    val moveTargets = if (shared) (spaces + emptySpaces).filter { it.shared && it.id != space } else emptyList()

    fun sameActionSource(other: CoreLayout?) = other != null && channel == other.channel &&
        version == other.version && space == other.space && focus == other.focus && shared == other.shared &&
        canCreateWorkspace == other.canCreateWorkspace
    fun target(tab: CoreTab, pane: CorePane) = CoreFocus(space, tab.id, pane.id, pane.terminal, pane.created)

    fun tabPane(tab: CoreTab, last: CoreFocus?): CorePane {
        val selected = focus?.takeIf { it.tab == tab.id } ?: last
        return tab.panes.find { target(tab, it) == selected } ?: tab.panes.first()
    }

    fun confirmedTab(requested: CoreTab): CoreTab? {
        if (!shared || focus == null) return null
        val tab = tabs.singleOrNull { it.id == requested.id } ?: return null
        return tab.takeIf {
            it.panes.map { pane -> target(tab, pane) } == requested.panes.map { pane -> target(requested, pane) }
        }
    }

    fun nextAgent(step: Int): CoreFocus? {
        val all = spaces.flatMap { it.destinations }
        val index = all.indexOfFirst { it.focus == focus }
        if (index < 0) return null
        for (i in 1 until all.size) {
            val item = all[Math.floorMod(index + i * step, all.size)]
            if (item.pane.agent != null) return item.focus
        }
        return null
    }

    fun resolveTerminal(terminal: String, created: Long): Destination? =
        spaces.asSequence()
            .flatMap { it.destinations.asSequence() }
            .firstOrNull { it.pane.terminal == terminal && it.pane.created == created }

    companion object {
        private fun JSONObject.items(name: String): List<JSONObject> {
            val array = getJSONArray(name)
            return List(array.length()) { array.getJSONObject(it) }
        }

        fun decode(packet: ByteArray): CoreLayout = decodePacket(packet).layout

        fun decodePacket(packet: ByteArray): CorePacket {
            val root = JSONObject(packet.decodeToString(1))
            val layout = root.getJSONObject("layout")
            val spaces = layout.items("spaces").map { space ->
                val tabs = space.items("tabs").map { tab ->
                    CoreTab(tab.getString("id"), tab.getString("title"), tab.items("panes").map { pane ->
                        CorePane(pane.getString("id"), pane.getString("terminal"), pane.getString("title"),
                            pane.getLong("created"), pane.optString("agent").takeUnless { pane.isNull("agent") },
                            pane.getString("status"), pane.optString("cwd").takeUnless { pane.isNull("cwd") }?.let(::directoryPath))
                    })
                }
                CoreSpace(space.getString("id"), space.getString("title").ifBlank { "Workspace" },
                    space.getBoolean("shared"), tabs, space.optString("folder").let(::directoryPath))
            }
            val focus = root.optJSONObject("focus")?.let {
                CoreFocus(it.getString("space"), it.getString("tab"), it.getString("pane"), it.getString("terminal"), it.getLong("created"))
            }
            val idle = root.getJSONArray("idle")
            val (live, empty) = spaces.partition { it.tabs.isNotEmpty() }
            val coreLayout = CoreLayout(layout.getString("space"), layout.getLong("version"), live,
                focus, root.getLong("channel"), root.optString("notice").takeUnless { root.isNull("notice") },
                List(idle.length()) { idle.getLong(it) }, empty, root.getBoolean("canCreateWorkspace"))
            val alertsArray = root.optJSONArray("alerts")
            val alerts = if (alertsArray == null) emptyList() else List(alertsArray.length()) { i ->
                val item = alertsArray.getJSONObject(i)
                CoreAlert(
                    terminal = item.getString("terminal"),
                    created = item.getLong("created"),
                    kind = item.getString("kind"),
                    title = item.optString("title"),
                    message = item.optString("message"),
                )
            }
            val deliveriesArray = root.optJSONArray("deliveries")
            val deliveries = if (deliveriesArray == null) emptyList() else List(deliveriesArray.length()) { i ->
                val item = deliveriesArray.getJSONObject(i)
                CoreDelivery(item.getString("nonce"), item.getString("reason"))
            }
            return CorePacket(coreLayout, alerts, deliveries)
        }
    }
}
