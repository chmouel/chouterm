package com.chmouel.chouterm

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w390dp-h740dp-mdpi")
class AgentShortcutsTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun customAgentKeyKeepsItsSlotAndUsesTheDetectedAgent() {
        val agent = mutableStateOf<AgentMark?>(null)
        val actions = mutableListOf<KeyAction>()
        val choice = actionChoices("agent shortcuts", emptyMap(), emptyList()).getValue("Terminal").single()
        val layout = KeyboardLayout(listOf(listOf(ToolbarKey(choice)), listOf(ToolbarKey(choice, label = "AI"))))
        val saved = KeyboardLayout.parse(layout.configJson())
        assertEquals(layout, saved)
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val session = TerminalSession(Profile("Test", "demo", 22, "user", 0, backend = Backend.Herdr))
            val view = TerminalView(controller.get(), session, Appearance(systemFont = true), { 0 }, {}, {})
            controller.get().setContent {
                TerminalKeyboard(saved, emptyList(), view, Color.Green, true, actions::add, agent.value)
            }
            compose.onNodeWithText("AI").assertIsNotEnabled()
            agent.value = AgentMark.Claude
            compose.onAllNodesWithContentDescription("Claude Code shortcuts")[0].performClick()
            compose.onNodeWithText("/context").performClick()
            assertEquals(listOf(KeyAction.Literal("/context ")), actions)
            compose.onNodeWithText("AI").performClick()
            agent.value = null
            compose.onNodeWithText("/context").assertDoesNotExist()
            compose.onNodeWithText("AI").assertIsNotEnabled()
        }
    }

    @Test fun compactBarInsertsCommandsAndSendsModifiedArrowsOnlyForTheCurrentAgent() {
        val agent = mutableStateOf<AgentMark?>(AgentMark.Codex)
        val actions = mutableListOf<KeyAction>()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                HerdrKeyBar(0, 0, false, Color.Green, {}, {}, { actions.add(it) }, agent = agent.value)
            }
            fun open() = compose.onNodeWithContentDescription("${agent.value!!.label} shortcuts").performClick()
            compose.onNodeWithContentDescription("Arrow keys").assertIsDisplayed()
            open()
            compose.onNodeWithText("/model").performClick()
            compose.onNodeWithText("/model").assertDoesNotExist()
            for (arrow in listOf("←", "→")) {
                open()
                compose.onNodeWithText("Shift+$arrow").performClick()
            }
            assertEquals(listOf(KeyAction.Literal("/model "), KeyAction.Shortcut(listOf(KeyStep("arrow_left", 1))),
                KeyAction.Shortcut(listOf(KeyStep("arrow_right", 1)))), actions)
            open()
            agent.value = AgentMark.Claude
            compose.onNodeWithText("/review").assertDoesNotExist()
            compose.onNodeWithText("/context").assertDoesNotExist()
            open()
            compose.onNodeWithText("/context").assertIsDisplayed()
            agent.value = AgentMark.OpenCode
            open()
            compose.onNodeWithText("/models").performClick()
            assertEquals(KeyAction.Literal("/models "), actions.last())
            agent.value = AgentMark.Pi
            open()
            compose.onNodeWithText("/tree").assertIsDisplayed()
            agent.value = AgentMark.Antigravity
            open()
            compose.onNodeWithText("/tasks").assertIsDisplayed()
            agent.value = null
            compose.onNodeWithText("/tasks").assertDoesNotExist()
            compose.onNodeWithContentDescription("Antigravity shortcuts").assertDoesNotExist()
            assertEquals(4, actions.size)
        }
    }

    @Test fun customMenuRunsConfiguredCommandsLinksAndKeySequencesAndOpensEditor() {
        val actions = mutableListOf<KeyAction>()
        var customized = false
        val config = AgentShortcutConfig(
            listOf(AgentShortcutCommand("/run", true), AgentShortcutCommand("/review uncommitted")),
            listOf(AgentShortcutSnippet("review", false)),
            listOf(AgentShortcutKey("Repeat", listOf("ctrl+r", "enter"))),
        )
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                AgentShortcutMenu(AgentMark.Codex, true, {}, actions::add, config,
                    listOf(Snippet("review", "Review", "git diff", true)), { customized = true })
            }
            compose.onNodeWithText("/run").performClick()
            assertEquals(KeyAction.Literal("/run\r"), actions.last())
            compose.onNodeWithText("/review uncommitted").performClick()
            assertEquals(KeyAction.Literal("/review uncommitted "), actions.last())
            compose.onNodeWithText("Review").performClick()
            assertEquals(KeyAction.LinkedSnippet("review", false), actions.last())
            compose.onNodeWithText("Repeat").performClick()
            assertEquals(KeyAction.Shortcut(listOf(KeyStep.parse("ctrl+r"), KeyStep.parse("enter"))), actions.last())
            compose.onNodeWithContentDescription("Customize Codex shortcuts").performClick()
            assertTrue(customized)
        }
    }

}
