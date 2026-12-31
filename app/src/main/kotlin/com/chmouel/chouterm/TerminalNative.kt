package com.chmouel.chouterm

import java.util.function.BiConsumer
import java.util.function.Supplier

internal object TerminalNative {
    init {
        System.loadLibrary("chouterm")
    }

    external fun transcribe(packs: String, detector: String, identifier: String,
        source: Supplier<ShortArray?>, preview: BiConsumer<String, String>): String?
    external fun version(): String
    external fun resize(cols: Int, rows: Int, width: Int, height: Int)
    fun applyStyle(style: Appearance) = configure(style.light, style.cursor, style.history, style.colors.toIntArray())
    private external fun configure(light: Boolean, cursor: Int, lines: Int, colors: IntArray)
    external fun switchPane(previous: Long, next: Long)
    external fun dropPane(channel: Long)
    external fun idleOutput(packet: ByteArray): String?
    external fun restore(packet: ByteArray): IntArray?
    external fun write(data: ByteArray): Boolean
    external fun mouse(x: Int, y: Int, lines: Int): ByteArray?
    external fun commandCursor(x: Int, y: Int): ByteArray?
    external fun scroll(delta: Int): Boolean
    external fun key(key: Int, mods: Int, text: ByteArray, base: Int): ByteArray
    external fun paste(text: ByteArray): ByteArray
    external fun selectionFrame(delta: Int): IntArray?
    external fun selectedText(start: Int, end: Int, cols: Int): String?
    external fun endSelection()
    external fun clipboard(): String?
    external fun notifications(): String?
    external fun link(x: Int, y: Int): String?
    external fun history(): String?
    external fun lastOutput(): String?
    external fun metadata(title: Boolean): String?
    external fun replies(): ByteArray
    external fun frame(full: Boolean): IntArray
    external fun images(): IntArray?
    external fun imagePixels(id: Int): IntArray?
    external fun close()
}
