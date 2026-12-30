package com.chmouel.chouterm

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.view.InputDevice
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

// Claim vertical motion before a child key can click on release. Leave horizontal drags to the row or pager.
internal fun Modifier.toolbarSwipe(herdr: Boolean, toggle: () -> Unit) = semantics {
    customActions = listOf(CustomAccessibilityAction(if (herdr) "Show custom keyboard" else "Show compact keyboard") {
        toggle()
        true
    })
}.pointerInput(herdr) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var vertical = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.singleOrNull() ?: return@awaitEachGesture
            if (change.id != down.id || change.isConsumed) return@awaitEachGesture
            val delta = change.position - down.position
            if (!vertical && delta.getDistance() > viewConfiguration.touchSlop) {
                if (abs(delta.x) >= abs(delta.y)) return@awaitEachGesture
                vertical = true
            }
            if (vertical) change.consume()
            if (!change.pressed) {
                if (vertical && delta.y >= 28.dp.toPx() && delta.y > abs(delta.x)) toggle()
                break
            }
        }
    }
}

private val barKeys = listOf(
    "esc", "shift", "ctrl", "alt", "tab", "⇧tab", "arrows",
    "^C", "^D", "^Z", "^L", "|", "~",
    "/", "-", "home", "end", "pgup", "pgdn",
)
private const val pencil = "M3 17L15 5L19 9L7 21H3Z M5 18L15 8L16 9L6 19H5Z M16 4L18 2Q19 1 20 2L22 4Q23 5 22 6L20 8Z"
private const val barKeyboard = "M4 2H20Q22 2 22 4V14Q22 16 20 16H4Q2 16 2 14V4Q2 2 4 2Z " +
    "M5 5h2v2H5Z M8 5h2v2H8Z M11 5h2v2H11Z M14 5h2v2H14Z M17 5h2v2H17Z " +
    "M5 8h2v2H5Z M8 8h2v2H8Z M11 8h2v2H11Z M14 8h2v2H14Z M17 8h2v2H17Z M8 12h8v2H8Z"
private const val arrows = "M12 1L17 6H14V9H10V6H7Z M12 23L7 18H10V15H14V18H17Z M1 12L6 7V10H9V14H6V17Z M23 12L18 17V14H15V10H18V7Z"
private const val paperclip = "M17 7V17A5 5 0 0 1 7 17V5A3.5 3.5 0 0 1 14 5V17A1 1 0 0 1 12 17V7"
private const val clipboard = "M9 4H4V21H20V4H15 M9 4H15V7H9Z M10 4A2 2 0 0 1 14 4"
private const val mic = "M9 5A3 3 0 0 1 15 5V11A3 3 0 0 1 9 11Z M5 11H7A5 5 0 0 0 17 11H19A7 7 0 0 1 13 18V22H11V18A7 7 0 0 1 5 11"
private const val enter = "M19 7H21V13H6L10 17L8.5 18.5L2 12L8.5 5.5L10 7L6 11H19Z"

private fun barAction(id: String): KeyAction = when {
    id.length == 1 -> KeyAction.Literal(id)
    id == "⇧tab" -> KeyAction.Shortcut(listOf(KeyStep("tab", 1)))
    id.startsWith("^") -> KeyAction.Shortcut(listOf(KeyStep(id.last().lowercaseChar().toString(), 2)))
    else -> KeyAction.Control(id)
}

@Composable
internal fun HerdrKeyBar(modifiers: Int, locked: Int, composing: Boolean, accent: Color,
    toggleCompose: () -> Unit, keyboard: () -> Unit, action: (KeyAction) -> Unit, modifier: Modifier = Modifier) {
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val ink = if (dark) Color(0xffececee) else Color(0xff18191c)
    val surface = if (dark) Color(0xff1e1f23) else Color.White
    val divider = if (dark) Color(0xff27282c) else Color(0xffebebed)
    val pill = Modifier.height(48.dp).clip(CircleShape).background(surface).border(1.dp, accent, CircleShape)
    val visible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val showEnter = !visible && !composing
    val buttonWidth = 38.dp
    Row(modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(pill.weight(1f)) {
            // Reserve the same keys per page when Enter moves to the soft keyboard or composer.
            val pageWidth = if (showEnter) maxWidth + buttonWidth + 1.dp else maxWidth
            val count = (pageWidth / 42.dp).toInt().coerceIn(3, 7)
            // Fit the compact Shift icon beside Esc without moving the other shortcuts to new pages.
            val pages = remember(count) {
                listOf(barKeys.take(count + 1)) + barKeys.drop(count + 1).chunked(count)
            }
            val pager = rememberPagerState { pages.size }
            HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                Row(Modifier.fillMaxSize().padding(horizontal = 5.dp)) {
                    pages[page].forEach { id ->
                        val key = Modifier.weight(if (id == "⇧tab") 1.2f else 1f).fillMaxHeight()
                        if (id == "arrows") {
                            ArrowPad(key, dark, ink, action)
                        } else {
                            val event = barAction(id)
                            val bit = modifierBits[id] ?: 0
                            val tint = if (modifiers and bit == 0) ink else if (dark) Color(0xffffa52d) else Color(0xffc15e00)
                            Box(key.semantics { contentDescription = event.description(emptyList()) }
                                .clickable { action(event) }, contentAlignment = Alignment.Center) {
                                if (id == "shift") KeyIcon(keyIcon(id)!!, null, 18.dp, tint)
                                else Text(id, color = tint, fontSize = 14.sp, fontWeight = FontWeight.Light,
                                    letterSpacing = 0.sp, maxLines = 1)
                                if (locked and bit != 0) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 7.dp)
                                    .size(9.dp, 2.dp).background(tint, CircleShape))
                            }
                        }
                    }
                }
            }
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(pages.size) { i ->
                    Spacer(Modifier.size(3.dp).background(if (pager.currentPage == i) ink else ink.copy(alpha = .22f), CircleShape))
                }
            }
        }
        Row(pill, verticalAlignment = Alignment.CenterVertically) {
            val button = Modifier.width(buttonWidth).fillMaxHeight()
            if (showEnter) {
                Box(button.clickable { action(KeyAction.Control("enter")) }, contentAlignment = Alignment.Center) {
                    KeyIcon(enter, "Enter", 22.dp, if (dark) Color(0xff80aaff) else Color(0xff316bee), filled = true)
                }
                Spacer(Modifier.size(1.dp, 24.dp).background(divider))
            }
            Box(button.clickable(onClick = keyboard), contentAlignment = Alignment.Center) {
                val icon = if (visible) "$barKeyboard M8 18H16L12 22Z" else barKeyboard
                Box(Modifier.padding(top = if (visible) 0.dp else 5.dp)) {
                    KeyIcon(icon, "Toggle keyboard", 22.dp, ink, filled = true)
                }
            }
            Spacer(Modifier.size(1.dp, 24.dp).background(divider))
            Box(button.clickable(onClick = toggleCompose), contentAlignment = Alignment.Center) {
                KeyIcon(pencil, if (composing) "Close composer" else "Compose", 20.dp, ink, filled = true)
            }
            Spacer(Modifier.size(1.dp, 24.dp).background(divider))
            Box(button.clickable { action(KeyAction.Control("dictate")) }, contentAlignment = Alignment.Center) {
                KeyIcon(mic, "Dictate message", 20.dp, ink, filled = true)
            }
        }
    }
}

@Composable
private fun ArrowPad(modifier: Modifier, dark: Boolean, ink: Color, action: (KeyAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var dismissedAt by remember { mutableLongStateOf(-1L) }
    Box(modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val up = waitForUpOrCancellation(PointerEventPass.Initial)
            // The same tap can dismiss the popup on down and reopen it on release.
            if (down.uptimeMillis <= dismissedAt) up?.consume()
        }
    }.clickable { open = !open }, contentAlignment = Alignment.Center) {
        KeyIcon(arrows, "Arrow keys", 20.dp, ink, filled = true)
        if (!open) return@Box
        BackHandler { open = false }
        Popup(alignment = Alignment.BottomCenter, offset = IntOffset(0, with(LocalDensity.current) { -72.dp.roundToPx() }),
            onDismissRequest = { dismissedAt = SystemClock.uptimeMillis(); open = false }) {
            DirectionKeys(dark, ink, action)
        }
    }
}

@Composable
private fun DirectionKeys(dark: Boolean, ink: Color, action: (KeyAction) -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), shadowElevation = 6.dp,
        color = if (dark) Color(0xff28292e) else Color(0xffeeeeef)) {
        Column(Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            @Composable fun padKey(id: String, path: String) {
                val event = KeyAction.Control(id)
                Box(Modifier.size(46.dp, 40.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (dark) Color(0xff1e1f23) else Color.White)
                    .clickable { action(event) }, contentAlignment = Alignment.Center) {
                    KeyIcon(path, event.description(emptyList()), 20.dp, ink)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                padKey("home", keyIcon("home")!!)
                padKey("arrow_up", "M7 15L12 10L17 15")
                padKey("end", keyIcon("end")!!)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                padKey("arrow_left", "M15 7L10 12L15 17")
                padKey("arrow_down", "M7 10L12 15L17 10")
                padKey("arrow_right", "M10 7L15 12L10 17")
            }
        }
    }
}

@Composable
internal fun MessageComposer(draft: TextFieldState, focus: FocusRequester, dictate: Boolean,
    onDictationChange: (Boolean) -> Unit, showMic: Boolean,
    attach: ((UploadSource) -> Unit)?, submit: () -> Unit) {
    val context = LocalContext.current
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val ink = if (dark) Color(0xffececee) else Color(0xff18191c)
    val blue = if (dark) Color(0xff80aaff) else Color(0xff316bee)
    val muted = if (dark) Color(0xffa4a4ac) else Color(0xff65656b)
    var confirm by remember { mutableStateOf(false) }
    fun insert(text: String) = draft.edit {
        val start = selection.min
        replace(start, selection.max, text)
        selection = TextRange(start + text.length)
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(::insert)
        }
    }
    fun recognizeSpeech() {
        try {
            speech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "Speech recognition unavailable", Toast.LENGTH_SHORT).show()
        }
    }
    val window = LocalActivity.current?.window
    val keyboard = LocalSoftwareKeyboardController.current
    var sentAt by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(dictate) {
        if (!dictate) return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= 36 && window != null && focus.requestFocus()) {
            keyboard?.show()
            // Let the composer establish its input connection before the keyboard gets the key.
            withFrameNanos { }
            if (window.decorView.hasWindowFocus()) {
                sentAt = SystemClock.uptimeMillis()
                val down = KeyEvent(sentAt, sentAt, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DICTATE, 0).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                window.injectInputEvent(down)
                window.injectInputEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            }
        } else recognizeSpeech()
        onDictationChange(false)
    }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        shape = RoundedCornerShape(24.dp), color = if (dark) Color(0xff1e1f23) else Color.White) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            BasicTextField(draft, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 17.dp).focusRequester(focus)
                .onPreviewKeyEvent {
                    // Only keys declined by the IME reach the focused text field.
                    val key = it.nativeKeyEvent
                    if (Build.VERSION.SDK_INT < 36 || key.keyCode != KeyEvent.KEYCODE_DICTATE || key.downTime != sentAt) {
                        return@onPreviewKeyEvent false
                    }
                    if (key.action == KeyEvent.ACTION_DOWN) recognizeSpeech()
                    true
                }
                .semantics { contentDescription = "Message" }, lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = ink), cursorBrush = SolidColor(blue),
                decorator = { field ->
                    Box {
                        if (draft.text.isEmpty()) Text("Message or command", color = muted, fontWeight = FontWeight.Light, fontSize = 17.sp)
                        field()
                    }
                })
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(modifier = Modifier.size(40.dp), onClick = {
                    val text = context.getSystemService(ClipboardManager::class.java).primaryClip
                        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
                    if (!text.isNullOrEmpty()) insert(text.toString())
                    else Toast.makeText(context, "No text on clipboard", Toast.LENGTH_SHORT).show()
                }) { KeyIcon(clipboard, "Paste into message", 24.dp, muted) }
                Box {
                    var choosing by remember { mutableStateOf(false) }
                    IconButton(modifier = Modifier.size(40.dp), onClick = { choosing = true }, enabled = attach != null) {
                        KeyIcon(paperclip, "Attach photo", 24.dp, muted)
                    }
                    DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                        DropdownMenuItem(text = { Text("Photo library") }, leadingIcon = {
                            KeyIcon("M3 3H21V21H3Z M5 17L10 11L13 14L16 10L20 17Z", null, 20.dp)
                        }, onClick = { choosing = false; attach?.invoke(UploadSource.Photos) })
                        DropdownMenuItem(text = { Text("Camera") }, leadingIcon = {
                            KeyIcon("M2 6H7L9 3H15L17 6H22V20H2Z M16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13", null, 20.dp)
                        }, onClick = { choosing = false; attach?.invoke(UploadSource.Camera) })
                    }
                }
                Spacer(Modifier.weight(1f))
                if (showMic) IconButton(modifier = Modifier.size(40.dp), onClick = { onDictationChange(true) },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = if (dark) Color(0xff2a2b30) else Color(0xffeeeeef))) {
                    KeyIcon(mic, "Dictate message", 19.dp, ink, filled = true)
                }
                IconButton(modifier = Modifier.size(40.dp), onClick = {
                    when {
                        draft.text.toString().toByteArray().size > TerminalActions.MAX_BYTES ->
                            Toast.makeText(context, "Message too large", Toast.LENGTH_SHORT).show()
                        draft.text.any { it.isISOControl() } -> confirm = true
                        else -> submit()
                    }
                }, enabled = attach != null && draft.text.isNotEmpty(),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = blue, disabledContainerColor = blue)) {
                    KeyIcon(enter, "Send message", 22.dp, if (dark) Color.Black else Color.White, filled = true)
                }
            }
        }
    }
    if (confirm) Confirm("Send message and press Enter?", preview(draft.text.toString()), "Send", { confirm = false }) {
        confirm = false
        submit()
    }
}
