package com.chmouel.chouterm

import java.io.ByteArrayOutputStream

private const val plain = "`-=[]\\;',./0123456789"
private const val shifted = "~_+{}|:\"<>?)!@#\$%^&*("
private val punctuationCodes = listOf(1, 46, 16, 3, 4, 2, 49, 48, 5, 47, 50)

internal fun KeyAction.Shortcut.encode(encodeKey: (Int, Int, ByteArray, Int) -> ByteArray): ByteArray {
    val batch = ByteArrayOutputStream()
    for ((key, mods) in steps) {
        val special = keyCodes[key]
        val bytes = if (special != null) encodeKey(special, mods, byteArrayOf(), 0) else {
            val char = if (key == "space") ' ' else (symbols[key] ?: key).single()
            val base = plain.getOrNull(shifted.indexOf(char)) ?: char
            val code = when (base) {
                in 'a'..'z' -> 20 + (base - 'a')
                in '0'..'9' -> 6 + (base - '0')
                ' ' -> 63
                else -> punctuationCodes[plain.indexOf(base)]
            }
            val text = if (mods and 1 == 0) char else shifted.getOrNull(plain.indexOf(base)) ?: base.uppercaseChar()
            encodeKey(code, mods, text.toString().toByteArray(), base.code)
        }
        if (bytes.isEmpty()) return byteArrayOf()
        batch.write(bytes)
    }
    return batch.toByteArray()
}
