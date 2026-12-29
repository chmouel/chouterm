package com.chmouel.chouterm

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.compose.foundation.Canvas as PreviewCanvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

private const val side = 96

private fun sample(width: Int, height: Int): Int {
    val shortest = minOf(width, height)
    require(shortest > 0 && maxOf(width, height) <= shortest.toLong() * 32)
    // Keep enough detail for a 4x crop while bounding memory for panoramas.
    return Integer.highestOneBit(maxOf(1, shortest / (4 * side), maxOf(width, height) / 1024))
}

internal fun readAvatar(resolver: ContentResolver, uri: Uri): AvatarCrop {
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
    return AvatarCrop(bitmap)
}

// Positions are fractions of the preview diameter so the saved crop matches any display size.
internal data class AvatarCrop(val bitmap: Bitmap, val zoom: Float = 1f, val offset: Offset = Offset.Zero) {
    private val shortest = minOf(bitmap.width, bitmap.height).toFloat()
    val minimum = minOf(.5f, .7f * shortest / maxOf(bitmap.width, bitmap.height))

    fun adjust(scale: Float, pan: Offset = Offset.Zero, pivot: Offset = Offset.Zero): AvatarCrop {
        val next = scale.coerceIn(minimum, 4f)
        val moved = (offset - pivot) * (next / zoom) + pivot + pan
        fun clamp(value: Float, pixels: Int): Float {
            val limit = abs(pixels * next / shortest - 1f) / 2
            return value.coerceIn(-limit, limit)
        }
        return copy(zoom = next, offset = Offset(clamp(moved.x, bitmap.width), clamp(moved.y, bitmap.height)))
    }

    fun draw(canvas: Canvas, diameter: Float) {
        val scale = diameter * zoom / shortest
        val rect = RectF(0f, 0f, bitmap.width * scale, bitmap.height * scale)
        rect.offset((.5f + offset.x) * diameter - rect.centerX(), (.5f + offset.y) * diameter - rect.centerY())
        canvas.drawBitmap(bitmap, null, rect, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    fun encode(): String {
        val square = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        draw(Canvas(square), side.toFloat())
        val bytes = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        check(square.compress(format, 88, bytes))
        return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }
}

@Composable
internal fun AdjustAvatar(initial: AvatarCrop, accent: Color, dismiss: () -> Unit, apply: (AvatarCrop) -> Unit) {
    var crop by remember(initial) { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Resize picture") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            PreviewCanvas(Modifier.widthIn(max = 208.dp).aspectRatio(1f)
                .clip(CircleShape).background(accent.copy(alpha = .16f)).border(1.dp, accent, CircleShape)
                .pointerInput(initial) {
                    detectTransformGestures { center, pan, zoom, _ ->
                        val diameter = size.width.toFloat()
                        crop = crop.adjust(crop.zoom * zoom, pan / diameter, center / diameter - Offset(.5f, .5f))
                    }
                }) { crop.draw(drawContext.canvas.nativeCanvas, size.width) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Zoom  ${(crop.zoom * 100).roundToInt()}%", Modifier.weight(1f))
                TextButton(onClick = { crop = AvatarCrop(initial.bitmap) }) { Text("Reset") }
            }
            Slider(log2(crop.zoom), { crop = crop.adjust(2f.pow(it)) }, valueRange = log2(crop.minimum)..2f)
            Text("Pinch to resize or drag to reposition.", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        Button(onClick = { apply(crop) }) { Text("Apply") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

internal fun avatarBitmap(value: String): Bitmap? {
    if (value.isEmpty() || value.length > 65536) return null
    val bytes = try { Base64.decode(value, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { return null }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth != side || bounds.outHeight != side) return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}

private fun String.initial() = substring(0, offsetByCodePoints(0, 1))

internal fun hostInitials(hosts: List<Profile>): Map<String, String> {
    val names = hosts.filter { it.avatar.isEmpty() }.map {
        it.id to it.name.trim().ifEmpty { it.address.trim() }.ifEmpty { "?" }.uppercase()
    }.sortedWith(compareBy({ it.second }, { it.first }))
    val labels = mutableMapOf<String, String>()
    val used = mutableSetOf<String>()
    for ((index, entry) in names.withIndex()) {
        val (id, name) = entry
        val first = name.initial()
        // The longest shared prefix is always with a neighbour in sorted order.
        fun shared(other: Int) = name.commonPrefixWith(names.getOrNull(other)?.second.orEmpty()).length
        val prefix = maxOf(shared(index - 1), shared(index + 1))
        val label = if (prefix == 0) first else name.drop(prefix).firstOrNull { it.isLetterOrDigit() }?.let { first + it }
        if (label != null && used.add(label)) labels[id] = label
    }
    // Reserve meaningful initials first, then distinguish identical names and any remaining collisions.
    val letters = ('A'..'Z').asSequence()
    for ((id, name) in names) {
        if (id in labels) continue
        val first = name.initial()
        labels[id] = letters.map { first + it }.firstOrNull { used.add(it) }
            ?: letters.flatMap { a -> letters.map { b -> "$a$b" } }.firstOrNull { used.add(it) }
            ?: first
    }
    return labels
}

@Composable
internal fun HostAvatar(host: Profile, initials: String?, size: Dp = 40.dp) {
    val accent = hostColors[host.color]
    val image = remember(host.avatar) { avatarBitmap(host.avatar)?.asImageBitmap() }
    Box(Modifier.size(size).clip(CircleShape).background(accent.copy(alpha = .16f))
        .border(1.dp, accent.copy(alpha = .65f), CircleShape), contentAlignment = Alignment.Center) {
        if (image != null) Image(image, null, Modifier.fillMaxSize())
        else {
            val ink = if (MaterialTheme.colorScheme.surface.luminance() > .5f) MaterialTheme.colorScheme.onSurface else accent
            val label = initials ?: host.name.trim().ifEmpty { "?" }.uppercase().initial()
            Text(label, color = ink, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}
