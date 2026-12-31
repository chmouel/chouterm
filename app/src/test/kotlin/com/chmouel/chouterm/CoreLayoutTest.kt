package com.chmouel.chouterm

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CoreLayoutTest {
    private val packet = """
        {"idle":[],"canCreateWorkspace":true,"channel":9,"focus":{"space":"a","tab":"tests","pane":"one","terminal":"t1","created":3},
        "layout":{"space":"a","version":4,"spaces":[
          {"id":"empty","title":"Empty","shared":true,"tabs":[]},
          {"id":"a","title":"Work","shared":true,"tabs":[{"id":"tests","title":"Tests","panes":[
            {"id":"one","title":"pytest","terminal":"t1","created":3,"agent":null,"status":"unknown","cwd":"/code"},
            {"id":"two","title":"Review","terminal":"t2","created":1,"agent":"codex","status":"working","cwd":"/my repo"}]}]},
          {"id":"b","title":"Personal","shared":false,"tabs":[{"id":"docs","title":"Notes","panes":[
            {"id":"three","title":"Draft","terminal":"t3","created":8,"agent":"claude","status":"blocked","cwd":null}]}]}
        ]}}
    """.trimIndent()
    private val layout = CoreLayout.decode(byteArrayOf(0) + packet.toByteArray())

    @Test fun agentsSpanEveryWorkspaceAndDeliveriesDecode() {
        assertEquals(listOf("t2", "t3"), layout.agents.map { it.pane.terminal })
        assertEquals(listOf("Work", "Personal"), layout.agents.map { it.workspace })
        assertTrue(CoreLayout.decodePacket(byteArrayOf(0) + packet.toByteArray()).deliveries.isEmpty())
        val withOutcome = packet.removeSuffix("}") +
            ""","deliveries":[{"nonce":"n1","ok":true,"reason":"sent"},{"nonce":"n2","ok":false,"reason":"blocked"}]}"""
        val deliveries = CoreLayout.decodePacket(byteArrayOf(0) + withOutcome.toByteArray()).deliveries
        assertEquals(listOf(CoreDelivery("n1", "sent"), CoreDelivery("n2", "blocked")), deliveries)
        assertEquals(listOf(true, false), deliveries.map { it.sent })
    }

    @Test fun deliveryOnlyTargetsALiveAgentOnAHerdrHost() {
        val host = Profile("Test", "demo", 22, "user", 0, backend = Backend.Herdr)
        val session = TerminalSession(host)
        session.layout.value = layout
        val agent = layout.agents.first().focus
        assertNull(session.deliver(agent, "hello"))
        session.state.value = ShellState.Active
        assertTrue(session.canDeliver)
        assertEquals(listOf("t2", "t3"), session.agentTargets().map { it.pane.terminal })
        assertNull(session.deliver(layout.focus!!, "hello"))
        assertNull(session.deliver(agent.copy(created = 99), "hello"))
        assertNull(session.deliver(agent, ""))
        val rex = TerminalSession(host.copy(backend = Backend.Rex))
        rex.layout.value = layout
        rex.state.value = ShellState.Active
        assertTrue(rex.agentTargets().isEmpty())
        assertNull(rex.deliver(agent, "hello"))
    }

    @Test fun onlyNonWhitespaceControlsCountAsRisky() {
        assertFalse(hasRiskyControl("line one\nline two\r\n\tindented"))
        assertTrue(hasRiskyControl("rm -rf\u001b[201~"))
        assertTrue(hasRiskyControl("a\u0003b"))
    }

    @Test fun tabPathUsesFocusThenTheLastSurvivingPane() {
        val tab = layout.tabs.single()
        val remembered = layout.target(tab, tab.panes.last())
        assertEquals("/code", layout.tabPane(tab, remembered).cwd)
        val inactive = layout.copy(focus = layout.focus!!.copy(tab = "other"))
        assertEquals("/my repo", inactive.tabPane(tab, remembered).cwd)
        assertEquals("/code", inactive.tabPane(tab, remembered.copy(created = 7)).cwd)
        assertNull(layout.spaces.last().tabs.single().panes.single().cwd)
    }

    @Test fun moveTargetsIncludeEmptySharedSpacesButSkipCurrentAndVirtualSpaces() {
        assertEquals(listOf("empty"), layout.moveTargets.map { it.id })
        assertEquals(listOf("a", "b"), layout.spaces.map { it.id })
        assertTrue(layout.copy(space = "b").moveTargets.isEmpty())
        val shared = layout.spaces.last().copy(shared = true)
        assertEquals(listOf("b", "empty"), layout.copy(spaces = listOf(layout.spaces.first(), shared))
            .moveTargets.map { it.id })
    }

    @Test fun closingTracksShellIdentityRatherThanPresentation() {
        val tab = layout.tabs.single()
        val pane = tab.panes.first()
        assertEquals(tab, layout.confirmedTab(tab.copy(title = "Other title")))
        assertNull(layout.confirmedTab(tab.copy(panes = tab.panes.drop(1))))
        assertNull(layout.confirmedTab(tab.copy(panes = listOf(pane.copy(created = 99), tab.panes.last()))))
        assertNull(layout.copy(focus = null).confirmedTab(tab))
    }

    @Test fun agentMarksFollowCoreIdentifiersAndIgnoreUnknownPrograms() {
        assertNull(layout.focusedAgent)
        val focus = layout.nextAgent(1)!!
        assertEquals(AgentMark.Codex, layout.copy(focus = focus).focusedAgent)
        assertNull(layout.copy(focus = focus.copy(created = 9)).focusedAgent)
        assertEquals(AgentMark.Claude, agentMark(" Claude Code "))
        assertEquals(AgentMark.Claude, agentMark("claude-code"))
        assertEquals(AgentMark.Antigravity, agentMark("agy"))
        assertEquals(AgentMark.OpenCode, agentMark("OpenCode"))
        assertEquals(AgentMark.Pi, agentMark("pi"))
        assertNull(agentMark("shell"))
        assertNull(agentMark(null))
    }

    @Test fun agentShortcutWheelKeyRequiresAFocusedAgent() {
        val action = WheelAction(key = ToolbarKey(namedAction("agent")))
        assertFalse(action.available(null, 1, false))
        assertFalse(action.available(layout, 1, false))
        assertTrue(action.available(layout.copy(focus = layout.nextAgent(1)), 1, false))
    }

    @Test fun creationIgnoresPresentationChangesButRejectsStaleSources() {
        val renamed = layout.spaces.first().copy(title = "Updated")
        assertTrue(layout.sameActionSource(layout.copy(spaces = listOf(renamed))))
        assertFalse(layout.sameActionSource(layout.copy(spaces = listOf(renamed.copy(shared = false)))))
        assertFalse(layout.sameActionSource(layout.copy(version = 5)))
        assertFalse(layout.sameActionSource(layout.copy(channel = 10)))
        assertFalse(layout.sameActionSource(layout.copy(focus = layout.nextAgent(1))))
    }

    @Test fun railStaysLocalWhileAgentShortcutsCrossWorkspaces() {
        assertEquals(listOf("Tests"), layout.tabs.map { it.title })
        assertEquals("t2", layout.nextAgent(1)?.terminal)
        val previous = layout.nextAgent(-1)!!
        assertEquals("b", previous.space)
        assertEquals("t3", previous.terminal)
        assertEquals("t2", layout.copy(focus = previous).nextAgent(1)?.terminal)
        assertNull(layout.copy(focus = null).nextAgent(1))
    }

    @Test fun workspaceResumesOnlyAnExactLivePane() {
        val work = layout.spaces.first()
        val second = work.destinations.last()
        assertEquals(second, work.resume(second.focus))
        assertEquals(layout.focus, work.resume(second.focus.copy(created = 9)).focus)
        assertEquals(layout.focus, work.resume(second.focus.copy(space = "b")).focus)
    }

    @Test fun searchIncludesAgentAndParentNames() {
        val item = layout.spaces.last().destinations.single()
        for (text in listOf("CLAUDE", "notes", "Pers", "draft")) assertTrue(item.matches(text))
        assertFalse(item.matches("other"))
        assertTrue(item.pane.attention)
        assertFalse(layout.spaces.first().destinations.last().pane.attention)
    }
}
