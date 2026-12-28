package com.chmouel.chouterm

internal object SshNative {
    init { System.loadLibrary("chouterm") }

    external fun reserve(id: Long)
    external fun open(id: Long, share: Long, address: String, port: Int, user: String,
        fingerprint: String, password: String, key: String, cols: Int, rows: Int, w: Int, h: Int): String?
    external fun read(id: Long): ByteArray?
    external fun send(id: Long, data: ByteArray): Boolean
    external fun resize(id: Long, cols: Int, rows: Int, w: Int, h: Int): Boolean
    external fun close(id: Long)
}
