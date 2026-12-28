package com.chmouel.chouterm

internal object TerminalNative {
    init {
        System.loadLibrary("chouterm")
    }

    external fun version(): String
    external fun resize(cols: Int, rows: Int, width: Int, height: Int)
    external fun write(data: ByteArray)
    external fun scroll(delta: Int)
    external fun key(key: Int, mods: Int, text: ByteArray, base: Int): ByteArray
    external fun replies(): ByteArray
    external fun frame(full: Boolean): IntArray
    external fun close()
}
