package com.chmouel.chouterm

import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private enum class Stage { Ready, Downloading, Loading, Listening, Finishing }
private const val rate = 16000
private val recording = Mutex()
private val spokenSlashCommand = Regex("""slash[,.]? +([a-z][a-z0-9_-]*)[.!?]?""", RegexOption.IGNORE_CASE)

internal fun dictationText(text: String): String {
    val command = spokenSlashCommand.matchEntire(text.trim()) ?: return text
    return "/" + command.groupValues[1].lowercase()
}

// Start capture on the first native read, after model loading. Reserve one queue
// slot for the empty finish frame so it always follows the last captured audio.
internal suspend fun streamSpeech(
    capture: suspend ((ShortArray) -> Boolean) -> Unit,
    decode: (Supplier<ShortArray?>) -> String?,
): String? = coroutineScope {
    val frames = ArrayBlockingQueue<ShortArray>(1201) // 1.92 MB of 50 ms frames plus the finish marker.
    val worker = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        capture { frame ->
            frames.add(frame)
            frames.remainingCapacity() > 1
        }
    }
    worker.invokeOnCompletion { frames.add(ShortArray(0)) }
    val job = coroutineContext.job
    try {
        decode {
            worker.start()
            if (!job.isActive) return@decode null
            frames.take().takeIf { job.isActive }
        }
    } finally {
        worker.cancel()
    }
}

internal suspend fun withDictationFocus(context: Context, capture: suspend () -> Unit) {
    val manager = context.getSystemService(AudioManager::class.java)
    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build())
        .build()
    val granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    try {
        capture()
    } finally {
        if (granted) manager.abandonAudioFocusRequest(request)
    }
}

@SuppressLint("MissingPermission") // The record button checks permission before starting capture.
private suspend fun record(stop: () -> Boolean, level: (Int, Float) -> Unit, emit: (ShortArray) -> Boolean,
    onFull: () -> Unit) {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(rate, channel, encoding)
    check(minimum > 0)
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, encoding,
        maxOf(minimum, rate * 4))
    var samples = 0L
    try {
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        while (!stop()) {
            currentCoroutineContext().ensureActive()
            val frame = ShortArray(rate / 20)
            val n = recorder.read(frame, 0, frame.size)
            check(n > 0)
            var peak = 0
            for (i in 0 until n) peak = maxOf(peak, abs(frame[i].toInt()))
            samples += n
            if (!emit(if (n == frame.size) frame else frame.copyOf(n))) {
                onFull()
                break
            }
            level((samples / rate).toInt(), sqrt(peak / 32768f))
        }
    } finally {
        recorder.release()
    }
}

@Composable
internal fun DictationDialog(dismiss: () -> Unit, insert: ((String) -> Unit)? = null) {
    val configuring = insert == null
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("speech", Context.MODE_PRIVATE) }
    val dir = remember { File(context.noBackupFilesDir, "tinyasr").apply { mkdirs() } }
    var selected by remember {
        val saved = preferences.getStringSet("languages", null).orEmpty().intersect(speechLanguages.toSet())
        val language = Locale.getDefault().language
        mutableStateOf(saved.ifEmpty { setOf(language.takeIf { it in speechLanguages } ?: "en") })
    }
    var choosing by remember { mutableStateOf(configuring) }
    var detected by remember { mutableStateOf("") }
    val stop = remember { AtomicBoolean() }
    val label = selected.sortedBy(::languageName).joinToString(" · ", limit = 3) { languageName(it) }
    var stage by remember { mutableStateOf(Stage.Ready) }
    var error by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var transcript by remember { mutableStateOf("") }
    var seconds by remember { mutableIntStateOf(0) }
    var levels by remember { mutableStateOf(List(48) { 0f }) }
    val scope = rememberCoroutineScope()
    fun cancel() {
        scope.cancel()
        dismiss()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val packs = remember(selected) { speechPacks(selected, dir) }
    val missing = remember(packs, stage) { speechDownloads(packs, dir) }
    val bytes = missing.sumOf { it.size }
    fun start(action: Stage) {
        if (stage != Stage.Ready) return
        stage = action
        scope.launch {
            val ui = this
            try {
                when (action) {
                    Stage.Downloading -> {
                        withContext(Dispatchers.IO) {
                            var done = 0
                            for (part in missing) {
                                part.download(dir) {
                                    val fraction = (done + it).toFloat() / bytes
                                    ui.launch { progress = fraction }
                                }
                                done += part.size
                            }
                        }
                        if (configuring) dismiss()
                    }
                    Stage.Loading -> {
                        if (insert == null) return@launch
                        stop.set(false)
                        val text = recording.withLock {
                            withContext(Dispatchers.IO) {
                                streamSpeech(capture = { emit ->
                                    withDictationFocus(context) {
                                        record(stop::get, { elapsed, peak ->
                                            ui.launch {
                                                if (stage == Stage.Loading) stage = Stage.Listening
                                                seconds = elapsed
                                                levels = levels.drop(1) + peak
                                            }
                                        }, emit) {
                                            ui.launch {
                                                error = "Recording stopped so recognition can catch up."
                                                stage = Stage.Finishing
                                            }
                                        }
                                    }
                                }) { source ->
                                    val paths = JSONObject(packs.mapValues { it.value.file(dir).path })
                                    TerminalNative.transcribe(paths.toString(), detector.file(dir).path,
                                        identifier.file(dir).path, source) { language, text ->
                                        ui.launch {
                                            detected = language
                                            transcript = dictationText(text)
                                        }
                                    }
                                }
                            }
                        }
                        if (!text.isNullOrBlank()) {
                            insert(dictationText(text))
                            dismiss()
                            return@launch
                        }
                        error = if (text == null) "Couldn’t open the speech model." else "No speech detected. Try again."
                    }
                    else -> return@launch
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = when (stage) {
                    Stage.Downloading -> "Download failed. Check your connection and free space."
                    Stage.Loading, Stage.Listening -> "Microphone unavailable. Check your microphone access."
                    else -> "Couldn’t transcribe the recording."
                }
            } finally {
                stage = Stage.Ready
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) start(Stage.Loading)
        else error = "Allow microphone access in Android settings to dictate."
    }

    fun begin() {
        error = null
        if (bytes > 0) {
            preferences.edit { putStringSet("languages", selected) }
            progress = 0f
            start(Stage.Downloading)
        } else if (!configuring) {
            detected = ""
            transcript = ""
            seconds = 0
            levels = List(48) { 0f }
            if (context.checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                start(Stage.Loading)
            else permission.launch(RECORD_AUDIO)
        }
    }

    // Only a new mic tap starts capture. Returning to Ready after an error must not retry.
    LaunchedEffect(Unit) {
        if (!configuring && missing.isEmpty()) begin()
    }

    fun dismissPanel() {
        if (choosing && !configuring) choosing = false else cancel()
    }
    FullScreen(::dismissPanel) {
        val view = LocalView.current
        DisposableEffect(view, stage != Stage.Ready) {
            val previous = view.keepScreenOn
            if (stage != Stage.Ready) view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
        Box(Modifier.fillMaxSize().imePadding().statusBarsPadding(), contentAlignment = Alignment.BottomCenter) {
            if (stage == Stage.Ready) Box(Modifier.matchParentSize().clickable(
                interactionSource = null, indication = null, onClick = ::dismissPanel
            ).clearAndSetSemantics {})
            Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (choosing) {
                        LanguagePicker(selected, dir, ::dismissPanel) {
                            preferences.edit { putStringSet("languages", it) }
                            if (configuring && speechDownloads(speechPacks(it, dir), dir).isEmpty()) {
                                dismiss()
                            } else {
                                selected = it
                                error = null
                                choosing = false
                            }
                        }
                    } else {
                        DictationPanel(stage, label, selected.size > 1, bytes, progress, error, detected,
                            transcript, seconds, levels, { choosing = true }, ::cancel) {
                            if (stage == Stage.Ready) begin()
                            else if (stage == Stage.Listening) {
                                stop.set(true)
                                stage = Stage.Finishing
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val globe = "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2 M2 12H22 M12 2C6 7 6 17 12 22C18 17 18 7 12 2"
private const val downloadIcon = "M12 3V15 M7 10L12 15L17 10 M4 16V20H20V16"

@Composable
private fun PanelActions(cancel: () -> Unit, label: String?, icon: String? = null,
    enabled: Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        TextButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (label != null) Button(onClick = action, enabled = enabled, shape = MaterialTheme.shapes.medium,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(12.dp)) {
            if (icon != null) {
                KeyIcon(icon, null, 19.dp, filled = icon == mic || icon == stopIcon)
                Spacer(Modifier.width(8.dp))
            }
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
    }
}

private const val stopIcon = "M5 5H19V19H5Z"

@Composable
private fun ColumnScope.DictationPanel(stage: Stage, label: String, multilingual: Boolean, bytes: Int,
    progress: Float, error: String?, detected: String, transcript: String, seconds: Int, levels: List<Float>,
    choose: () -> Unit, cancel: () -> Unit, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val live = stage == Stage.Listening || stage == Stage.Finishing
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        KeyIcon(mic, null, 22.dp, if (stage == Stage.Listening) colors.error else colors.primary, filled = true)
        Spacer(Modifier.width(10.dp))
        Text(when (stage) {
            Stage.Ready -> "Offline dictation"
            Stage.Downloading -> "Downloading languages"
            Stage.Listening -> "Listening"
            Stage.Loading -> "Preparing microphone…"
            Stage.Finishing -> "Finishing…"
        }, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        if (live) Text("%d:%02d".format(seconds / 60, seconds % 60),
            style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
    }
    if (live) {
        val scroll = rememberScrollState()
        LaunchedEffect(transcript, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
        Text(transcript.ifBlank { "Speak now…" },
            Modifier.fillMaxWidth().weight(1f, fill = false).height(124.dp).verticalScroll(scroll),
            style = MaterialTheme.typography.headlineSmall.copy(fontSize = 21.sp, lineHeight = 30.sp),
            color = if (transcript.isBlank()) colors.onSurfaceVariant else colors.onSurface)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(when {
                !multilingual -> label
                detected.isEmpty() -> "Detecting…"
                else -> languageName(detected)
            }, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                modifier = Modifier.widthIn(max = 132.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (stage == Stage.Finishing) LinearProgressIndicator(Modifier.weight(1f))
            else Canvas(Modifier.weight(1f).height(44.dp)) {
                val step = size.width / levels.size
                levels.forEachIndexed { index, value ->
                    val x = step * (index + .5f)
                    val height = value * size.height * .45f
                    drawLine(colors.primary.copy(alpha = .32f + .68f * (index + 1) / levels.size),
                        Offset(x, center.y - height), Offset(x, center.y + height), step * .55f, StrokeCap.Round)
                }
            }
        }
        error?.let { Text(it, color = colors.error) }
    } else Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (stage == Stage.Ready) {
            Surface(onClick = choose, shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerHigh) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    KeyIcon(globe, null, 20.dp, colors.onSurfaceVariant)
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("Change", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                }
            }
            Text(when {
                bytes > 0 -> "Download the speech models once. Your voice stays on this device."
                multilingual -> "Pause briefly to switch languages. You can edit the text before sending."
                else -> "Review and edit your draft before sending."
            }, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            error?.let { Text(it, color = colors.error) }
        } else if (stage == Stage.Downloading) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("%.1f / %.1f MB".format(progress * bytes / 1e6, bytes / 1e6), color = colors.onSurfaceVariant)
                Text("%d%%".format((progress * 100).toInt()), color = colors.primary)
            }
        } else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    when (stage) {
        Stage.Ready -> if (bytes > 0) PanelActions(cancel, "Download %.1f MB".format(bytes / 1e6), downloadIcon, action = action)
            else PanelActions(cancel, "Record", mic, action = action)
        Stage.Listening -> PanelActions(cancel, "Finish", stopIcon, action = action)
        else -> PanelActions(cancel, null, action = action)
    }
}

@Composable
private fun ColumnScope.LanguagePicker(selected: Set<String>, dir: File, dismiss: () -> Unit, apply: (Set<String>) -> Unit) {
    var checked by remember { mutableStateOf(selected) }
    var query by remember { mutableStateOf("") }
    val languages = remember(selected) { speechLanguages.sortedByDescending { it in selected } }
    val sizes = remember(dir) {
        speechLanguages.associateWith { code ->
            val pack = speechPacks(setOf(code), dir).getValue(code)
            if (pack.installed(dir)) "Installed" else "%.1f MB".format(pack.size / 1e6)
        }
    }
    val total = remember(checked) {
        if (checked.isEmpty()) 0 else speechDownloads(speechPacks(checked, dir), dir).sumOf { it.size }
    }
    val filtered = remember(query) {
        languages.filter { code ->
            languageName(code).contains(query.trim(), true) ||
                Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).contains(query.trim(), true)
        }
    }
    Text("Dictation languages", style = MaterialTheme.typography.titleLarge)
    OutlinedTextField(query, { query = it }, singleLine = true, shape = MaterialTheme.shapes.medium,
        leadingIcon = { KeyIcon(keyIcon("search")!!, null, 20.dp) },
        placeholder = { Text("Search languages") }, modifier = Modifier.fillMaxWidth())
    if (filtered.isEmpty()) Text("No matching languages", Modifier.padding(vertical = 8.dp))
    LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 288.dp)) {
        items(filtered, key = { it }) { code ->
            val active = code in checked
            Row(Modifier.fillMaxWidth().toggleable(active, role = Role.Checkbox) {
                checked = if (it) checked + code else checked - code
            }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(languageName(code), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(sizes.getValue(code), Modifier.padding(horizontal = 12.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Checkbox(active, onCheckedChange = null)
            }
        }
    }
    HorizontalDivider()
    Text(when {
        checked.isEmpty() -> "Choose at least one language"
        total == 0 -> "Ready offline"
        else -> "Download · %.1f MB total".format(total / 1e6)
    }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    PanelActions(dismiss, "Done (${checked.size})", enabled = checked.isNotEmpty()) { apply(checked) }
}
