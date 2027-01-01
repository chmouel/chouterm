package com.chmouel.chouterm

import android.os.Looper
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], manifest = Config.NONE)
class WorkspaceNameTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    @Config(shadows = [TestSession::class])
    fun projectChoiceOffersTheExistingWorkspaceAndCreatesACopyInTheSameDirectory() {
        val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
        val host = Profile("Test", "demo", 22, "user", 0, backend = Backend.Herdr, projectsDirectory = "/src")
        try {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
                val main = shadowOf(Looper.getMainLooper())
                compose.waitUntil(5000) {
                    main.idle()
                    model.loaded.value
                }
                model.disconnectAll()
                model.open(host)
                val session = model.selected.value!!
                val pane = CorePane("p", "Shell", "t", 1, null, "unknown", "/src/team/local")
                val space = CoreSpace("a", "App", true, listOf(CoreTab("tab", "Shell", listOf(pane))))
                val layout = CoreLayout("a", 1, listOf(space), null, 0, null, canCreateWorkspace = true)
                session.layout.value = layout
                session.state.value = ShellState.Active
                controller.get().setContent { NewWorkspace(model, session, layout, {}) }
                compose.waitUntil(5000) {
                    compose.onAllNodesWithText("owner/app").fetchSemanticsNodes().isNotEmpty()
                }
                model.library.value = Library(hosts = listOf(host))
                compose.onNodeWithText("Recent").assertIsSelected()
                compose.onNodeWithText("Last commit").performClick()
                compose.onNodeWithText("Last commit").assertIsSelected()
                compose.onNodeWithText("A–Z").performClick()
                compose.onNodeWithText("A–Z").assertIsSelected()
                compose.onNodeWithText("team/local").performClick()
                assertTrue(model.library.value.hosts.single().recentProjects.isEmpty())
                assertSame(session, model.selected.value)
                assertTrue(session in model.tabs.value)
                assertTrue(session.active)
                assertEquals(layout, session.layout.value)
                compose.onNodeWithText("Jump to App").performClick()
                assertEquals(listOf("/src/team/local"), model.library.value.hosts.single().recentProjects)
                val shadow = Shadow.extract<TestSession>(session)
                compose.waitUntil(5000) {
                    runCatching { shadow.selection.getJSONObject("target").getString("pane") == "p" }
                        .getOrDefault(false)
                }
                assertEquals("p", shadow.selection.getJSONObject("target").getString("pane"))
                compose.onNodeWithText("Create").performClick()
                compose.waitUntil(5000) {
                    runCatching { shadow.selection.getString("name") == "app-2" }.getOrDefault(false)
                }
                assertEquals("app-2", shadow.selection.getString("name"))
                assertEquals("/src/team/local", shadow.selection.getString("cwd"))
            }
        } finally {
            model.disconnectAll()
        }
    }

    @Test
    @Config(shadows = [TestSession::class])
    fun cachedProjectsStayVisibleDuringRefreshAndAfterFailureUntilManualRetry() {
        val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
        val host = Profile("Test", "demo", 22, "user", 0, backend = Backend.Herdr, projectsDirectory = "/src")
        val finish = CountDownLatch(1)
        try {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
                val main = shadowOf(Looper.getMainLooper())
                compose.waitUntil(5000) {
                    main.idle()
                    model.loaded.value
                }
                model.disconnectAll()
                model.open(host)
                val session = model.selected.value!!
                session.state.value = ShellState.Active
                val shadow = Shadow.extract<TestSession>(session)
                val layout = CoreLayout("", 1, emptyList(), null, 0, null, canCreateWorkspace = true)
                val show = mutableStateOf(true)
                controller.get().setContent {
                    if (show.value) NewWorkspace(model, session, layout, { show.value = false })
                }
                fun waitFor(text: String) = compose.waitUntil(5000) {
                    compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
                }
                waitFor("owner/app")
                assertNull(model.projectList("other").value.projects)
                compose.onNodeWithContentDescription("Close").performClick()
                compose.waitForIdle()
                shadow.scanProjects = { finish.await(10, TimeUnit.SECONDS); null }
                show.value = true
                compose.onNodeWithText("owner/app").assertExists()
                compose.onNodeWithContentDescription("Refresh projects").assertIsNotEnabled()
                finish.countDown()
                waitFor("Refresh failed. Showing the last project list.")
                compose.onNodeWithText("owner/app").assertExists()
                shadow.scanProjects = { listOf(Project("/src/new", "new", "owner/new")) }
                compose.onNodeWithContentDescription("Refresh projects").performClick()
                waitFor("owner/new")
                compose.onNodeWithText("owner/app").assertDoesNotExist()
                model.delete(host)
                assertNull(model.projectList(host.id).value.projects)
            }
        } finally {
            finish.countDown()
            model.disconnectAll()
        }
    }

    @Test fun onlySwitchingWorkspacesShowsTheNameAndRapidSwitchesRestartTheFade() {
        compose.mainClock.autoAdvance = false
        val space = mutableStateOf(CoreSpace("a", "Work", true, emptyList()))
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            var width = -1
            controller.get().setContent {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.onSizeChanged { width = it.width }) {
                        WorkspaceName(space.value, Color.Green)
                    }
                }
            }
            compose.waitForIdle()
            fun widthAfter(millis: Int): Int {
                compose.mainClock.advanceTimeBy(millis.toLong())
                compose.waitForIdle()
                val root = controller.get().window.decorView
                val spec = MeasureSpec.makeMeasureSpec(420, MeasureSpec.EXACTLY)
                root.requestLayout()
                root.measure(spec, spec)
                root.layout(0, 0, 420, 420)
                return width
            }
            assertEquals(0, widthAfter(200))
            space.value = space.value.copy(title = "Renamed")
            assertEquals(0, widthAfter(200))
            space.value = space.value.copy(id = "b", title = "Lab")
            val first = widthAfter(600)
            assertTrue(first > 0)
            space.value = space.value.copy(id = "c", title = "Playground")
            assertTrue(widthAfter(600) > first)
            compose.mainClock.advanceTimeBy(400)
            assertEquals(0, widthAfter(200))
        }
    }
}
