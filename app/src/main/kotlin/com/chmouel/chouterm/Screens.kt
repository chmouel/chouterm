package com.chmouel.chouterm

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.WindowCompat

private val teal = Color(0xff70debd)

private val darkScheme = darkColorScheme(
    primary = teal, onPrimary = Color(0xff00382c),
    primaryContainer = Color(0xff005141), onPrimaryContainer = Color(0xff8cfad8),
    secondary = Color(0xffb1ccc2), onSecondary = Color(0xff1d352e),
    secondaryContainer = Color(0xff334b44), onSecondaryContainer = Color(0xffcde8de),
    tertiary = Color(0xffa9cbe3), onTertiary = Color(0xff0f3447),
    tertiaryContainer = Color(0xff294b5e), onTertiaryContainer = Color(0xffc5e7ff),
    background = Color(0xff101318), onBackground = Color(0xffdee3e9),
    surface = Color(0xff101318), onSurface = Color(0xffdee3e9),
    surfaceVariant = Color(0xff3f4945), onSurfaceVariant = Color(0xffbec9c3),
    surfaceContainerLowest = Color(0xff0b0e12), surfaceContainerLow = Color(0xff151a21),
    surfaceContainer = Color(0xff1a1f26), surfaceContainerHigh = Color(0xff242a31),
    surfaceContainerHighest = Color(0xff2f353c), outline = Color(0xff89938e),
    outlineVariant = Color(0xff3f4945),
)

private val lightScheme = lightColorScheme(
    primary = Color(0xff006b56), onPrimary = Color.White,
    primaryContainer = Color(0xff7ff8d6), onPrimaryContainer = Color(0xff002019),
    secondary = Color(0xff4b635b), onSecondary = Color.White,
    secondaryContainer = Color(0xffcde8de), onSecondaryContainer = Color(0xff072019),
    tertiary = Color(0xff416277), onTertiary = Color.White,
    tertiaryContainer = Color(0xffc5e7ff), onTertiaryContainer = Color(0xff001e2d),
    background = Color(0xfff6faf7), onBackground = Color(0xff171d1a),
    surface = Color(0xfff6faf7), onSurface = Color(0xff171d1a),
    surfaceVariant = Color(0xffdbe5df), onSurfaceVariant = Color(0xff3f4945),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xfff0f5f1),
    surfaceContainer = Color(0xffeaefeb), surfaceContainerHigh = Color(0xffe4e9e6),
    surfaceContainerHighest = Color(0xffdfe4e0), outline = Color(0xff6f7975),
    outlineVariant = Color(0xffbfc9c3),
)

@Composable
internal fun ChouTheme(light: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (light) dynamicLightColorScheme(context) else dynamicDarkColorScheme(context)
        light -> lightScheme
        else -> darkScheme
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
internal fun Glyph(@DrawableRes id: Int, label: String?, modifier: Modifier = Modifier) =
    Icon(painterResource(id), label, modifier)

internal val LocalAlertOverlay = compositionLocalOf<@Composable BoxScope.() -> Unit> { {} }

/** Full-screen window above the terminal, so it takes input focus away from it. */
@Composable
internal fun FullScreen(dismiss: () -> Unit, secure: Boolean = false, content: @Composable () -> Unit) {
    val alertOverlay = LocalAlertOverlay.current
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
        securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        val view = LocalView.current
        val light = MaterialTheme.colorScheme.background.luminance() > .5f
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
        }
        Box(Modifier.fillMaxSize()) {
            content()
            Box(
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .imePadding(),
                contentAlignment = AbsoluteAlignment.TopRight,
            ) {
                alertOverlay()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Page(title: String, back: (() -> Unit)?, @DrawableRes backIcon: Int = R.drawable.ic_arrow_back,
    large: Boolean = true, actions: @Composable RowScope.() -> Unit = {}, fab: @Composable () -> Unit = {},
    bottomBar: (@Composable () -> Unit)? = null, scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit) {
    val scroll = if (large) TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        else TopAppBarDefaults.pinnedScrollBehavior()
    val navigation: @Composable () -> Unit = {
        if (back != null) IconButton(onClick = back) {
            Glyph(backIcon, if (backIcon == R.drawable.ic_close) "Close" else "Back")
        }
    }
    Scaffold(Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection), topBar = {
        if (large) LargeTopAppBar({ Text(title) }, navigationIcon = navigation, actions = actions, scrollBehavior = scroll)
        else TopAppBar({ Text(title) }, navigationIcon = navigation, actions = actions, scrollBehavior = scroll)
    }, bottomBar = { bottomBar?.invoke() }, floatingActionButton = fab,
        contentWindowInsets = WindowInsets.safeDrawing) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .verticalScroll(scrollState), content = content)
    }
}

@Composable
internal fun BottomAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 16.dp, vertical = 12.dp).heightIn(min = 48.dp)) { Text(label) }
    }
}

@Composable
internal fun Section(title: String) {
    Text(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}
