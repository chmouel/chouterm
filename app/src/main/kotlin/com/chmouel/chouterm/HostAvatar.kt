package com.chmouel.chouterm

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream

private const val side = 96

private fun sample(width: Int, height: Int): Int {
    val shortest = minOf(width, height)
    require(shortest > 0 && maxOf(width, height) <= shortest.toLong() * 32)
    return Integer.highestOneBit((shortest / side).coerceAtLeast(1))
}

// Store a small square with transparency, without the source URI or photo metadata.
internal fun readAvatar(resolver: ContentResolver, uri: Uri): String {
    require(uri.scheme == "content")
    val bitmap = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(sample(info.size.width, info.size.height))
        }
    } else {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
        options.inSampleSize = sample(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        requireNotNull(resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) })
    }
    val square = ThumbnailUtils.extractThumbnail(bitmap, side, side)
    val bytes = ByteArrayOutputStream()
    @Suppress("DEPRECATION")
    val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    check(square.compress(format, 88, bytes))
    return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
}

internal fun avatarBitmap(value: String): Bitmap? {
    if (value.isEmpty() || value.length > 65536) return null
    val bytes = try { Base64.decode(value, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { return null }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth != side || bounds.outHeight != side) return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}

@Composable
internal fun HostAvatar(host: Profile, size: Dp = 40.dp) {
    val accent = hostColors[host.color]
    val image = remember(host.avatar) { avatarBitmap(host.avatar)?.asImageBitmap() }
    Box(Modifier.size(size).clip(CircleShape).background(accent.copy(alpha = .16f))
        .border(1.dp, accent.copy(alpha = .65f), CircleShape), contentAlignment = Alignment.Center) {
        if (image != null) Image(image, null, Modifier.fillMaxSize())
        else {
            val ink = if (MaterialTheme.colorScheme.surface.luminance() > .5f) MaterialTheme.colorScheme.onSurface else accent
            val initial = host.name.takeIf { it.isNotBlank() }?.let { it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() } ?: "?"
            Text(initial, color = ink, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}
