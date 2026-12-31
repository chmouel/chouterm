package com.chmouel.chouterm

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import androidx.core.net.toUri
import android.widget.Toast
import java.net.URI
import java.net.URISyntaxException

private val webAddress = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

private fun Char.isHiddenControl() = isISOControl() || category == CharCategory.FORMAT || this == '\u2028' || this == '\u2029'

internal fun pasteConfirmation(text: String, always: Boolean): String? = when {
    text.any(Char::isISOControl) -> "Paste may run commands"
    always -> "Paste into terminal?"
    else -> null
}

internal fun directoryPath(value: String): String? {
    val path = if (value.startsWith("file://", ignoreCase = true)) {
        try {
            URI(value).path ?: return null
        } catch (_: URISyntaxException) {
            return null
        }
    } else value
    return path.takeIf { it.startsWith('/') && it.none(Char::isHiddenControl) }
}

internal fun webLink(text: String): String? {
    if (text.length > 8192 || text.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return null
    val uri = try {
        URI(text)
    } catch (_: URISyntaxException) {
        return null
    }
    return text.takeIf {
        uri.scheme?.lowercase() in listOf("http", "https") && !uri.host.isNullOrEmpty() && uri.userInfo == null
    }
}

internal fun addressAt(line: String, offset: Int): String? {
    val match = webAddress.findAll(line).firstOrNull { offset in it.range } ?: return null
    val address = match.value.trimEnd('.', ',', ';', '!', '?').let {
        if (it.endsWith(')') && it.count { c -> c == ')' } > it.count { c -> c == '(' }) it.dropLast(1) else it
    }
    return webLink(address)
}

internal fun preview(text: String, limit: Int = 512) = buildString {
    for (c in text.take(limit)) {
        if (c.isHiddenControl()) {
            append("\\u").append(c.code.toString(16).padStart(4, '0'))
        } else append(c)
    }
    if (text.length > limit) append("… (truncated)")
}

internal class TerminalActions(private val view: TerminalView, private val session: TerminalSession) {
    private val context = view.context
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)
    private var dialog: AlertDialog? = null

    private var outputOnFocus = false

    fun focused() {
        if (outputOnFocus) {
            outputOnFocus = false
            lastOutput()
        }
    }

    fun dismiss() {
        outputOnFocus = false
        dialog?.dismiss()
        dialog = null
    }

    private fun show(builder: AlertDialog.Builder) {
        if (!view.isAttachedToWindow || !view.isShown) return
        dismiss()
        dialog = builder.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun notify(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    private fun copy(text: String) {
        if (text.toByteArray().size > MAX_BYTES) return notify("Selection too large")
        context.copyToClipboard(text)
    }

    fun export(text: String?, share: Boolean) {
        if (text == null || text.toByteArray().size > MAX_BYTES) return notify("Selection too large")
        if (text.isEmpty()) return notify("No text selected")
        if (!share) return copy(text)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        try {
            context.startActivity(Intent.createChooser(send, null))
        } catch (_: ActivityNotFoundException) {
            notify("No sharing apps available")
        }
    }

    fun sendToAgent(text: String?) {
        if (text == null || text.toByteArray().size > MAX_BYTES) return notify("Selection too large")
        if (text.isEmpty()) return notify("No text selected")
        view.sendToAgent(text)
    }

    fun offerCopy(text: String) {
        if (!view.hasWindowFocus() || dialog?.isShowing == true) return
        show(AlertDialog.Builder(context).setTitle("Copy from terminal?")
            .setMessage(preview(text)).setPositiveButton("Copy") { _, _ -> copy(text) })
    }

    fun paste(value: String? = null) = paste(session.inputTarget(), value)

    fun paste(target: InputTarget, value: String?, confirm: ((() -> Unit) -> Unit)? = null,
        pasted: () -> Unit = {}) {
        if (!target.current()) return
        val text = value ?: clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        if (text.isNullOrEmpty()) return notify("No text on clipboard")
        if (text.length > MAX_BYTES || text.toByteArray().size > MAX_BYTES) return notify("Paste too large")
        val send = {
            if (target.current()) {
                view.paste(target, text)
                pasted()
            }
        }
        val title = pasteConfirmation(text, view.style.confirmAll)
        if (title != null) {
            if (confirm != null) confirm(send)
            else show(AlertDialog.Builder(context).setTitle(title)
                .setMessage(preview(text)).setPositiveButton("Paste") { _, _ -> send() })
        } else send()
    }

    fun link(target: String) {
        val address = webLink(target)
        val builder = AlertDialog.Builder(context).setTitle("Link destination").setMessage(preview(target))
            .setNeutralButton("Copy link") { _, _ -> copy(target) }
        if (address != null && target.length <= 512) builder.setPositiveButton("Open") { _, _ ->
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, address.toUri().normalizeScheme())
                    .addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                notify("No browser available")
            }
        }
        show(builder)
    }

    fun menu(line: String, uri: String?) {
        val items = linkedMapOf<String, () -> Unit>("Paste" to { paste() }, "Pasteboard" to view::openPasteboard)
        items["Show keyboard"] = { view.performClick() }
        if (line.isNotBlank()) items["Copy line"] = { copy(line) }
        items["Copy last output"] = ::requestLastOutput
        if (uri != null) items["Link actions"] = { link(uri) }
        val epoch = view.generation
        items[if (session.suggestions) "Disable suggestions" else "Enable suggestions"] = view::toggleSuggestions
        session.query({ listOfNotNull(metadata(true), metadata(false)) }) { info ->
            if (epoch != view.generation || !view.hasWindowFocus()) return@query
            val title = info.joinToString("\n") { preview(it, 80) }
            show(AlertDialog.Builder(context).setTitle(title.ifBlank { "Terminal" })
                .setItems(items.keys.toTypedArray()) { _, i -> items.values.elementAt(i)() })
        }
    }

    fun requestLastOutput() {
        // A dialog or dropdown owns focus until Android finishes dismissing it.
        if (view.hasWindowFocus()) lastOutput() else outputOnFocus = true
    }

    fun lastOutput() {
        val epoch = view.generation
        session.query({ lastOutput() }) { value ->
            if (epoch != view.generation || !view.isShown) return@query
            if (value.isNullOrEmpty()) view.selectOutput() else copy(value)
        }
    }

    companion object {
        const val MAX_BYTES = 256 * 1024
    }
}
