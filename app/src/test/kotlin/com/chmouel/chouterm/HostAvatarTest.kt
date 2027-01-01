package com.chmouel.chouterm

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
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
// Robolectric's native image decoder is unimplemented on API 34.
@Config(sdk = [26])
class HostAvatarTest {
    @Test fun initialsSkipSharedPrefixesAndIgnoreHostsWithPictures() {
        val prod = Profile("prod", "prod.local", 22, "tester", 0)
        val proxy = prod.copy(id = "proxy", name = "Proxy")
        val home = prod.copy(id = "home", name = "Home")
        val picture = prod.copy(id = "hub", name = "Hub", avatar = "picture")
        val hosts = listOf(prod, proxy, home, picture)
        val labels = hostInitials(hosts)
        assertEquals(mapOf(prod.id to "PD", proxy.id to "PX", home.id to "H"), labels)
        assertEquals(labels, hostInitials(hosts.reversed()))
        assertEquals("P", hostInitials(hosts - proxy)[prod.id])
    }

    @Test fun duplicateNamesAndNumberedHostsHaveDistinctShortLabels() {
        val hosts = listOf("Node", "node", "node-1", "Node-2", "N", "North").mapIndexed { index, name ->
            Profile(name, "host-$index", 22, "tester", 0)
        }
        val labels = hostInitials(hosts)
        assertEquals(hosts.size, labels.values.toSet().size)
        assertTrue(labels.values.all { it.length == 2 && it.startsWith("N") })
        assertEquals("N1", labels[hosts[2].id])
        assertEquals("N2", labels[hosts[3].id])
        assertEquals(labels, hostInitials(hosts.reversed()))
    }

    @Test fun pictureIsCroppedToTheCentreAndSurvivesReloadAndBackup() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.cacheDir, "camera").apply { mkdirs() }
        val file = File.createTempFile("avatar", ".png", dir)
        val picture = Bitmap.createBitmap(384, 192, Bitmap.Config.ARGB_8888)
        Canvas(picture).drawRect(144f, 0f, 240f, 192f, Paint().apply { color = Color.RED })
        file.outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.camera", file)
        val avatar = try { readAvatar(app.contentResolver, uri).encode() } finally { file.delete() }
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

    @Test fun zoomingOutLeavesTransparentSpaceAndCanResizeASavedPicture() {
        val picture = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        picture.eraseColor(Color.BLUE)
        val saved = requireNotNull(avatarBitmap(AvatarCrop(picture).encode()))
        val resized = requireNotNull(avatarBitmap(AvatarCrop(saved).adjust(.5f).encode()))
        assertEquals(0, Color.alpha(resized.getPixel(12, 48)))
        assertTrue(Color.blue(resized.getPixel(30, 48)) > 240)
        assertEquals(0, Color.alpha(resized.getPixel(80, 48)))
    }

    @Test fun draggingAndPinchingSelectTheSameRegionInPreviewAndThumbnail() {
        val picture = Bitmap.createBitmap(384, 192, Bitmap.Config.ARGB_8888)
        Canvas(picture).drawRect(0f, 0f, 96f, 192f, Paint().apply { color = Color.RED })
        val left = AvatarCrop(picture).adjust(1f, pan = Offset(2f, 0f))
        val crop = left.adjust(2f, pivot = Offset(-.25f, 0f))
        val preview = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        crop.draw(Canvas(preview), 200f)
        val saved = requireNotNull(avatarBitmap(crop.encode()))
        assertTrue(Color.red(preview.getPixel(130, 100)) > 240)
        assertTrue(Color.red(saved.getPixel(62, 48)) > 240)
        assertEquals(0, Color.alpha(preview.getPixel(170, 100)))
        assertEquals(0, Color.alpha(saved.getPixel(82, 48)))
    }

    @Test fun missingOrInvalidPicturesFallBackToTheInitial() {
        assertNull(avatarBitmap(""))
        assertNull(avatarBitmap("invalid picture"))
        assertNull(avatarBitmap("a".repeat(65537)))
    }
}
