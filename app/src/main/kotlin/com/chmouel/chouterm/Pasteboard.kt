package com.chmouel.chouterm

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class PasteboardEntry(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val pinned: Boolean = false,
)

internal fun pasteboardTextAllowed(text: String) = text.isNotEmpty() &&
    text.length <= TerminalActions.MAX_BYTES && text.toByteArray().size <= TerminalActions.MAX_BYTES

internal fun List<PasteboardEntry>.trimPasteboard(): List<PasteboardEntry> {
    var recent = 0
    return filter { it.pinned || recent++ < 100 }
}

internal fun List<PasteboardEntry>.recordCopy(text: String): List<PasteboardEntry> {
    if (!pasteboardTextAllowed(text)) return this
    val entry = firstOrNull { it.text == text } ?: PasteboardEntry(text = text)
    return (listOf(entry) + filterNot { it.id == entry.id }).trimPasteboard()
}

internal fun List<PasteboardEntry>.searchPasteboard(query: String) =
    filter { it.text.contains(query, ignoreCase = true) }.sortedByDescending { it.pinned }

// Keep line breaks and indentation readable while exposing terminal and bidi controls.
internal fun pasteboardDisplay(text: String) = buildString {
    var offset = 0
    while (offset < text.length) {
        val code = text.codePointAt(offset)
        when {
            code == '\n'.code || code == '\t'.code -> appendCodePoint(code)
            Character.isISOControl(code) || Character.getType(code) == Character.FORMAT.toInt() || code == 0x2028 || code == 0x2029 -> {
                append("\\u")
                if (code > 0xffff) append('{').append(code.toString(16)).append('}')
                else append(code.toString(16).padStart(4, '0'))
            }
            else -> appendCodePoint(code)
        }
        offset += Character.charCount(code)
    }
}

internal fun pasteboardSnippetStart(text: String, query: String): Int {
    val match = if (query.isEmpty()) 0 else text.indexOf(query, ignoreCase = true).coerceAtLeast(0)
    val lineStart = text.lastIndexOf('\n', (match - 1).coerceAtLeast(0)) + 1
    return maxOf(lineStart.coerceAtMost(match), match - 80)
}

internal fun pasteboardSnippet(text: String, query: String): String {
    val start = pasteboardSnippetStart(text, query)
    val end = minOf(text.length, start + 800)
    return (if (start > 0) "… " else "") + pasteboardDisplay(text.historySlice(start, end)) +
        if (end < text.length) "…" else ""
}

internal class Pasteboard(private val file: AtomicFile, private val key: () -> SecretKey) {
    constructor(context: Context) : this(AtomicFile(File(context.noBackupFilesDir, "pasteboard")), ::pasteboardKey)

    val entries = MutableStateFlow<List<PasteboardEntry>>(emptyList())
    val loading = MutableStateFlow(true)
    val error = MutableStateFlow<String?>(null)
    private val changes = Channel<((List<PasteboardEntry>) -> List<PasteboardEntry>)?>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loaded = false

    init {
        scope.launch {
            val pending = mutableListOf<(List<PasteboardEntry>) -> List<PasteboardEntry>>()
            load()
            for (change in changes) {
                if (change != null) pending.add(change)
                if (!loaded && !load()) continue
                try {
                    val next = pending.fold(entries.value) { rows, mutation -> mutation(rows) }
                    if (next != entries.value) {
                        val rows = JSONArray(next.map {
                            JSONObject().put("id", it.id).put("text", it.text).put("pinned", it.pinned)
                        }).toString().toByteArray()
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE, key())
                        val sealed = cipher.iv + cipher.doFinal(rows)
                        val output = file.startWrite()
                        try {
                            output.write(sealed)
                            file.finishWrite(output)
                        } catch (e: Exception) {
                            file.failWrite(output)
                            throw e
                        }
                        entries.value = next
                    }
                    pending.clear()
                    error.value = null
                } catch (_: Exception) {
                    error.value = "Could not save pasteboard. Try again."
                }
            }
        }
    }

    private fun load(): Boolean {
        loading.value = true
        return try {
            val bytes = try { file.readFully() } catch (e: FileNotFoundException) {
                if (file.baseFile.exists()) throw e else null
            }
            if (bytes != null) {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
                val rows = JSONArray(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
                entries.value = List(rows.length()) { i ->
                    val row = rows.getJSONObject(i)
                    PasteboardEntry(row.getString("id"), row.getString("text"), row.getBoolean("pinned"))
                }.filter { pasteboardTextAllowed(it.text) }.distinctBy { it.text }.trimPasteboard()
            }
            loaded = true
            error.value = null
            true
        } catch (_: Exception) {
            error.value = "Could not read pasteboard. Saved entries have not been changed."
            false
        } finally {
            loading.value = false
        }
    }

    fun copy(text: String) { if (pasteboardTextAllowed(text)) changes.trySend { it.recordCopy(text) } }
    fun pin(id: String, pinned: Boolean) {
        changes.trySend { rows -> rows.map { if (it.id == id) it.copy(pinned = pinned) else it }.trimPasteboard() }
    }
    fun delete(id: String) { changes.trySend { rows -> rows.filterNot { it.id == id } } }
    fun retry() { changes.trySend(null) }
}

private fun pasteboardKey(): SecretKey {
    val alias = "chouterm.pasteboard"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()
}

internal val Context.pasteboard get() = (applicationContext as ChouTermApp).pasteboard

internal fun Context.copyToClipboard(text: String, label: String = "ChouTerm", board: Pasteboard = pasteboard) {
    if (!pasteboardTextAllowed(text)) {
        Toast.makeText(this, if (text.isEmpty()) "No text to copy" else "Selection too large", Toast.LENGTH_SHORT).show()
        return
    }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
    board.copy(text)
}
