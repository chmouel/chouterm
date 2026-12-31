package com.chmouel.chouterm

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
@Config(sdk = [35], manifest = Config.NONE)
class WorkspaceNameTest {
    @get:Rule val compose = createEmptyComposeRule()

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
