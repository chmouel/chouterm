package com.chmouel.chouterm

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsOn
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun spokenSlashCommandsIgnoreDictationCaseAndPunctuation() {
        assertEquals("/new", dictationText("slash new"))
        assertEquals("/new", dictationText("Slash new."))
        assertEquals("/resume", dictationText("Slash, Resume!"))
    }

    @Test fun ordinaryDictationKeepsItsOriginalText() {
        for (text in listOf("Try slash new.", "Slash new opens a session.", "Slash.", "/Documents")) {
            assertEquals(text, dictationText(text))
        }
    }

    @Test fun wheelPickerAssignsDictationWithoutAMicrophoneKey() {
        var wheel = defaultWheel
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                WheelPicker(defaultWheel, 3, KeyboardLayout.defaultWithoutMic, emptyList(), hostColors[0],
                    save = { wheel = it }, dismiss = {})
            }
            compose.onNodeWithText("Dictate").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(defaultWheel.toMutableList().apply { set(3, WheelAction.Dictate) }, wheel)
        }
    }

    @Test fun microphoneReleasesExclusiveFocusEvenWhenCancelled() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val result = runCatching {
            withDictationFocus(context) {
                val request = audio.lastAudioFocusRequest.audioFocusRequest
                assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE, request.focusGain)
                assertNull(audio.lastAbandonedAudioFocusRequest)
                throw kotlinx.coroutines.CancellationException()
            }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertSame(audio.lastAudioFocusRequest.audioFocusRequest, audio.lastAbandonedAudioFocusRequest)
    }

    @Test fun finishDrainsAudioCapturedDuringSlowDecode() = runBlocking {
        val finished = CountDownLatch(1)
        val text = streamSpeech(capture = { emit ->
            repeat(80) { emit(shortArrayOf(it.toShort())) }
            finished.countDown()
        }) { source ->
            assertEquals(0, source.get()!!.single().toInt())
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            for (i in 1 until 80) assertEquals(i, source.get()!!.single().toInt())
            assertTrue(source.get()!!.isEmpty())
            "complete"
        }
        assertEquals("complete", text)
    }

    @Test fun fullBacklogStillDeliversEveryCapturedFrame() = runBlocking {
        val full = CountDownLatch(1)
        var captured = 0
        streamSpeech(capture = { emit ->
            while (emit(shortArrayOf((captured++).toShort()))) {
                check(captured < 10000)
            }
            full.countDown()
        }) { source ->
            assertEquals(0, source.get()!!.single().toInt())
            assertTrue(full.await(5, TimeUnit.SECONDS))
            for (i in 1 until captured) assertEquals(i, source.get()!!.single().toInt())
            assertTrue(source.get()!!.isEmpty())
            null
        }
        Unit
    }

    @Test fun firstUseOpensInAppAndCancelPreservesDraft() {
        var closed = false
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
                    showMic = true, close = { closed = true }, attach = {}) {
                    error("Dictation must not submit the command")
                }
            }
            assertTrue(activity.window.decorView.hasWindowFocus())
            main.idleFor(Duration.ofMillis(400))
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(dialog.isShowing)
            (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            main.idleFor(Duration.ofMillis(100))
            assertFalse(dictate.value)
            compose.onNodeWithContentDescription("Close composer").performClick()
            compose.waitForIdle()
            assertTrue(closed)
            assertEquals("run ", draft.text.toString())
        }
    }

    @Test fun sendClosesAndClearsOnlyWhenTheTerminalAcceptsTheDraft() {
        val draft = TextFieldState("run tests")
        var accepted = false
        var closed = false
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                MessageComposer(draft, remember { FocusRequester() }, false, {}, showMic = true,
                    close = { closed = true }, attach = {}) { text ->
                    assertEquals("run tests", text)
                    accepted
                }
            }
            val send = compose.onNodeWithContentDescription("Send message")
            send.performClick()
            compose.waitForIdle()
            assertFalse(closed)
            assertEquals("run tests", draft.text.toString())
            accepted = true
            send.performClick()
            compose.waitForIdle()
            assertTrue(closed)
            assertTrue(draft.text.isEmpty())
        }
    }

    @get:Rule val folder = TemporaryFolder()

    @Test fun frenchAndEnglishDownloadOnlyTheirRequiredFiles() {
        val dir = folder.newFolder()
        val packs = speechPacks(setOf("fr", "en"), dir)
        assertEquals(setOf("fr", "en"), packs.keys)
        assertEquals("fr-de.tzf.gz", packs.getValue("fr").name)
        val files = speechDownloads(packs, dir)
        assertEquals(70291307, files.sumOf { it.size })
        assertTrue(identifier in files)
        assertFalse(identifier in speechDownloads(speechPacks(setOf("fr"), dir), dir))
        val shared = speechDownloads(speechPacks(setOf("fr", "de"), dir), dir)
        assertEquals(3, shared.size)
    }

    @Test @Config(qualifiers = "en-rUS")
    fun languagePickerCombinesFrenchWithEnglish() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent { DictationDialog({}, { fail("Unexpected dictation") }) }
            compose.onNodeWithText("Change").performClick()
            compose.onNodeWithText("English").assertIsOn()
            compose.onNodeWithText("Search languages").performTextInput("French")
            compose.onNodeWithText("Français").performClick()
            compose.onNodeWithText("Download · 70.3 MB total").assertExists()
            compose.onNodeWithText("Done (2)").performClick()
            val prefs = controller.get().getSharedPreferences("speech", Context.MODE_PRIVATE)
            assertEquals(setOf("fr", "en"), prefs.getStringSet("languages", null))
            compose.onNodeWithText("English · Français").assertExists()
            compose.onNodeWithText("70.3 MB", substring = true).assertExists()
        }
    }

    @Test fun settingsStaySilentAndTheNextMicTapRequestsRecordingImmediately() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val languages = setOf("fr", "en")
            activity.getSharedPreferences("speech", Context.MODE_PRIVATE).edit()
                .putStringSet("languages", languages).apply()
            val dir = File(activity.noBackupFilesDir, "tinyasr").apply { mkdirs() }
            for (file in speechDownloads(speechPacks(languages, dir), dir)) {
                RandomAccessFile(file.file(dir), "rw").use { it.setLength(file.size.toLong()) }
            }
            val settings = mutableStateOf(true)
            activity.setContent {
                if (settings.value) DictationDialog(dismiss = { settings.value = false })
            }
            compose.onNodeWithText("Français").assertIsOn()
            compose.onNodeWithText("Ready offline").assertExists()
            compose.onNodeWithText("Done (2)").performClick()
            compose.waitForIdle()
            assertFalse(settings.value)
            assertNull(shadowOf(activity).lastRequestedPermission)

            activity.setContent { DictationDialog({}, { fail("Unexpected dictation") }) }
            compose.waitForIdle()
            assertEquals(android.Manifest.permission.RECORD_AUDIO,
                shadowOf(activity).lastRequestedPermission.requestedPermissions.single())
        }
    }

    @Test fun onlyVerifiedDownloadsBecomeAvailable() = runBlocking {
        val dir = folder.newFolder()
        val model = SpeechModel("test.gz", 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        for (invalid in listOf("ab", "bad", "abcd")) {
            assertTrue(runCatching { model.install(dir, invalid.byteInputStream()) {} }.isFailure)
            assertTrue(dir.list()!!.isEmpty())
        }
        model.install(dir, "abc".byteInputStream()) {}
        assertTrue(model.installed(dir))
        assertEquals("abc", model.file(dir).readText())
    }
}
