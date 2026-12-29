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
        assertEquals(AgentMark.Codex, agentMark(layout.nextAgent(1)?.let { focus ->
            layout.spaces.first().destinations.first { it.focus == focus }.pane.agent
        }))
        assertEquals(AgentMark.Claude, agentMark(" Claude Code "))
        assertEquals(AgentMark.Claude, agentMark("claude-code"))
        assertEquals(AgentMark.Antigravity, agentMark("agy"))
        assertEquals(AgentMark.OpenCode, agentMark("OpenCode"))
        assertEquals(AgentMark.Pi, agentMark("pi"))
        assertNull(agentMark("shell"))
        assertNull(agentMark(null))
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
