package com.chmouel.chouterm

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.util.AtomicFile
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w390dp-h740dp-mdpi", application = ChouTermApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PasteboardScreenTest {
    @get:Rule val folder = TemporaryFolder()

    @Before fun pauseFrames() { ShadowChoreographer.setPaused(true) }

    private fun waitUntil(message: String, describe: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        do {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for $message: ${describe()}")
    }

    private fun nodes(view: View): List<SemanticsNode> {
        if (view is RootForTest) {
            view.measureAndLayoutForTest()
            view.updateSemanticsForTest()
            fun children(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::children)
            return children(view.semanticsOwner.rootSemanticsNode)
        }
        return if (view is ViewGroup) (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()
    }

    private fun label(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun assertFormCopiesStayOutOfHistory() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val board = Pasteboard(AtomicFile(File(folder.root, "form-history"))) { key }
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            ReflectionHelpers.setField(activity.application, "pasteboard\$delegate", lazyOf(board))
            val secret = "synthetic passphrase"
            activity.setContent {
                ChouTheme(false) { Field("Private note", secret) {} }
            }
            val root = activity.window.decorView
            waitUntil("private note field") { nodes(root).any { it.config.getOrNull(SemanticsActions.SetText) != null } }
            val field = nodes(root).first { it.config.getOrNull(SemanticsActions.SetSelection) != null }
            field.config[SemanticsActions.SetSelection].action!!(0, secret.length, false)
            waitUntil("private note selection") {
                nodes(root).any { it.config.getOrNull(SemanticsProperties.TextSelectionRange)?.length == secret.length &&
                    it.config.getOrNull(SemanticsActions.CopyText) != null }
            }
            nodes(root).first { it.config.getOrNull(SemanticsActions.CopyText) != null }
                .config[SemanticsActions.CopyText].action!!()
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            waitUntil("copied private note") { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == secret }
            activity.copyToClipboard("public command")
            val saved = runBlocking { withTimeout(5000) { board.entries.first { it.any { entry -> entry.text == "public command" } } } }
            assertEquals(listOf("public command"), saved.map { it.text })
        }
    }

    private fun assertSendToAgentUsesFullEntryFromListAndDetail() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val board = Pasteboard(AtomicFile(File(folder.root, "agent-history"))) { key }
        val text = (1..12).joinToString("\n") { "Line $it: synthetic agent prompt" } + "\n"
        board.copy(text)
        runBlocking { withTimeout(5000) { board.entries.first { it.size == 1 } } }
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val sent = mutableListOf<String>()
            val hasAgents = mutableStateOf(true)
            activity.setContent {
                ChouTheme(false) {
                    PasteboardScreen(board, false, {},
                        sendToAgent = if (hasAgents.value) { value -> sent += value } else null) { _, _ ->
                        fail("Sending to an agent must not paste into the original pane")
                    }
                }
            }
            waitUntil("pasteboard dialog") { ShadowDialog.getLatestDialog()?.isShowing == true }
            val root = ShadowDialog.getLatestDialog().window!!.decorView
            waitUntil("entry send action") { nodes(root).any { label(it) == "Send to agent" } }
            nodes(root).first { label(it) == "Send to agent" }.config[SemanticsActions.OnClick].action!!()
            assertEquals(listOf(text), sent)
            nodes(root).first { label(it) == "View full text" }.config[SemanticsActions.OnClick].action!!()
            waitUntil("entry detail") { nodes(root).any { label(it) == "Paste into terminal" } }
            assertTrue(nodes(root).any { label(it) == "Paste into terminal" && SemanticsProperties.Disabled in it.config })
            nodes(root).first { label(it) == "Send to agent" }.config[SemanticsActions.OnClick].action!!()
            assertEquals(listOf(text, text), sent)
            hasAgents.value = false
            waitUntil("send action hidden without agents") { nodes(root).none { label(it) == "Send to agent" } }
        }
    }

    @Test fun multilineSearchAndConfirmationRetainBrowsingState() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val board = Pasteboard(AtomicFile(File(folder.root, "history"))) { key }
        val text = "kubectl get pods\n  --namespace demo\n"
        board.copy("/home/demo/project")
        board.copy(text)
        runBlocking { withTimeout(5000) { board.entries.first { it.size == 2 } } }
        val command = board.entries.value.first()
        board.pin(command.id, true)
        runBlocking { withTimeout(5000) { board.entries.first { it.first().pinned } } }
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            var sent: String? = null
            val canPaste = mutableStateOf(true)
            activity.setContent {
                ChouTheme(false) {
                    PasteboardScreen(board, canPaste.value, {}, sendToAgent = null) { value, confirm -> confirm { sent = value } }
                }
            }
            waitUntil("pasteboard dialog") { ShadowDialog.getLatestDialog()?.isShowing == true }
            val dialog = ShadowDialog.getLatestDialog()
            val root = dialog.window!!.decorView
            waitUntil("pinned entry", { nodes(root).map(::label).toString() }) { nodes(root).any { label(it) == "Pinned · 1" } }
            System.getenv("CHOUTERM_SHOTS")?.let { directory ->
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                File(directory, "pasteboard-list.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            assertTrue("${root.width}x${root.height}: ${nodes(root).map(::label)}", nodes(root).any { label(it) == "Pinned · 1" })
            val query = requireNotNull(nodes(root).firstOrNull { it.config.getOrNull(SemanticsActions.SetText) != null }) { "Missing search: ${nodes(root).map { it.config }}" }
            query.config[SemanticsActions.SetText].action!!(AnnotatedString("pods\n  --namespace"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            assertTrue("Existing entries stay visible during search", nodes(root).any { label(it).contains("/home/demo/project") })
            waitUntil("search results") { nodes(root).any { label(it).contains("1 matching entry") } }
            assertTrue(nodes(root).any { label(it).contains("1 matching entry") })
            assertFalse(nodes(root).any { label(it).contains("/home/demo/project") })
            val row = requireNotNull(nodes(root).firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Paste entry" }) { "Missing paste row: ${nodes(root).map { it.config }}" }
            row.config[SemanticsActions.OnClick].action!!()
            waitUntil("paste confirmation") {
                ShadowDialog.getLatestDialog()?.let { it !== dialog && it.isShowing &&
                    nodes(it.window!!.decorView).any { node -> label(node) == "Paste may run commands" }
                } == true
            }
            assertNull(sent)
            val confirmationDialog = ShadowDialog.getLatestDialog()
            val confirmation = confirmationDialog.window!!.decorView
            assertTrue(nodes(confirmation).any { label(it) == "Paste may run commands" })
            nodes(confirmation).first { label(it) == "Cancel" }.config[SemanticsActions.OnClick].action!!()
            waitUntil("confirmation dismissal") { !confirmationDialog.isShowing }
            assertTrue(nodes(root).any { label(it).contains("1 matching entry") })
            assertTrue(nodes(root).any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "pods\n  --namespace" })
            nodes(root).first { label(it) == "View full text" }.config[SemanticsActions.OnClick].action!!()
            waitUntil("full text search result") { nodes(root).any { label(it) == "1 of 1" } }
            assertTrue(nodes(root).any { label(it) == "1 of 1" })
            assertTrue(nodes(root).any { label(it) == "Paste into terminal" })
            System.getenv("CHOUTERM_SHOTS")?.let { directory ->
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                File(directory, "pasteboard-detail.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            nodes(root).first { label(it) == "Paste into terminal" }.config[SemanticsActions.OnClick].action!!()
            waitUntil("second paste confirmation") { ShadowDialog.getLatestDialog().let { it !== dialog && it.isShowing } }
            val pendingConfirmation = ShadowDialog.getLatestDialog()
            canPaste.value = false
            waitUntil("stale target disables paste") {
                !pendingConfirmation.isShowing && nodes(root).any {
                    label(it) == "Paste into terminal" && SemanticsProperties.Disabled in it.config
                }
            }
            assertNull(sent)
        }
        assertFormCopiesStayOutOfHistory()
        assertSendToAgentUsesFullEntryFromListAndDetail()
    }
}
