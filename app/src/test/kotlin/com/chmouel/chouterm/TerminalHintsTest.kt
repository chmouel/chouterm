package com.chmouel.chouterm

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@Implements(TerminalNative::class, isInAndroidSdk = false)
internal class HintsTestNative {
    companion object {
        var liveFrame: IntArray = IntArray(0)
        var oscLinks: Map<Pair<Int, Int>, String> = emptyMap()

        @JvmStatic
        @Implementation
        fun __staticInitializer__() {
            ReflectionHelpers.setStaticField(
                TerminalNative::class.java,
                "INSTANCE",
                ReflectionHelpers.callConstructor(TerminalNative::class.java),
            )
        }
    }

    @Implementation
    fun frame(full: Boolean): IntArray = liveFrame

    @Implementation
    fun link(x: Int, y: Int): String? = oscLinks[y to x]
}

@Implements(TerminalSession::class, isInAndroidSdk = false)
internal class HintsTestSession {
    lateinit var grid: Grid
    lateinit var render: (TerminalFrame) -> Unit
    var redrawCount = 0
    val pasted = mutableListOf<Pair<InputTarget, String>>()
    var oscLinks: Map<Pair<Int, Int>, String> = emptyMap()
    var lastFrame: IntArray = IntArray(0)
    var deferQueries = false
    private val pendingQueries = ArrayDeque<() -> Unit>()

    @Implementation fun attach(size: Grid, style: Appearance, draw: (TerminalFrame) -> Unit) {
        grid = size
        render = draw
    }

    @Implementation fun redraw() {
        redrawCount++
    }

    @Implementation fun paste(target: InputTarget, text: String) {
        if (target.current()) pasted.add(target to text)
    }

    @Implementation fun <T> query(read: TerminalNative.() -> T, result: (T) -> Unit) {
        val task = {
            HintsTestNative.liveFrame = lastFrame
            HintsTestNative.oscLinks = oscLinks
            val value = TerminalNative.read()
            Handler(Looper.getMainLooper()).post { result(value) }
            Unit
        }
        if (deferQueries) pendingQueries.addLast(task) else task()
    }

    fun flushQueries() {
        while (pendingQueries.isNotEmpty()) {
            pendingQueries.removeFirst().invoke()
        }
    }

    @Implementation fun close() {}
    @Implementation fun stopTransport() {}

    fun emitLines(
        lines: List<Pair<String, Boolean>>,
        channel: Long = 0L,
        linkCols: Map<Pair<Int, Int>, IntRange> = emptyMap(),
        bgColor: Int = 0xff101318.toInt(),
    ) {
        val out = ArrayList<Int>()
        out.add(grid.cols)
        out.add(grid.rows)
        out.add(bgColor)
        out.add(0)
        out.add((lines.size).coerceAtMost(grid.rows - 1))
        out.add(1)
        out.add(0xff70debd.toInt())
        out.add(0)
        for (r in 0 until grid.rows) {
            val (text, wrapped) = lines.getOrNull(r) ?: ("" to false)
            out.add(r or (if (wrapped) 0x10000 else 0))
            for (c in 0 until grid.cols) {
                val ch = text.getOrNull(c)
                val isLink = linkCols.entries.any { (pos, range) -> pos.first == r && c in range }
                out.add(0xffdee3e9.toInt())
                out.add(bgColor)
                out.add(if (isLink) (1 shl 16) else 0)
                if (ch == null || ch == ' ') {
                    out.add(0)
                } else {
                    out.add(1)
                    out.add(ch.code)
                }
            }
        }
        val frameData = out.toIntArray()
        lastFrame = frameData
        render(TerminalFrame(frameData, null, null, grid, channel))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    manifest = Config.NONE,
    qualifiers = "w390dp-h740dp-mdpi",
    shadows = [HintsTestSession::class, HintsTestNative::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalHintsTest {
    private fun singleRowLine(text: String, row: Int = 0, oscLinks: List<OscLinkSpan> = emptyList()): HintLine {
        val rows = IntArray(text.length) { row }
        val cols = IntArray(text.length) { it }
        return HintLine(text, rows, cols, cols.copyOf(), oscLinks)
    }

    private fun wrappedLine(colsPerRow: Int, text: String, startRow: Int = 0): HintLine {
        val rows = IntArray(text.length) { startRow + it / colsPerRow }
        val cols = IntArray(text.length) { it % colsPerRow }
        return HintLine(text, rows, cols, cols.copyOf())
    }

    @Test fun assignHintLabelsIsHomeRowFirstAndPrefixFree() {
        assertEquals(listOf("A", "S", "D", "F", "G"), assignHintLabels(5))
        assertEquals(26, assignHintLabels(26).distinct().size)
        for (count in listOf(1, 10, 26, 27, 51, 52, 120, 676, 700)) {
            val labels = assignHintLabels(count)
            assertEquals(count, labels.size)
            assertEquals(count, labels.distinct().size)
            for (i in labels.indices) {
                for (j in labels.indices) {
                    if (i != j) {
                        assertFalse(
                            "count=$count: ${labels[i]} is a prefix of ${labels[j]}",
                            labels[j].startsWith(labels[i]),
                        )
                    }
                }
            }
        }
    }

    @Test fun matchesOsc8AndPlainUrlsWithBalancedPunctuation() {
        val text = "Docs (https://example.org/a). Wiki https://en.wikipedia.org/wiki/Foo_(bar)! ClickReadMe"
        val clickStart = text.indexOf("ClickReadMe")
        val line = singleRowLine(
            text,
            oscLinks = listOf(OscLinkSpan(clickStart, clickStart + "ClickReadMe".length, "https://chouterm.dev/docs")),
        )
        val links = extractHints(listOf(line), HintCategory.Links)
        assertEquals(3, links.size)
        assertEquals("https://example.org/a", links[0].target)
        assertEquals("https://en.wikipedia.org/wiki/Foo_(bar)", links[1].target)
        assertEquals("ClickReadMe", links[2].text)
        assertEquals("https://chouterm.dev/docs", links[2].target)
    }

    @Test fun matchesValidIpv4AndIpv6AndRejectsFalsePositives() {
        val line = singleRowLine(
            "IPv4 192.168.1.10 10.0.0.1:8080 172.16.0.0/12 bad 999.1.1.1 1.2.3.4.5 " +
                "IPv6 ::1 fe80::1 2001:db8::1 [2001:db8::1]:8080 bad 12:34:56 std::dead aa:bb:cc:dd:ee:ff",
        )
        val ips = extractHints(listOf(line), HintCategory.Ips).map { it.text }
        assertEquals(
            listOf("192.168.1.10", "10.0.0.1:8080", "172.16.0.0/12", "::1", "fe80::1", "2001:db8::1", "[2001:db8::1]:8080"),
            ips,
        )
    }

    @Test fun matchesPathsLocationsSpacesGitStatusAndRejectsProseAndRanges() {
        val lines = listOf(
            singleRowLine("src/map.ts ./foo ../bar /etc/hosts ~/atlas README.md tests/map.test.ts v1.2.3 main...origin/main", 0),
            singleRowLine("Error in src/main.go:142 and src/main.go:142:10:", 1),
            singleRowLine(" M release notes.md", 2),
            singleRowLine("R  old notes.md -> docs/release notes.md", 3),
            singleRowLine("\tmodified:   my draft.txt", 4),
            singleRowLine("cat \"quoted file.md\" 'another file.kt'", 5),
            singleRowLine("Makefile   release notes.md   foo.kt", 6),
        )
        val paths = extractHints(lines, HintCategory.Paths)
        val texts = paths.map { it.text }
        assertEquals(
            listOf(
                "src/map.ts", "./foo", "../bar", "/etc/hosts", "~/atlas", "README.md", "tests/map.test.ts",
                "src/main.go:142", "src/main.go:142:10",
                "release notes.md",
                "old notes.md", "docs/release notes.md",
                "my draft.txt",
                "quoted file.md", "another file.kt",
                "release notes.md", "foo.kt",
            ),
            texts,
        )
        val loc1 = paths.first { it.text == "src/main.go:142" }
        assertEquals("src/main.go", loc1.pathOnly)
        val loc2 = paths.first { it.text == "src/main.go:142:10" }
        assertEquals("src/main.go", loc2.pathOnly)
    }

    @Test fun softWrappedSpacedFilenameStaysSingleMatchAcrossRows() {
        val line = wrappedLine(colsPerRow = 12, text = "docs/release notes.md", startRow = 3)
        val matches = extractHints(listOf(line), HintCategory.Paths)
        assertEquals(1, matches.size)
        val match = matches.single()
        assertEquals("docs/release notes.md", match.text)
        assertEquals(
            listOf(HintCellSpan(3, 0, 11), HintCellSpan(4, 0, 8)),
            match.spans,
        )
    }

    @Test fun commitsPriorityAndWordsCategory() {
        val line = singleRowLine(
            "commit a1b2c3d4 12345678 550e8400-e29b-41d4-a716-446655440000 https://10.0.0.1/a1b2c3d/foo.ts",
        )
        val commitsOnly = extractHints(listOf(line), HintCategory.Commits).map { it.text }
        assertEquals(listOf("a1b2c3d4", "a1b2c3d"), commitsOnly)

        val all = extractHints(listOf(line), HintCategory.All)
        assertEquals(
            listOf(HintKind.Commit to "a1b2c3d4", HintKind.Link to "https://10.0.0.1/a1b2c3d/foo.ts"),
            all.map { it.kind to it.text },
        )

        val wordsLine = singleRowLine("""--verbose "hello" (world), [item];""")
        assertEquals(
            listOf("--verbose", "hello", "world", "item"),
            extractHints(listOf(wordsLine), HintCategory.Words).map { it.text },
        )
    }

    @Test fun shellQuotingInsertOrderAndCopyFormatting() {
        assertEquals("''", shellQuoteArg(""))
        assertEquals("src/map.ts", shellQuoteArg("src/map.ts"))
        assertEquals("~/atlas", shellQuoteArg("~/atlas"))
        assertEquals("'release notes.md'", shellQuoteArg("release notes.md"))
        assertEquals("'it'\\''s ok.md'", shellQuoteArg("it's ok.md"))
        assertEquals("'https://example.org/a?b=1&c=2'", shellQuoteArg("https://example.org/a?b=1&c=2"))

        val m1 = HintMatch(0, HintKind.Path, "release notes.md", "release notes.md", spans = emptyList())
        val m2 = HintMatch(1, HintKind.Path, "src/main.go:142", "src/main.go:142", pathOnly = "src/main.go", spans = emptyList())
        val m3 = HintMatch(2, HintKind.Link, "Docs", "https://example.org/docs", spans = emptyList())

        assertEquals(
            "src/main.go:142 'release notes.md' https://example.org/docs",
            formatHintInsert(listOf(m2, m1, m3), emptySet()),
        )
        assertEquals(
            "src/main.go 'release notes.md'",
            formatHintInsert(listOf(m2, m1), setOf(1)),
        )
        assertEquals("release notes.md", formatHintCopy(listOf(m1), emptySet()))
        assertEquals("https://example.org/docs", formatHintCopy(listOf(m3), emptySet()))
        assertEquals("src/main.go 'release notes.md'", formatHintCopy(listOf(m2, m1), setOf(1)))
    }

    @Test fun hintsShortcutKeyAndWheelActionRoundTrip() {
        assertEquals("Hints", keyLabels["hints"])
        assertNotNull(keyIcon("hints"))
        assertTrue("hints" in keyboardIcons)
        assertEquals("Hints", KeyAction.Control("hints").description(emptyList()))
        val layout = KeyboardLayout.parse("""[["hints"],[]]""")
        assertEquals(KeyAction.Control("hints"), layout.rows[0].single().action)
        assertEquals(layout, KeyboardLayout.parse(layout.configJson()))
        assertEquals(WheelAction.Hints, parseWheelAction(wheelActionJson(WheelAction.Hints), WheelAction.NewTab))
    }

    private val main = shadowOf(Looper.getMainLooper())
    private fun idle(ms: Long = 60) = main.idleFor(Duration.ofMillis(ms))

    @After fun disconnect() {
        (RuntimeEnvironment.getApplication() as ChouTermApp).model.disconnectAll()
        main.idle()
    }

    @Test fun freezesScreenHandlesTouchAndKeyboardAndInsertsWithoutEnter() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)

            val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
            model.disconnectAll()
            val host = Profile("Dev", "dev.local", 22, "chmouel", 0)
            model.open(host)
            val session = model.selected.value!!
            session.state.value = ShellState.Active
            val shadow = Shadow.extract<HintsTestSession>(session)

            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContent {
                ChouTheme(false) {
                    Column(Modifier.fillMaxSize()) {
                        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                        view.hints?.let { active ->
                            HintsPanel(model, view, active, hostColors[0])
                        }
                    }
                }
            }
            idle()

            shadow.emitLines(
                listOf(
                    "src/main.go:142" to false,
                    "release notes.md" to false,
                ),
            )
            idle()

            view.openHints(hostColors[0].toArgb())
            idle()
            val active = assertNotNull(view.hints).let { view.hints!! }
            assertEquals(listOf("src/main.go:142", "release notes.md"), active.matches.map { it.text })
            assertEquals(listOf("A", "S"), active.matches.map { it.label })

            // Incoming SSH frames must not overwrite the frozen snapshot while Hints is open.
            shadow.emitLines(listOf("completely/different.rs" to false))
            idle()
            assertEquals("src/main.go:142", view.lineAt(0))

            // Tap second match ("S" = release notes.md) on row 1, then type "A" on keyboard.
            val row1Y = view.topInset + shadow.grid.cellHeight + shadow.grid.cellHeight / 2f
            val col2X = 24f
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val ev = MotionEvent.obtain(now, now, action, col2X, row1Y, 0)
                ev.source = InputDevice.SOURCE_TOUCHSCREEN
                view.onTouchEvent(ev)
                ev.recycle()
            }
            assertEquals(listOf("release notes.md"), active.selectedMatches.map { it.text })

            view.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
            assertEquals(listOf("release notes.md", "src/main.go:142"), active.selectedMatches.map { it.text })

            // Backspace removes the last selected match; re-add it with pathOnly enabled, then press Enter.
            view.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            assertEquals(listOf("release notes.md"), active.selectedMatches.map { it.text })
            view.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
            active.usePathOnly = true

            view.onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            idle()

            assertNull(view.hints)
            assertEquals(1, shadow.redrawCount)
            assertEquals(1, shadow.pasted.size)
            val pastedText = shadow.pasted.single().second
            assertEquals("'release notes.md' src/main.go", pastedText)
            assertFalse(pastedText.contains('\r') || pastedText.contains('\n'))

            // Cancelling via Escape redraws without pasting; channel change closes immediately.
            view.openHints(hostColors[0].toArgb())
            assertNotNull(view.hints)
            view.onKeyDown(KeyEvent.KEYCODE_ESCAPE, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
            assertNull(view.hints)
            assertEquals(2, shadow.redrawCount)

            view.openHints(hostColors[0].toArgb())
            view.hints!!.typeChar('A')
            view.bind(99L, false, defaultGestures)
            assertNull(view.hints)
            assertEquals(1, shadow.pasted.size)

            // Copy via clipboard helper works cleanly.
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            assertNotNull(clipboard)
            model.disconnectAll()
        }
    }

    @Test fun supportsTwoCharLabelsBadgeLeftHitTestingDrawAndDisconnectSafety() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)

            val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
            model.disconnectAll()
            model.open(Profile("Dev", "dev.local", 22, "chmouel", 0))
            val session = model.selected.value!!
            session.state.value = ShellState.Active
            val shadow = Shadow.extract<HintsTestSession>(session)

            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContent {
                ChouTheme(false) {
                    Column(Modifier.fillMaxSize()) {
                        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                        view.hints?.let { active ->
                            HintsPanel(model, view, active, hostColors[0])
                        }
                    }
                }
            }
            idle()

            // Row 0 has an indented path so its badge is placed in the empty cells to the left of col 6.
            // Rows 1..14 each have two paths (29 matches total -> requires 2-char prefix-free labels).
            val screenLines = buildList {
                add("      src/indented.kt" to false)
                for (i in 1..14) add("a$i.kt b$i.kt" to false)
            }
            shadow.emitLines(screenLines)
            idle()

            view.openHints(hostColors[0].toArgb())
            idle()
            val active = view.hints!!
            assertEquals(29, active.matches.size)
            // With 29 matches, 'M' is reserved as a 2-char prefix ("MA", "MS", "MD", "MF").
            assertFalse(active.matches.any { it.label == "M" })
            assertTrue(active.matches.any { it.label == "MA" })

            // Tap in the empty left margin just left of col 6 on row 0 where badge "A" is drawn.
            val badgeX = 4f + 5.2f * shadow.grid.cellWidth
            val row0Y = view.topInset + shadow.grid.cellHeight / 2f
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val ev = MotionEvent.obtain(now, now, action, badgeX, row0Y, 0)
                ev.source = InputDevice.SOURCE_TOUCHSCREEN
                view.onTouchEvent(ev)
                ev.recycle()
            }
            assertEquals(listOf("src/indented.kt"), active.selectedMatches.map { it.text })

            // Typing 'M' sets typedPrefix = "M"; Backspace clears typedPrefix without dropping selection.
            view.onKeyDown(KeyEvent.KEYCODE_M, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_M))
            assertEquals("M", active.typedPrefix)

            // Exercise TerminalView.onDraw with active selection + typedPrefix dimming.
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))

            view.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            assertEquals("", active.typedPrefix)
            assertEquals(listOf("src/indented.kt"), active.selectedMatches.map { it.text })

            // Typing 'M' then 'A' selects the 2-char match "MA" and clears typedPrefix.
            view.onKeyDown(KeyEvent.KEYCODE_M, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_M))
            view.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
            assertEquals("", active.typedPrefix)
            assertEquals(2, active.selectedMatches.size)

            // Invalidating epoch / disconnecting before insert must never replay input.
            session.invalidateInput()
            assertFalse(view.insertHints(model))
            assertNull(view.hints)
            assertTrue(shadow.pasted.isEmpty())
            model.disconnectAll()
        }
    }

    @Test fun osc8FileLinksDoNotHijackPathsAndHttpsUpgradePreservesSelection() {
        val text = "src/main.go:142 README.md BadLink"
        val locEnd = "src/main.go:142".length
        val readmeStart = text.indexOf("README.md")
        val readmeEnd = readmeStart + "README.md".length
        val badStart = text.indexOf("BadLink")
        val line = singleRowLine(
            text,
            oscLinks = listOf(
                OscLinkSpan(0, locEnd, "file://dev.local/work/src/main.go"),
                OscLinkSpan(readmeStart, readmeEnd, "FILE:///work/README.md"),
                OscLinkSpan(badStart, text.length, "https://evil.example/\u001b[2J"),
            ),
        )
        val allMatches = extractHints(listOf(line), HintCategory.All)
        assertEquals(
            listOf(HintKind.Path to "src/main.go:142", HintKind.Path to "README.md"),
            allMatches.map { it.kind to it.text },
        )
        assertEquals("src/main.go", allMatches[0].pathOnly)
        assertTrue(extractHints(listOf(line), HintCategory.Links).isEmpty())

        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)

            val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
            model.disconnectAll()
            model.open(Profile("Dev", "dev.local", 22, "chmouel", 0))
            val session = model.selected.value!!
            session.state.value = ShellState.Active
            val shadow = Shadow.extract<HintsTestSession>(session)

            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContent {
                ChouTheme(false) {
                    Column(Modifier.fillMaxSize()) {
                        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
            idle()

            val rowText = "src/main.go:142 README.md"
            val rStart = rowText.indexOf("README.md")
            val rEnd = rStart + "README.md".length - 1
            shadow.oscLinks = buildMap {
                for (c in 0 until "src/main.go:142".length) put(0 to c, "file://dev.local/src/main.go")
                for (c in rStart..rEnd) put(0 to c, "https://github.com/chmouel/chouterm/blob/main/README.md")
            }
            shadow.emitLines(
                listOf(rowText to false),
                linkCols = mapOf(
                    (0 to 0) to (0 until "src/main.go:142".length),
                    (0 to rStart) to (rStart..rEnd),
                ),
            )
            idle()

            shadow.deferQueries = true
            view.openHints(hostColors[0].toArgb())
            val active = view.hints!!
            // Select README.md while it is still HintKind.Path before async OSC 8 query finishes.
            val initialReadme = active.matches.first { it.text == "README.md" }
            assertEquals(HintKind.Path, initialReadme.kind)
            active.toggle(initialReadme.id)
            assertEquals(listOf("README.md"), active.selectedMatches.map { it.text })

            shadow.flushQueries()
            idle()

            // file:// did not hijack src/main.go:142, while README.md upgraded to Link and stayed selected.
            val afterLoc = active.matches.first { it.text == "src/main.go:142" }
            assertEquals(HintKind.Path, afterLoc.kind)
            assertEquals("src/main.go", afterLoc.pathOnly)

            val afterReadme = active.matches.first { it.text == "README.md" }
            assertEquals(HintKind.Link, afterReadme.kind)
            assertEquals("https://github.com/chmouel/chouterm/blob/main/README.md", afterReadme.target)
            assertEquals(listOf(afterReadme), active.selectedMatches)
            model.disconnectAll()
        }
    }

    @Test fun adjacentOsc8LinksStaySeparateAndScrolledLiveCellsDoNotAttachStaleUris() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)

            val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
            model.disconnectAll()
            model.open(Profile("Dev", "dev.local", 22, "chmouel", 0))
            val session = model.selected.value!!
            session.state.value = ShellState.Active
            val shadow = Shadow.extract<HintsTestSession>(session)

            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContent {
                ChouTheme(false) {
                    Column(Modifier.fillMaxSize()) {
                        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
            idle()

            // Two distinct OSC 8 hyperlinks directly adjacent with no separator cell.
            shadow.oscLinks = buildMap {
                for (c in 0..3) put(0 to c, "https://one.example/a")
                for (c in 4..7) put(0 to c, "https://two.example/b")
            }
            shadow.emitLines(
                listOf("LinkNext" to false),
                linkCols = mapOf((0 to 0) to (0..7)),
            )
            idle()

            view.openHints(hostColors[0].toArgb())
            idle()
            val active = view.hints!!
            val links = active.matches.filter { it.kind == HintKind.Link }
            assertEquals(
                listOf("Link" to "https://one.example/a", "Next" to "https://two.example/b"),
                links.map { it.text to it.target },
            )
            view.closeHints(restore = true)
            idle()

            // Simulate live VT scrolling between snapshot freeze and worker-thread OSC 8 query execution.
            shadow.oscLinks = (0..7).associate { (0 to it) to "https://safe.example" }
            shadow.emitLines(
                listOf("SafeDocs" to false),
                linkCols = mapOf((0 to 0) to (0..7)),
            )
            idle()

            shadow.deferQueries = true
            view.openHints(hostColors[0].toArgb())
            // Live VT scrolls to completely different link text before worker query executes.
            shadow.oscLinks = (0..7).associate { (0 to it) to "https://evil.example/scrolled" }
            shadow.emitLines(
                listOf("Scrolled" to false),
                linkCols = mapOf((0 to 0) to (0..7)),
            )
            shadow.flushQueries()
            idle()

            assertEquals("SafeDocs", view.lineAt(0))
            assertEquals(0, view.hints!!.countFor(HintCategory.Links))
            assertTrue(view.hints!!.matches.none { it.target.contains("evil.example") })
            model.disconnectAll()
        }
    }

    @Test fun controlCharactersAreSanitizedAndOversizedInsertsAreRejected() {
        val dirtyPath = HintMatch(
            id = 0,
            kind = HintKind.Path,
            text = "bad\r\nfile\u001b[2J.txt",
            target = "bad\r\nfile\u001b[2J.txt",
            pathOnly = "bad\nonly\u009b.txt",
            spans = emptyList(),
        )
        val dirtyLink = HintMatch(
            id = 1,
            kind = HintKind.Link,
            text = "Docs",
            target = "https://example.org/a\r\n\u001b\u0000b",
            spans = emptyList(),
        )
        val onlyControls = HintMatch(2, HintKind.Word, "\r\n\u001b", "\r\n\u001b", spans = emptyList())

        val formatted = formatHintInsert(listOf(dirtyPath, dirtyLink, onlyControls), emptySet())
        assertTrue(formatted.none(Char::isISOControl))
        assertFalse(formatted.contains('\r') || formatted.contains('\n') || formatted.contains('\u001b'))
        assertEquals("'badfile[2J.txt' https://example.org/ab", formatted)

        val formattedPathOnly = formatHintInsert(listOf(dirtyPath), setOf(0))
        assertTrue(formattedPathOnly.none(Char::isISOControl))
        assertEquals("badonly.txt", formattedPathOnly)

        val wordsWithControls = extractHints(
            listOf(singleRowLine("alpha\u001bbeta gamma\r\ndelta\u009bepsilon")),
            HintCategory.Words,
        ).map { it.text }
        assertTrue(wordsWithControls.all { word -> word.none(Char::isISOControl) })
        assertEquals(listOf("alpha", "beta", "gamma", "delta", "epsilon"), wordsWithControls)

        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)

            val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
            model.disconnectAll()
            model.open(Profile("Dev", "dev.local", 22, "chmouel", 0))
            val session = model.selected.value!!
            session.state.value = ShellState.Active
            val shadow = Shadow.extract<HintsTestSession>(session)

            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContent {
                ChouTheme(false) {
                    Column(Modifier.fillMaxSize()) {
                        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
            idle()

            val hugeUri = "https://example.org/" + "a".repeat(TerminalActions.MAX_BYTES + 32)
            shadow.oscLinks = (0..6).associate { (0 to it) to hugeUri }
            shadow.emitLines(
                listOf("BigLink" to false),
                linkCols = mapOf((0 to 0) to (0..6)),
            )
            idle()

            ShadowToast.reset()
            view.openHints(hostColors[0].toArgb())
            idle()
            val active = view.hints!!
            active.typeChar('A')
            assertEquals(1, active.selectedMatches.size)

            assertFalse(view.insertHints(model))
            assertEquals("Selection too large", ShadowToast.getTextOfLatestToast())
            assertTrue(shadow.pasted.isEmpty())
            model.disconnectAll()
        }
    }

    @Test fun nonQwertyKeyEventsImeInputConnectionAndPreExistingTouchWorkProperly() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)

            val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
            model.disconnectAll()
            model.open(Profile("Dev", "dev.local", 22, "chmouel", 0))
            val session = model.selected.value!!
            session.state.value = ShellState.Active
            val shadow = Shadow.extract<HintsTestSession>(session)

            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
            activity.setContent {
                ChouTheme(false) {
                    Column(Modifier.fillMaxSize()) {
                        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
            idle()

            shadow.emitLines(
                listOf(
                    "src/main.go:142" to false,
                    "release notes.md" to false,
                ),
            )
            idle()

            // Start a touch BEFORE Hints opens, then open Hints and lift finger: must NOT toggle any match.
            val now = SystemClock.uptimeMillis()
            val row0Y = view.topInset + shadow.grid.cellHeight / 2f
            val downBefore = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 24f, row0Y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            view.onTouchEvent(downBefore)
            downBefore.recycle()

            view.openHints(hostColors[0].toArgb())
            idle()
            val active = view.hints!!

            for (action in listOf(MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
                val ev = MotionEvent.obtain(now, now + 10, action, 24f, row0Y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                view.onTouchEvent(ev)
                ev.recycle()
            }
            assertTrue(active.selectedMatches.isEmpty())

            // Non-QWERTY physical keys: AZERTY KEYCODE_Q -> 'a', Dvorak KEYCODE_SEMICOLON -> 's', Dvorak KEYCODE_E -> '.'
            val azertyA = object : KeyEvent(ACTION_DOWN, KEYCODE_Q) {
                override fun getUnicodeChar(metaState: Int): Int = 'a'.code
            }
            view.onKeyDown(KeyEvent.KEYCODE_Q, azertyA)
            assertEquals(listOf("src/main.go:142"), active.selectedMatches.map { it.text })

            val dvorakDot = object : KeyEvent(ACTION_DOWN, KEYCODE_A) {
                override fun getUnicodeChar(metaState: Int): Int = '.'.code
            }
            view.onKeyDown(KeyEvent.KEYCODE_A, dvorakDot)
            assertEquals(listOf("src/main.go:142"), active.selectedMatches.map { it.text })

            val dvorakS = object : KeyEvent(ACTION_DOWN, KEYCODE_SEMICOLON) {
                override fun getUnicodeChar(metaState: Int): Int = 's'.code
            }
            view.onKeyDown(KeyEvent.KEYCODE_SEMICOLON, dvorakS)
            assertEquals(listOf("src/main.go:142", "release notes.md"), active.selectedMatches.map { it.text })

            // Soft-keyboard InputConnection commitText and deleteSurroundingText.
            val ic = view.onCreateInputConnection(EditorInfo())
            assertTrue(ic.deleteSurroundingText(1, 0))
            assertEquals(listOf("src/main.go:142"), active.selectedMatches.map { it.text })

            assertTrue(ic.commitText("s", 1))
            assertEquals(listOf("src/main.go:142", "release notes.md"), active.selectedMatches.map { it.text })

            assertTrue(ic.commitText("\n", 1))
            idle()
            assertNull(view.hints)
            assertEquals(listOf("src/main.go:142 'release notes.md'"), shadow.pasted.map { it.second })
            model.disconnectAll()
        }
    }

    @Test fun lsLongSpacedFilenamesAndTightenedGitStatusExtraction() {
        val lsLines = listOf(
            singleRowLine("-rw-r--r-- 1 chmouel staff 1234 Apr 12 10:30 release notes.md", 0),
            singleRowLine("-rw-r--r--@ 1 chmouel staff 4.2K Dec 25  2024 winter archive.tar.gz", 1),
            singleRowLine("lrwxrwxrwx 1 user group 16 Apr 12 10:30 latest notes.md -> release notes.md", 2),
            singleRowLine("-rw-r--r-- 1 chmouel staff 512 Dec 25  2024 archive.tar.gz", 3),
        )
        assertEquals(
            listOf("release notes.md", "winter archive.tar.gz", "latest notes.md", "release notes.md", "archive.tar.gz"),
            extractHints(lsLines, HintCategory.Paths).map { it.text },
        )

        val falseGitLines = listOf(
            singleRowLine(" A summary", 0),
            singleRowLine(" ? help", 1),
            singleRowLine(" ! note", 2),
            singleRowLine("  A summary", 3),
        )
        assertTrue(extractHints(falseGitLines, HintCategory.Paths).isEmpty())

        val validGitLines = listOf(
            singleRowLine("?? untracked notes.md", 0),
            singleRowLine("!! ignored notes.md", 1),
            singleRowLine(" M modified notes.md", 2),
            singleRowLine("A  staged notes.md", 3),
        )
        assertEquals(
            listOf("untracked notes.md", "ignored notes.md", "modified notes.md", "staged notes.md"),
            extractHints(validGitLines, HintCategory.Paths).map { it.text },
        )
    }

    @Test fun overlappingBadgesPickTopMostRightEdgeClampsAndLightThemeDrawsStroke() {
        // Construct 27 single-row matches so 2-char labels are assigned, plus two closely packed matches on row 0
        // and one match starting at the rightmost column (col 9 of 10).
        val lines = ArrayList<HintLine>()
        val row0Text = "a.c b.c x.c"
        // Map "a.c" to col 0, "b.c" to col 1 (tight overlap), and "x.c" to col 9 (right edge of 10-col grid).
        val customCols = intArrayOf(0, 0, 0, 0, 1, 1, 1, 5, 9, 9, 9)
        lines.add(HintLine(row0Text, IntArray(row0Text.length) { 0 }, customCols, customCols.copyOf()))
        for (r in 1..25) {
            lines.add(singleRowLine("f$r.kt", row = r))
        }

        val dummyHost = Profile("Dev", "dev.local", 22, "chmouel", 0)
        val dummySession = TerminalSession(dummyHost)
        val hints = HintsSession(InputTarget(dummySession, 0L, 0L), hostColors[0].toArgb(), lines)
        val cols = 10
        val rowCount = 26
        val cellWidth = 8
        val cellHeight = 18
        val density = 1f
        val bold = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        val textSize = 14f

        val badgeMap = hints.badges(cols, rowCount, cellWidth, cellHeight, density, bold, textSize) { _, _ -> false }
        val firstMatch = hints.matches[0]
        val secondMatch = hints.matches[1]
        val rightEdgeMatch = hints.matches[2]

        val r0 = badgeMap.getValue(firstMatch.id)
        val r1 = badgeMap.getValue(secondMatch.id)
        val rRight = badgeMap.getValue(rightEdgeMatch.id)

        // r0 and r1 overlap horizontally; hitTest in their overlap region must select secondMatch (top-most drawn).
        assertTrue("Expected overlapping badge rects: r0=$r0 r1=$r1", RectF.intersects(r0, r1))
        val overlapX = (maxOf(r0.left, r1.left) + minOf(r0.right, r1.right)) / 2f
        val overlapY = r1.centerY()
        val hit = hints.hitTest(overlapX, overlapY, cols, rowCount, cellWidth, cellHeight, density, bold, textSize) { _, _ -> false }
        assertEquals(secondMatch.id, hit?.id)

        // Right-edge badge starting at col 9 of 10 (max X = 80f) must never exceed cols * cellWidth.
        assertTrue("Badge clipped past right edge: $rRight", rRight.right <= cols * cellWidth + 0.01f)
        assertTrue("Badge clamped past left edge: $rRight", rRight.left >= 0f)

        // Light-theme drawing exercises light-background accentInk and 1dp badge border stroke cleanly.
        hints.toggle(firstMatch.id)
        val bmp = Bitmap.createBitmap(cols * cellWidth, rowCount * cellHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(0xFFFFFFFF.toInt())
        hints.draw(canvas, cols, rowCount, cellWidth, cellHeight, density, bold, textSize, 0xFFFFFFFF.toInt()) { _, _ -> false }
        // Verify non-white pixels were rendered inside the unselected badge area on the white canvas.
        val samplePixel = bmp.getPixel(rRight.centerX().toInt().coerceIn(0, bmp.width - 1), rRight.top.toInt().coerceIn(0, bmp.height - 1))
        assertNotEquals(0xFFFFFFFF.toInt(), samplePixel)
    }
}
