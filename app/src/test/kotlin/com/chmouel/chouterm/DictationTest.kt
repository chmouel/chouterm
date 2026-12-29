package com.chmouel.chouterm

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationTest {
    @Test fun withoutAnImeHandlingDictationSpeechEditsOnlyTheDraft() {
        ShadowChoreographer.setPaused(true)
        val draft = TextFieldState("run ")
        val dictate = mutableStateOf(true)
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(20))
            controller.windowFocusChanged(true)
            main.idleFor(Duration.ofMillis(100))
            activity.setContent {
                MessageComposer(draft, remember { FocusRequester() }, dictate.value, { dictate.value = it },
                    showMic = false, attach = {}) {
                    fail("Dictation must not submit the command")
                }
            }
            assertTrue(activity.window.decorView.hasWindowFocus())
            main.idleFor(Duration.ofMillis(400))
            val started = shadowOf(activity).nextStartedActivityForResult
            assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, started?.intent?.action)
            val result = Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("tests", "test"))
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, result)
            main.idleFor(Duration.ofMillis(100))
            assertEquals("run tests", draft.text.toString())
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            dictate.value = true
            main.idleFor(Duration.ofMillis(100))
            val again = shadowOf(activity).nextStartedActivityForResult
            assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, again?.intent?.action)
            shadowOf(activity).receiveResult(again.intent, Activity.RESULT_CANCELED, null)
            main.idleFor(Duration.ofMillis(100))
            assertEquals("run tests", draft.text.toString())
        }
    }
}
