package com.chmouel.chouterm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class UploadedFile(val name: String, val path: String)

internal data class PendingUpload(val files: List<Uri>, val target: InputTarget?, val capture: File? = null)

internal fun remoteName(name: String): String {
    val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) }
    return UUID.randomUUID().toString().replace("-", "") + (extension?.let { ".$it" } ?: "")
}

internal fun Intent.isFileShare() = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
    (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE)

internal fun sharedFiles(intent: Intent): List<Uri> {
    if (!intent.isFileShare()) return emptyList()
    val streams = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> return emptyList()
    }
    val files: List<*> = streams.ifEmpty {
        intent.clipData?.let { clip -> List(clip.itemCount) { clip.getItemAt(it).uri }.filterNotNull() }.orEmpty()
    }
    return files.map { it as? Uri ?: return emptyList() }.distinct()
}

internal class Uploads(private val context: Context, private val model: TerminalModel, private val scope: CoroutineScope) {
    private sealed interface SendResult {
        data class Success(val path: String) : SendResult
        data class Failure(val message: String) : SendResult
    }

    val pending = MutableStateFlow<PendingUpload?>(null)
    val status = MutableStateFlow<String?>(null)
    var pickerTarget: InputTarget? = null
    private var capture: File? = null
    private var cameraUri: Uri? = null

    fun prepareCamera(): Uri {
        val dir = File(context.cacheDir, "camera")
        dir.mkdirs()
        val file = File.createTempFile("photo-", ".jpg", dir)
        capture = file
        return FileProvider.getUriForFile(context, "${context.packageName}.camera", file).also { cameraUri = it }
    }

    fun cameraResult(success: Boolean) {
        picked(listOfNotNull(cameraUri?.takeIf { success }))
    }

    fun picked(files: List<Uri>) {
        val source = pickerTarget
        pickerTarget = null
        val photo = capture
        capture = null
        cameraUri = null
        if (files.isNotEmpty()) {
            if (source?.current(model) == true) offer(files.distinct(), source, photo)
            else model.error.value = "Terminal changed. Choose the files again."
        }
        if (photo != null && pending.value?.capture != photo) photo.delete()
    }

    fun dismiss(request: PendingUpload): Boolean {
        if (!pending.compareAndSet(request, null)) return false
        request.capture?.delete()
        return true
    }

    fun receive(intent: Intent) {
        if (!intent.isFileShare()) return
        val files = try { sharedFiles(intent) } catch (_: RuntimeException) { emptyList() }
        offer(files)
    }

    private fun offer(files: List<Uri>, target: InputTarget? = model.selected.value?.takeIf { it.canInput }?.inputTarget(),
        photo: File? = null) {
        when {
            files.isEmpty() || files.any { it.scheme != "content" || it.authority.isNullOrEmpty() } ->
                model.error.value = "Choose a file or image to upload."
            files.size > 10 -> model.error.value = "Choose up to 10 files at a time."
            pending.value?.target?.current(model) == true || status.value != null -> model.error.value = "Finish the current upload first."
            else -> pending.getAndUpdate { PendingUpload(files, target, photo) }?.capture?.delete()
        }
    }

    fun displayName(uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.take(160)?.filterNot(Char::isISOControl) else null
        }?.takeIf { it.isNotBlank() } ?: "File"
    } catch (_: Exception) { "File" }

    private fun sendFile(uri: Uri, target: InputTarget, name: String): SendResult {
        // Unlink before writing so even process death leaves no local copy.
        val temp = File.createTempFile("upload-", null, context.cacheDir)
        try {
            RandomAccessFile(temp, "rw").use { file ->
                check(temp.delete())
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (file.length() + count > 128L * 1024 * 1024) return SendResult.Failure("Choose a file under 128 MiB.")
                        file.write(buffer, 0, count)
                    }
                }
                if (!target.current(model)) return SendResult.Failure("Terminal changed. Upload cancelled.")
                file.seek(0)
                val response = ParcelFileDescriptor.dup(file.fd).use {
                    SshNative.upload(target.session.id, it.fd, name)
                } ?: return SendResult.Failure("Could not start file transfer.")
                return when {
                    response.startsWith("ok:") -> SendResult.Success(response.removePrefix("ok:"))
                    response.startsWith("err:") -> SendResult.Failure(response.removePrefix("err:"))
                    else -> SendResult.Failure("Unexpected file transfer response.")
                }
            }
        } finally {
            temp.delete()
        }
    }

    fun start(request: PendingUpload, names: List<String>) {
        val files = request.files
        val target = request.target ?: return
        if (files.isEmpty() || pending.value != request || status.value != null || !target.current(model)) return
        pending.value = null
        status.value = "Preparing upload…"
        scope.launch {
            val uploaded = mutableListOf<UploadedFile>()
            var failure: String? = null
            try {
                for ((index, uri) in files.withIndex()) {
                    if (!target.current(model)) break
                    val remote = remoteName(names[index])
                    status.value = "Uploading ${index + 1} of ${files.size} to ${target.session.host.name}"
                    when (val result = withContext(Dispatchers.IO) { sendFile(uri, target, remote) }) {
                        is SendResult.Success -> uploaded += UploadedFile(names[index], result.path)
                        is SendResult.Failure -> {
                            failure = result.message
                            return@launch
                        }
                    }
                }
                val session = target.session
                val paths = uploaded.joinToString(" ") { "'${it.path}'" }
                val bytes = if (uploaded.size == files.size && target.current(model))
                    session.encodeUpload(paths, target.epoch) else null
                val sent = bytes != null && bytes.isNotEmpty() && withContext(Dispatchers.IO) {
                    target.current(model) && SshNative.insert(session.id, bytes, target.channel)
                }
                if (sent) {
                    session.uploads.value = (uploaded + session.uploads.value).take(10)
                } else {
                    failure = "Terminal changed or disconnected. Could not confirm path insertion."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = "Could not read or upload the selected file."
            } finally {
                request.capture?.delete()
                failure?.let { message ->
                    model.error.value = if (uploaded.isEmpty()) message else message + "\n\nUploaded to " + target.session.host.endpoint +
                        "\n" + uploaded.joinToString("\n") { it.path }
                }
                status.value = null
            }
        }
    }
}
