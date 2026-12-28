package com.chmouel.chouterm

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect

// Kitty graphics placements in drawing order, with the bitmaps they show.
internal class TerminalImages(private val placements: IntArray, private val bitmaps: Map<Long, Bitmap>) {
    private val src = Rect()
    private val dst = Rect()

    // Draws one layer, skipping placements that miss the vertical band.
    fun draw(canvas: Canvas, layer: Int, cellWidth: Int, cellHeight: Int, paint: Paint, from: Int, to: Int) {
        val p = placements
        for (i in p.indices step FIELDS) {
            if (p[i + 3] != layer) continue
            val top = p[i + 5] * cellHeight + p[i + 7]
            if (top >= to || top + p[i + 9] <= from) continue
            val bitmap = bitmaps[generation(p, i)] ?: continue
            src.set(p[i + 10], p[i + 11], p[i + 10] + p[i + 12], p[i + 11] + p[i + 13])
            val left = p[i + 4] * cellWidth + p[i + 6]
            dst.set(left, top, left + p[i + 8], top + p[i + 9])
            canvas.drawBitmap(bitmap, src, dst, paint)
        }
    }

    // The topmost image drawn at a point, in grid pixels.
    fun at(x: Int, y: Int, cellWidth: Int, cellHeight: Int): Bitmap? {
        val p = placements
        for (i in p.size - FIELDS downTo 0 step FIELDS) {
            val left = p[i + 4] * cellWidth + p[i + 6]
            val top = p[i + 5] * cellHeight + p[i + 7]
            if (x in left until left + p[i + 8] && y in top until top + p[i + 9]) {
                bitmaps[generation(p, i)]?.let { return it }
            }
        }
        return null
    }

    companion object {
        // Matches PLACEMENT_LEN in native/src/terminal/images.rs.
        const val FIELDS = 14
        // GhosttyImageLayer values.
        const val BELOW_BACKGROUND = 0
        const val BELOW_TEXT = 1
        const val ABOVE_TEXT = 2

        fun generation(p: IntArray, i: Int) = (p[i].toLong() shl 32) or (p[i + 1].toLong() and 0xffffffffL)
    }
}

// Lives on the session worker thread, which owns the native terminal.
internal class TerminalImageCache {
    // Ghostty never reuses an image generation, even across terminals.
    private var bitmaps = emptyMap<Long, Bitmap>()

    fun load(placements: IntArray): TerminalImages {
        val next = HashMap<Long, Bitmap>()
        for (i in placements.indices step TerminalImages.FIELDS) {
            val generation = TerminalImages.generation(placements, i)
            if (generation in next) continue
            (bitmaps[generation] ?: decode(placements[i + 2]))?.let { next[generation] = it }
        }
        bitmaps = next
        return TerminalImages(placements, next)
    }

    private fun decode(id: Int): Bitmap? {
        val pixels = TerminalNative.imagePixels(id) ?: return null
        val width = pixels[0]
        val height = pixels[1]
        if (width <= 0 || height <= 0) return null
        return Bitmap.createBitmap(pixels, 2, width, width, height, Bitmap.Config.ARGB_8888)
    }
}
