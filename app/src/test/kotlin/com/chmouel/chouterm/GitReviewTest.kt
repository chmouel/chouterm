package com.chmouel.chouterm

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h850dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GitReviewTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun capture(name: String) {
        val dir = System.getenv("CHOUTERM_SHOTS") ?: return
        val root = ShadowDialog.getLatestDialog().window!!.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun reviewLoadsOnlyTheSelectedPatchAndReturnsToChanges() {
        val files = listOf(
            GitFile(GitGroup.Conflicts, "UU", "src/config/Defaults.kt", counts = GitCounts(6, 2)),
            GitFile(GitGroup.Staged, "R", "src/cache/Index.kt", "src/cache/Store.kt", GitCounts(3, 1)),
            GitFile(GitGroup.Staged, "A", "src/cache/CacheKey.kt", counts = GitCounts(18, 0)),
            GitFile(GitGroup.Unstaged, "M", "src/network/Retry.kt", counts = GitCounts(9, 4)),
            GitFile(GitGroup.Unstaged, "M", "src/network/Client.kt", counts = GitCounts(14, 8)),
            GitFile(GitGroup.Unstaged, "D", "src/network/Backoff.kt", counts = GitCounts(0, 27)),
            GitFile(GitGroup.Unstaged, "M", "assets/preview.png", counts = GitCounts(0, 0, true)),
            GitFile(GitGroup.Untracked, "?", "test/network/RetryTest.kt", counts = GitCounts(36, 0)),
            GitFile(GitGroup.Untracked, "?", "docs/retries.md", counts = GitCounts(12, 0)),
        )
        val repo = GitChanges("/work/waypoint", "fix/retry-timeout", files)
        val requests = mutableListOf<String>()
        var refreshes = 0
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                ChouTheme(false) {
                    var selected by remember { mutableStateOf<Int?>(null) }
                    ChangesSheet(repo, null, false, { refreshes++ }, {}, null) { selected = it }
                    selected?.let { index ->
                        FullScreen({ selected = null }) {
                            GitDiffViewer(repo, index, true, { _, file ->
                                requests.add(file.path)
                                parseGitDiff(patch)
                            }) { selected = null }
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("Retry.kt").assertIsDisplayed()
            assertEquals(emptyList<String>(), requests)
            capture("git-changes")
            compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
            compose.waitForIdle()
            assertEquals(1, refreshes)
            compose.onNodeWithText("Retry.kt").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Hunk 1 / 2").assertIsDisplayed()
            assertEquals(listOf("src/network/Retry.kt"), requests)
            capture("git-diff")
            compose.onNodeWithContentDescription("Next hunk").performClick()
            compose.onNodeWithText("Hunk 2 / 2").assertIsDisplayed()
            compose.onNodeWithContentDescription("Previous hunk").performClick()
            compose.onNodeWithText("Hunk 1 / 2").assertIsDisplayed()
            compose.onNodeWithText("@@ -9,10", substring = true).performTouchInput { swipeLeft() }
            compose.waitForIdle()
            assertEquals(listOf("src/network/Retry.kt", "src/network/Client.kt"), requests)
            compose.onNodeWithContentDescription("Wrap lines").performClick().assertIsOff()
            compose.onNodeWithContentDescription("Back to changes").performClick()
            compose.onNodeWithText("Retry.kt").assertIsDisplayed()
        }
    }

    private val patch = """
        @@ -9,10 +9,13 @@ class RetryPolicy {
             private val clock: Clock,
        -    val attempts: Int = 2,
        +    val attempts: Int = 4,
        +    val maxDelay: Long = 5000,
         ) {
             fun delayFor(attempt: Int): Long {
        -        return attempt * 250L
        +        val delay = 250L shl attempt
        +        return minOf(delay, maxDelay)
             }
         
             fun canRetry(error: IOException): Boolean {
        -        return error is Timeout
        +        if (error is Cancelled) return false
        +        return error is Timeout || error is Disconnected
             }
        @@ -32,7 +35,9 @@ suspend fun fetch() {
             val response = request()
             if (response.isSuccessful) {
                 return response
             }
        -    log.warn("Retrying")
        +    val wait = policy.delayFor(attempt)
        +    log.warn("Retrying request")
        +    delay(wait)
             attempt++
         }
    """.trimIndent()
}
