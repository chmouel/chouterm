package com.chmouel.chouterm

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class UploadsTest {
    private val first = Uri.parse("content://example/one")
    private val second = Uri.parse("content://example/two")

    @Test fun streamsAndClipDataPreserveOrderWithoutDuplicates() {
        val single = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, first)
        assertEquals(listOf(first), sharedFiles(single))
        single.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertTrue(sharedFiles(single).isEmpty())
        val batch = Intent(Intent.ACTION_SEND_MULTIPLE)
        batch.clipData = ClipData.newRawUri("first", first).apply { addItem(ClipData.Item(second)) }
        assertEquals(listOf(first, second), sharedFiles(batch))
        batch.putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(second, first, second))
        assertEquals(listOf(second, first), sharedFiles(batch))
        batch.action = Intent.ACTION_VIEW
        assertTrue(sharedFiles(batch).isEmpty())
    }

    @Test fun cancelledOrOrphanedCameraResultsAreDiscarded() {
        val app = RuntimeEnvironment.getApplication() as ChouTermApp
        val uploads = app.model.transfers
        for (success in listOf(false, true)) {
            val uri = uploads.prepareCamera()
            val photo = java.io.File(app.cacheDir, "camera/${uri.lastPathSegment}")
            assertTrue(photo.isFile)
            uploads.cameraResult(success)
            assertFalse(photo.exists())
            assertNull(uploads.pending.value)
        }
    }

    @Test fun generatedNamesKeepOnlySafeExtensions() {
        val name = remoteName("../../bad' $(touch file).png")
        assertTrue(name.matches(Regex("[a-f0-9]{32}\\.png")))
        assertNotEquals(name, remoteName("file.png"))
        assertTrue(remoteName("x.sh'\n").matches(Regex("[a-f0-9]{32}")))
    }
}
