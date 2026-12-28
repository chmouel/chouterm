package com.chmouel.chouterm

import android.os.Handler

// A deterministic local peer for exercising input and output without an SSH host.
internal class LocalTerminal(private val worker: Handler, private val output: (ByteArray) -> Unit) {
    private val line = StringBuilder()
    private var cursor = 0
    private var alternate = false
    private var remaining = 0
    private val prompt = "\u001b]133;A\u0007" + "\u001b[38;2;97;221;177m❯\u001b[0m \u001b]133;B\u0007"
    private val done = "\u001b]133;D;0\u0007$prompt"

    fun start() {
        val recording = buildString {
            // Leave history above the welcome screen, even on a full-height phone.
            repeat(120) { append("\u001b[90mScrollback  ${it + 1}\u001b[0m\r\n") }
            append("\u001b]2;Local terminal\u0007\u001b]7;file://localhost/tmp\u0007\u001b[?2004h")
            append("\u001b[2J\u001b[H\u001b[1mChouTerm\u001b[0m  \u001b[90mlocal terminal\u001b[0m\r\n")
            append("libghostty-vt ${TerminalNative.version()}\r\n\r\n")
            for (color in 0..7) append("\u001b[${100 + color}m    ")
            append("\u001b[0m\r\n\r\n")
            append("Café  e\u0301  東京  한글  🌍  \uf07b  \ue0a0\r\n")
            append("\u001b[3mItalic\u001b[0m  \u001b[4mUnderline\u001b[0m  \u001b[1mBold\u001b[0m\r\n\r\n")
            append("\u001b]8;;https://ghostty.org/docs\u001b\\\u001b[96mGhostty docs\u001b[0m\u001b]8;;\u001b\\   https://example.org\r\n")
            append("Long press for copy and paste\r\n\r\n")
            append("Commands  alt  clear  copy  report  stress\r\n\r\n$prompt")
        }
        output(recording.toByteArray())
    }

    fun reply(bytes: ByteArray) {
        output(bytes.decodeToString().replace("\u001b", "ESC").toByteArray())
    }

    fun input(bytes: ByteArray) {
        if (alternate) {
            alternate = false
            output("\u001b[?1049l".toByteArray())
            return
        }
        val text = bytes.decodeToString()
        if (text.startsWith("\u001b[200~") && text.endsWith("\u001b[201~")) {
            val value = text.substring(6, text.length - 6).replace("\r\n", "\n")
                .replace("\r", "\n").replace("\n", "\r\n")
            insert(value)
            return
        }
        when (text) {
            "\r", "\n" -> {
                val command = line.toString()
                cursor = 0
                line.clear()
                output("\r\n\u001b]133;C\u0007".toByteArray())
                when (command) {
                    "copy" -> output("ChouTerm\r\n\u001b]52;c;Q2hvdVRlcm0=\u0007".toByteArray())
                    "clear" -> output("\u001b[2J\u001b[H".toByteArray())
                    "report" -> output("\u001b[6n".toByteArray())
                    "alt" -> {
                        output(done.toByteArray())
                        alternate = true
                        output("\u001b[?1049h\u001b[HAlternate screen\r\nPress any key to return".toByteArray())
                        return
                    }
                    "stress" -> {
                        if (remaining == 0) {
                            remaining = 200
                            burst()
                        }
                        return
                    }
                }
                output((if (command == "report") "\r\n$done" else done).toByteArray())
            }
            "\u001b[D" -> if (cursor > 0) {
                cursor = line.offsetByCodePoints(cursor, -1)
                output(bytes)
            }
            "\u001b[C" -> if (cursor < line.length) {
                cursor = line.offsetByCodePoints(cursor, 1)
                output(bytes)
            }
            "\u001b[3~" -> if (cursor < line.length) {
                line.delete(cursor, line.offsetByCodePoints(cursor, 1))
                output("\u001b[P".toByteArray())
            }
            "\u007f", "\b" -> if (cursor > 0) {
                val previous = line.offsetByCodePoints(cursor, -1)
                line.delete(previous, cursor)
                cursor = previous
                output("\b\u001b[P".toByteArray())
            }
            "\u0003" -> {
                remaining = 0
                cursor = 0
                line.clear()
                output("^C\r\n$prompt".toByteArray())
            }
            else -> {
                val visible = text.replace("\u001b", "^[").filter { !it.isISOControl() }
                insert(visible)
            }
        }
    }

    private fun insert(value: String) {
        val atEnd = cursor == line.length
        line.insert(cursor, value)
        cursor += value.length
        val echo = if (atEnd) value else "$value\u001b7${line.substring(cursor)}\u001b8"
        output(echo.toByteArray())
    }

    private fun burst() {
        if (remaining == 0) return
        val batch = 200 - remaining--
        output(buildString {
            repeat(100) { append("\u001b[36m${batch * 100 + it}\u001b[0m  ChouTerm  東京  e\u0301\r\n") }
            if (remaining == 0) append("20,000 lines\r\n$done")
        }.toByteArray())
        if (remaining > 0) worker.postDelayed(::burst, 16)
    }
}
