package com.chmouel.chouterm

internal object SshNative {
    init { System.loadLibrary("chouterm") }

    external fun reserve(id: Long)
    external fun open(id: Long, share: Long, address: String, port: Int, user: String,
        fingerprint: String, password: String, key: String, cols: Int, rows: Int, w: Int, h: Int,
        coreFocus: String?, rexSocket: String): String?
    external fun read(id: Long): ByteArray?
    external fun send(id: Long, data: ByteArray, channel: Long): Boolean
    external fun git(id: Long, args: ByteArray, active: java.util.function.BooleanSupplier): ByteArray?
    external fun projects(id: Long, root: String): ByteArray?
    external fun upload(id: Long, fd: Int, name: String): String?
    external fun insert(id: Long, data: ByteArray, channel: Long): Boolean
    external fun select(id: Long, command: String): Boolean
    external fun resize(id: Long, cols: Int, rows: Int, w: Int, h: Int): Boolean
    external fun close(id: Long)
    external fun checkKey(key: String, passphrase: String): Boolean
}
