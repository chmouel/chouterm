package com.chmouel.chouterm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

@Composable
internal fun HerdrPalette(dismiss: () -> Unit, layout: CoreLayout? = null,
    bindings: Map<String, String> = emptyMap(), accent: Color = MaterialTheme.colorScheme.primary,
    choose: (String) -> Unit) {
    FullScreen(dismiss) {
        val colors = MaterialTheme.colorScheme
        val list = rememberLazyListState()
        val focus = remember { FocusRequester() }
        val fieldState = rememberTextFieldState()
        val query = fieldState.text.toString()
        var shortcuts by remember { mutableStateOf(bindings.isNotEmpty() && query.isEmpty()) }
        var selected by remember(query) { mutableIntStateOf(0) }
        val choices = remember(query, bindings, layout) {
            matchingActions(query, bindings, layout) +
                if (query.trim().split(Regex("\\s+")).all { "Pasteboard clipboard history".contains(it, ignoreCase = true) })
                    listOf("pasteboard") else emptyList()
        }
        val highlight = selected.coerceAtMost(choices.lastIndex)
        fun submit() {
            if (shortcuts && query.isEmpty()) {
                shortcuts = false
                bindings["prefix+enter"]?.let(choose)
            } else choices.getOrNull(highlight)?.let(choose)
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
        LaunchedEffect(query) {
            if (query.isNotEmpty() && shortcuts) {
                shortcuts = false
                if (query.length == 1) bindings[prefixBinding(query)]?.let(choose)
            }
        }
        LaunchedEffect(query, highlight) {
            if (highlight >= 0 && (highlight == 0 || list.layoutInfo.visibleItemsInfo.none { it.index == highlight })) {
                list.scrollToItem(highlight)
            }
        }
        BackHandler(query.isNotEmpty()) { fieldState.clearText() }
        Surface(Modifier.fillMaxSize(), color = colors.surface) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp).heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) { Glyph(R.drawable.ic_close, "Close") }
                    Text(if (layout == null) "Choose a command" else "Commands", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    if (shortcuts) KeyIcon(keyIcon("prefix")!!, "Prefix", 22.dp, accent)
                }
                BasicTextField(fieldState, Modifier.fillMaxWidth().padding(horizontal = 14.dp).focusRequester(focus)
                    .semantics { contentDescription = "Search commands" }
                    .background(colors.surfaceContainerHigh, CircleShape)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            shortcuts = false
                        }
                    }.onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Escape -> dismiss()
                            Key.DirectionDown, Key.DirectionUp -> {
                                shortcuts = false
                                val step = if (event.key == Key.DirectionDown) 1 else -1
                                selected = (highlight + step).coerceIn(0, choices.lastIndex.coerceAtLeast(0))
                            }
                            Key.Enter, Key.NumPadEnter -> submit()
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    }, lineLimits = TextFieldLineLimits.SingleLine, cursorBrush = SolidColor(accent),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    onKeyboardAction = { submit() },
                    decorator = { field ->
                        Row(Modifier.heightIn(min = 50.dp).padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            KeyIcon(search, null, 21.dp, colors.onSurfaceVariant)
                            Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                if (query.isEmpty()) Text(if (shortcuts) "Tap to search or press a shortcut" else "Search commands",
                                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                                field()
                            }
                            if (query.isNotEmpty()) IconButton(onClick = { fieldState.clearText() }) { Glyph(R.drawable.ic_close, "Clear") }
                        }
                    })
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(10.dp)) {
                    if (choices.isEmpty()) item { Text("No matching commands", Modifier.padding(16.dp), color = colors.onSurfaceVariant) }
                    itemsIndexed(choices, key = { _, command -> command }) { index, command ->
                        val hotkey = bindings.entries.firstOrNull { it.value == command }?.key?.substringAfter('+')
                        val active = !shortcuts && index == highlight
                        val tint = if (command == "tab.close") colors.error else accent
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(if (active) accent.copy(alpha = .13f) else Color.Transparent)
                            .clickable { choose(command) }.heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            val icon = when (command.substringBefore('.')) {
                                "space" -> stack
                                "agent" -> robot
                                "tab" -> "M3 5H21V19H3Z M3 9H21 M10 5V9"
                                "pane" -> "M3 5H21V19H3Z M12 5V19"
                                "pasteboard" -> keyIcon("pasteboard")!!
                                else -> search
                            }
                            KeyIcon(icon, null, 21.dp, tint)
                            Column(Modifier.weight(1f)) {
                                Text(if (command == "pasteboard") "Pasteboard" else herdrActions.getValue(command).label, style = MaterialTheme.typography.bodyLarge)
                                if (layout == null) Text(command, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            if (hotkey != null) Text(hotkey.replace("shift-", "⇧"),
                                Modifier.background(colors.surfaceContainerHigh, RoundedCornerShape(7.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}
