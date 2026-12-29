package com.chmouel.chouterm

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w320dp-mdpi")
class KeyboardPreviewTest {
    @Test fun longPressMovesBetweenRowsWithoutEditing() {
        val original = KeyboardLayout.default
        var result = original
        var tapped: Slot? = null
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setContent {
                val config = object : ViewConfiguration by LocalViewConfiguration.current {
                    override val longPressTimeoutMillis = 1L
                }
                CompositionLocalProvider(LocalViewConfiguration provides config) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        KeyboardPreview(original, emptyList(), Color.Green, { tapped = it }, { result = it })
                        Spacer(Modifier.height(1200.dp))
                    }
                }
            }
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(200))
            var start = SystemClock.uptimeMillis()
            val location = IntArray(2)
            activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(location)
            fun touch(action: Int, x: Float, y: Float, wait: Long) {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x + location[0], y + location[1], 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                activity.dispatchTouchEvent(event)
                event.recycle()
                main.idleFor(Duration.ofMillis(wait))
            }
            fun hold() {
                start = SystemClock.uptimeMillis()
                touch(MotionEvent.ACTION_DOWN, 22f, 17f, 50)
                // Compose schedules the long-press timeout on a real coroutine clock.
                Thread.sleep(20)
                main.idleFor(Duration.ofMillis(50))
            }
            hold()
            touch(MotionEvent.ACTION_UP, 22f, 17f, 100)
            assertNull(tapped)
            hold()
            touch(MotionEvent.ACTION_MOVE, 56f, 50f, 100)
            touch(MotionEvent.ACTION_CANCEL, 56f, 50f, 100)
            assertSame(original, result)
            hold()
            touch(MotionEvent.ACTION_MOVE, 56f, 50f, 100)
            touch(MotionEvent.ACTION_UP, 56f, 50f, 100)
            assertNull(tapped)
            assertEquals(original.rows[0].first(), result.rows[1][1])
            hold()
            touch(MotionEvent.ACTION_MOVE, 312f, 18f, 1500)
            touch(MotionEvent.ACTION_UP, 312f, 18f, 100)
            assertEquals(original.rows[0].first(), result.rows[0].last())
        }
    }
}
