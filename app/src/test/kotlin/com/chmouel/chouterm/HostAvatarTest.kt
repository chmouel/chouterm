package com.chmouel.chouterm

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [26, 34])
class HostAvatarTest {
    @Test fun pictureIsCroppedToTheCentreAndSurvivesReloadAndBackup() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.cacheDir, "camera").apply { mkdirs() }
        val file = File.createTempFile("avatar", ".png", dir)
        val picture = Bitmap.createBitmap(384, 192, Bitmap.Config.ARGB_8888)
        Canvas(picture).drawRect(144f, 0f, 240f, 192f, Paint().apply { color = Color.RED })
        file.outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.camera", file)
        val avatar = try { readAvatar(app.contentResolver, uri) } finally { file.delete() }
        val decoded = requireNotNull(avatarBitmap(avatar))
        assertEquals(96, decoded.width)
        assertEquals(96, decoded.height)
        assertEquals(0, Color.alpha(decoded.getPixel(12, 48)))
        assertTrue(Color.red(decoded.getPixel(30, 48)) > 240)
        val host = Profile("Test", "example.org", 22, "tester", 2, avatar = avatar)
        val store = Hosts(app)
        store.save(Library(hosts = listOf(host)))
        assertEquals(host, store.load().hosts.single())
        store.save(Library())
        val password = "avatar fixture"
        val bytes = Backup(listOf(host), emptyList()).encrypt(password)
        assertEquals(host, Backup.read(bytes.inputStream(), password).hosts.single())
    }

    @Test fun missingOrInvalidPicturesFallBackToTheInitial() {
        assertNull(avatarBitmap(""))
        assertNull(avatarBitmap("invalid picture"))
        assertNull(avatarBitmap("a".repeat(65537)))
    }
}
