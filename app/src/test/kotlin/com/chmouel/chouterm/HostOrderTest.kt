package com.chmouel.chouterm

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h840dp-mdpi", shadows = [TestSession::class])
class HostOrderTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun draggingChangesTheSavedOrderWithinBothConnectionGroups() {
        val app = RuntimeEnvironment.getApplication() as ChouTermApp
        val model = app.model
        val a = Profile("Atlas", "atlas.local", 22, "sam", 1, "sealed", "pin", backend = Backend.Herdr)
        val b = Profile("Studio", "studio.local", 22, "sam", 2)
        val c = Profile("Orion", "orion.local", 22, "sam", 3, backend = Backend.Rex)
        val d = Profile("Luna", "luna.local", 22, "sam", 4, "sealed")
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val main = shadowOf(Looper.getMainLooper())
            compose.waitUntil(5000) {
                main.idle()
                model.loaded.value
            }
            model.library.value = Library(listOf(a, b, c, d), autoConnect = a.id)
            model.open(b)
            model.selected.value!!.state.value = ShellState.Active
            model.open(d)
            val current = model.selected.value!!
            current.state.value = ShellState.Active
            controller.get().setContent {
                ChouTheme(true) { HostPicker(model, model.library.collectAsState().value, true, {}, {}) }
            }
            fun assertOrder(vararg hosts: Profile) {
                val tops = hosts.map { compose.onNodeWithText(it.name).fetchSemanticsNode().boundsInRoot.top }
                assertTrue(tops.zipWithNext().all { (first, second) -> first < second })
            }
            fun handle(host: Profile) = compose.onNodeWithContentDescription("Move ${host.name}", useUnmergedTree = true)
            fun drag(host: Profile, to: Profile) {
                val dy = handle(to).fetchSemanticsNode().boundsInRoot.center.y -
                    handle(host).fetchSemanticsNode().boundsInRoot.center.y
                handle(host).performTouchInput { swipe(center, center + Offset(0f, dy), 400) }
                compose.waitForIdle()
            }
            assertOrder(b, d, a, c)
            compose.onAllNodesWithContentDescription("Connected").assertCountEquals(2)
            handle(a).assertDoesNotExist()
            compose.onNodeWithContentDescription("Reorder hosts").performClick()
            compose.onNodeWithText("Add host").assertDoesNotExist()
            drag(a, c)
            assertEquals(listOf(b, c, a, d), model.library.value.hosts)
            drag(d, b)
            assertEquals(listOf(d, b, c, a), model.library.value.hosts)
            compose.onNodeWithContentDescription("Done").performClick()
            assertOrder(d, b, c, a)
            compose.waitUntil(5000) {
                main.idle()
                runBlocking { Hosts(app).load() }.hosts == listOf(d, b, c, a)
            }
            assertSame(current, model.selected.value)
            assertEquals(a, model.library.value.startupHost)
            current.state.value = ShellState.Ended("Disconnected")
            assertOrder(b, d, c, a)
            compose.onAllNodesWithContentDescription("Connected").assertCountEquals(1)
            model.disconnectAll()
            compose.onNodeWithText("Connected").assertDoesNotExist()
            assertOrder(d, b, c, a)
            val renamed = d.copy(name = "Moon")
            runBlocking { model.save(renamed, "") }
            assertEquals(listOf(renamed, b, c, a), model.library.value.hosts)
        }
    }

    @Test fun holdingTheHandleAtTheBottomScrollsAndCancellationDiscardsTheMove() {
        val hosts = List(16) { Profile("Server $it", "server$it.local", 22, "sam", 1) }
        var result: Int? = null
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                val scroll = rememberScrollState()
                Column(Modifier.verticalScroll(scroll)) {
                    ReorderHosts(hosts, emptySet(), scroll) { _, to -> result = to }
                }
            }
            val handle = compose.onNodeWithContentDescription("Move Server 0", useUnmergedTree = true)
            val bottom = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
            val distance = bottom - handle.fetchSemanticsNode().boundsInRoot.center.y - 6
            handle.performTouchInput {
                down(center)
                moveBy(Offset(0f, distance))
            }
            compose.mainClock.advanceTimeBy(2000)
            handle.performTouchInput { cancel() }
            compose.waitForIdle()
            assertNull(result)
            compose.onNodeWithText("Server 15").assertIsDisplayed()
        }
    }
}
