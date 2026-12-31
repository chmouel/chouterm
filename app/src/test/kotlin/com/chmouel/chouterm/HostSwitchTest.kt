package com.chmouel.chouterm

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.SideEffect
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@Implements(TerminalSession::class, isInAndroidSdk = false)
internal class TestSession {
    private lateinit var grid: Grid
    private lateinit var render: (TerminalFrame) -> Unit

    @Implementation fun attach(size: Grid, style: Appearance, draw: (TerminalFrame) -> Unit) {
        grid = size
        render = draw
    }

    fun output(letter: Char, channel: Long) {
        val data = intArrayOf(grid.cols, grid.rows, 0, -1, -1, 0, 0, 0, 0, 0, 0, 0, 1, letter.code) +
            IntArray((grid.cols - 1) * 4)
        render(TerminalFrame(data, null, null, grid, channel))
    }

    @Implementation fun close() {}
    @Implementation fun stopTransport() {}
    lateinit var selection: org.json.JSONObject
    @Implementation fun switchTarget(command: String): Boolean {
        selection = org.json.JSONObject(command)
        return true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [TestSession::class])
class HostSwitchTest {
    private val model = (RuntimeEnvironment.getApplication() as ChouTermApp).model
    private val first = Profile("First", "first", 22, "user", 0, backend = Backend.Herdr)
    private val second = Profile("Second", "second", 22, "user", 1, backend = Backend.Herdr)
    private val ssh = Profile("Shell", "shell", 22, "user", 2)

    @After fun disconnect() = model.disconnectAll()

    private fun open(host: Profile): TerminalSession {
        model.open(host)
        return model.selected.value!!.apply {
            if (host.core) layout.value = CoreLayout("work", 1, emptyList(),
                CoreFocus("work", "tab", "pane", "shell", 1), 7, null)
            state.value = ShellState.Active
        }
    }

    @Test fun savedStartupCanCreateAWorkspaceWithoutEnablingTerminalInput() {
        val saved = CoreFocus("old", "tab", "pane", "t1", 1).encode()
        model.open(first, saved)
        val session = model.selected.value!!
        assertEquals("startup:$saved", session.coreFocus)
        val packet = """{"idle":[],"canCreateWorkspace":true,"channel":0,"focus":null,
            "layout":{"space":"old","version":4,"spaces":[{"id":"old","title":"Old","shared":true,"tabs":[]}]}}"""
        val empty = CoreLayout.decode(byteArrayOf(0) + packet.toByteArray())
        session.layout.value = empty
        session.state.value = ShellState.Active
        assertFalse(session.canInput)
        assertFalse(session.coreAction("new_tab", empty))
        assertFalse(session.coreAction("new_workspace", empty.copy(version = 3), "Dev"))
        assertTrue(session.coreAction("new_workspace", empty, "Dev"))
        val command = Shadow.extract<TestSession>(session).selection
        assertEquals("new_workspace", command.getString("action"))
        assertEquals("Dev", command.getString("name"))
        assertEquals(0, command.getInt("channel"))
        assertFalse(session.inputTarget().current())
        session.state.value = ShellState.Ended("Disconnected")
        assertFalse(session.coreAction("new_workspace", empty, "Dev"))
    }

    @Test fun networkReturnRestoresBothHostsInPlaceWithoutReusingInputTargets() {
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        val wifi = ShadowNetwork.newInstance(101)
        model.defaultNetwork(wifi)
        val a = open(first)
        val shell = open(ssh)
        val b = open(second)
        val target = b.inputTarget()
        model.defaultNetwork(wifi)
        assertTrue(target.current(model))
        model.defaultNetwork(null)
        assertFalse(target.current())
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(a, shell, b), model.tabs.value)
        assertTrue(shell.active)
        assertEquals(ShellState.Reconnecting, a.state.value)
        model.defaultNetwork(ShadowNetwork.newInstance(102))
        main.idleFor(Duration.ofSeconds(1))
        val restored = model.tabs.value
        assertEquals(listOf(first, ssh, second), restored.map { it.host })
        assertSame(shell, restored[1])
        assertNotSame(a, restored[0])
        assertSame(restored[2], model.selected.value)
        assertNotSame(b, restored[2])
        assertEquals(b.layout.value, restored[2].restoring)
        assertEquals(b.layout.value!!.focus!!.encode(), restored[2].coreFocus)
        restored[2].layout.value = b.layout.value
        restored[2].state.value = ShellState.Active
        assertFalse(target.current(model))
        assertTrue(restored[2].inputTarget().current(model))
    }

    @Test fun automaticRetriesBackOffAndCannotReopenClosedHosts() {
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        model.defaultNetwork(ShadowNetwork.newInstance(101))
        val original = open(first)
        model.defaultNetwork(ShadowNetwork.newInstance(102))
        main.idleFor(Duration.ofSeconds(1))
        val retry = model.selected.value!!
        assertNotSame(original, retry)
        retry.state.value = openFailure("retry Could not connect", true)
        main.idleFor(Duration.ofSeconds(1))
        assertSame(retry, model.selected.value)
        main.idleFor(Duration.ofSeconds(1))
        val next = model.selected.value!!
        assertNotSame(retry, next)
        assertEquals(original.layout.value, next.restoring)
        next.state.value = ShellState.Reconnecting
        main.idle()
        model.disconnectAll()
        main.idleFor(Duration.ofSeconds(60))
        assertTrue(model.tabs.value.isEmpty())
        assertNull(model.selected.value)
    }

    @Test fun reconnectDeadlineExcludesFingerprintPromptAndDoesNotPromptAgainOnTimeout() {
        val main = shadowOf(Looper.getMainLooper())
        model.defaultNetwork(ShadowNetwork.newInstance(101))
        val original = open(first.copy(keyId = "key"))
        model.defaultNetwork(null)
        model.defaultNetwork(ShadowNetwork.newInstance(102))
        main.idleFor(Duration.ofSeconds(1))
        val retry = model.selected.value!!
        assertNotSame(original, retry)
        retry.state.value = ShellState.Locked
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(ShellState.Locked, retry.state.value)
        retry.state.value = ShellState.Connecting
        main.idleFor(Duration.ofSeconds(16))
        assertTrue(retry.state.value is ShellState.Ended)
        main.idleFor(Duration.ofSeconds(60))
        assertSame(retry, model.selected.value)
        assertEquals(original.layout.value, retry.restoring)
    }

    @Test fun losingNetworkDuringUnlockRetiresThePromptAndRestartsWhenOnline() {
        val main = shadowOf(Looper.getMainLooper())
        model.defaultNetwork(ShadowNetwork.newInstance(101))
        val original = open(first.copy(keyId = "key"))
        model.defaultNetwork(ShadowNetwork.newInstance(102))
        main.idleFor(Duration.ofSeconds(1))
        val retry = model.selected.value!!
        retry.state.value = ShellState.Locked
        model.defaultNetwork(null)
        retry.unlock("ignored" to "ignored")
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(ShellState.Reconnecting, retry.state.value)
        assertSame(retry, model.selected.value)
        model.defaultNetwork(ShadowNetwork.newInstance(103))
        main.idleFor(Duration.ofSeconds(1))
        val restored = model.selected.value!!
        assertNotSame(retry, restored)
        restored.layout.value = original.layout.value
        restored.state.value = ShellState.Active
        main.idleFor(Duration.ofSeconds(30))
        assertTrue(restored.active)
    }

    @Test fun automaticRetriesAreLimitedToTransientTransportErrors() {
        assertEquals(ShellState.Reconnecting, openFailure("retry Connection timed out", true))
        assertEquals(ShellState.Ended("Could not connect"), openFailure("retry Could not connect", false))
        for (error in listOf("Authentication failed", "Invalid key or passphrase", "Host key changed. Connection blocked.")) {
            assertEquals(ShellState.Ended(error), openFailure(error, true))
        }
        assertEquals(ShellState.Trust("pin"), openFailure("first pin", true))
    }

    @Test fun autoConnectIsExplicitAndIndependentOfOpenSessions() {
        val a = first.copy(fingerprint = "pin", encrypted = "sealed")
        val b = ssh.copy(fingerprint = "other", encrypted = "sealed")
        model.library.value = Library(hosts = listOf(a, b))
        open(a)
        assertNull(model.library.value.startupHost)
        model.toggleAutoConnect(b.id)
        assertSame(a, model.selected.value?.host)
        assertSame(b, model.library.value.startupHost)
        model.toggleAutoConnect(a.id)
        open(b)
        model.disconnectAll()
        assertSame(a, model.library.value.startupHost)
        model.toggleAutoConnect(a.id)
        assertNull(model.library.value.startupHost)
        model.toggleAutoConnect(b.id)
        model.delete(a)
        assertSame(b, model.library.value.startupHost)
        model.delete(b)
        assertEquals("", model.library.value.autoConnect)
    }

    @Test fun connectedHostsCountShellsOnceAndTrackBackgroundDisconnects() {
        val background = open(first)
        background.state.value = ShellState.Connecting
        open(ssh)
        open(ssh)
        val sessions = model.tabs.value
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            var connected = emptySet<String>()
            controller.get().setContent {
                val ids = sessions.connectedHostIds()
                SideEffect { connected = ids }
            }
            fun assertConnected(vararg hosts: Profile) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                assertEquals(hosts.map { it.id }.toSet(), connected)
            }
            assertConnected(ssh)
            background.state.value = ShellState.Active
            assertConnected(ssh, first)
            background.state.value = ShellState.Ended("Gone")
            assertConnected(ssh)
        }
    }

    @Test fun changingAPictureKeepsAllShellsAndTheirInputTargets() {
        model.library.value = Library(hosts = listOf(ssh, first))
        val one = open(ssh)
        val two = open(ssh)
        val target = two.inputTarget()
        model.avatar(ssh.id, "picture")
        assertEquals(listOf(ssh.copy(avatar = "picture"), first), model.library.value.hosts)
        assertEquals(listOf(one, two), model.tabs.value)
        assertTrue(target.current(model))
        model.avatar(ssh.id, "")
        assertEquals(ssh, model.library.value.hosts.first())
    }

    @Test fun herdrHostsKeepTheirSessionsEvenWithIdenticalChannelIds() {
        val a = open(first)
        val original = a.inputTarget()
        val layout = a.layout.value
        val b = open(second)
        assertFalse(original.current())
        assertTrue(a.active)
        assertEquals(listOf(a), model.tabs.value.onHost(first.id))
        model.navigate(b, "next_host")
        assertSame(a, model.selected.value)
        assertSame(layout, a.layout.value)
        assertFalse(original.current(model))
        assertTrue(a.inputTarget().current(model))
        model.open(second.copy(focus = "changed"))
        assertSame(b, model.selected.value)
        assertEquals(2, model.tabs.value.size)
        assertNull(model.library.value.startupHost)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun changingGesturesUpdatesTheOpenTerminalAndCancelsUnfinishedSwipes() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)
            val actions = mutableListOf<String>()
            val view = TerminalView(activity, open(first), Appearance(systemFont = true), { 0 }, {}, actions::add)
            activity.setContentView(view)
            view.layout(0, 0, 360, 500)
            view.bind(7, false, defaultGestures)
            fun touch(type: Int, x: Float) {
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now, now, type, x, 120f, 0)
                view.onTouchEvent(event)
                event.recycle()
            }
            fun swipe() {
                touch(MotionEvent.ACTION_DOWN, 300f)
                touch(MotionEvent.ACTION_MOVE, 50f)
                touch(MotionEvent.ACTION_UP, 40f)
            }
            swipe()
            touch(MotionEvent.ACTION_DOWN, 300f)
            touch(MotionEvent.ACTION_MOVE, 50f)
            val bindings = defaultGestures + (TerminalGesture.OneHorizontal to GestureAction.Agent) +
                (TerminalGesture.DoubleTap to GestureAction.Host)
            view.bind(7, false, bindings)
            touch(MotionEvent.ACTION_UP, 40f)
            swipe()
            repeat(2) {
                touch(MotionEvent.ACTION_DOWN, 100f)
                touch(MotionEvent.ACTION_UP, 100f)
            }
            assertEquals(listOf("next_tab", "next_agent", "next_host"), actions)
            view.bind(7, false, defaultGestures + (TerminalGesture.OneHorizontal to GestureAction.Wheel))
            swipe()
            assertEquals(Offset(180f, 250f), view.wheel?.bounds?.center)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun threeFingerSwipeDispatchesNextAgentFromTheTerminal() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)
            val session = open(first)
            val actions = mutableListOf<String>()
            val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, actions::add)
            activity.setContentView(view)
            view.layout(0, 0, 360, 500)
            view.bind(7, false, defaultGestures)
            Shadow.extract<TestSession>(session).output('x', 7)

            var time = SystemClock.uptimeMillis()
            fun touch(action: Int, xs: List<Float>) {
                time += 10
                val props = xs.indices.map { index -> MotionEvent.PointerProperties().apply { id = index + 3 } }.toTypedArray()
                val coords = xs.map { x -> MotionEvent.PointerCoords().apply { this.x = x; y = 120f } }.toTypedArray()
                val event = MotionEvent.obtain(time - 10, time, action, xs.size, props, coords,
                    0, 0, 1f, 1f, 0, 0, 0, 0)
                view.onTouchEvent(event)
                event.recycle()
            }
            touch(MotionEvent.ACTION_DOWN, listOf(300f))
            touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), listOf(300f, 400f))
            touch(MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), listOf(300f, 400f, 500f))
            touch(MotionEvent.ACTION_MOVE, listOf(200f, 300f, 400f))
            touch(MotionEvent.ACTION_POINTER_UP or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), listOf(200f, 300f, 400f))
            touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), listOf(200f, 300f))
            touch(MotionEvent.ACTION_UP, listOf(200f))

            assertEquals(listOf("next_agent"), actions)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun returningShowsOnlyTheSelectedSessionsCachedScreenUntilFreshOutputArrives() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            // Robolectric leaves the attached window marked GONE.
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            fun show(session: TerminalSession): TerminalView {
                val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, {})
                activity.setContentView(view)
                view.layout(0, 0, 240, 160)
                return view
            }
            val a = open(first)
            val original = show(a)
            val source = Shadow.extract<TestSession>(a)
            source.output('A', 7)
            assertEquals("A", original.lineAt(0))
            val b = open(second)
            val other = show(b)
            Shadow.extract<TestSession>(b).output('B', 7)
            assertEquals("B", other.lineAt(0))
            model.navigate(b, "next_host")
            val restored = show(a)
            assertEquals("A", restored.lineAt(0))
            source.output('C', 7)
            assertEquals("C", restored.lineAt(0))
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun reconnectKeepsTheVisibleScreenAcrossRetriesUntilNewOutputArrives() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val info = ReflectionHelpers.getField<Any>(activity.window.decorView, "mAttachInfo")
            ReflectionHelpers.setField(info, "mWindowVisibility", View.VISIBLE)
            controller.windowFocusChanged(true)
            val actions = mutableListOf<String>()
            fun show(session: TerminalSession, height: Int): TerminalView {
                val view = TerminalView(activity, session, Appearance(systemFont = true), { 0 }, {}, actions::add)
                activity.setContentView(view)
                view.layout(0, 0, 240, height)
                return view
            }
            val original = open(first)
            val view = show(original, 160)
            Shadow.extract<TestSession>(original).output('A', 7)
            assertEquals("A", view.lineAt(0))
            original.state.value = ShellState.Reconnecting
            model.reconnect(original)
            val retry = model.selected.value!!
            assertEquals("A", show(retry, 230).lineAt(0))
            retry.state.value = ShellState.Reconnecting
            model.reconnect(retry)
            val next = model.selected.value!!
            val restored = show(next, 190)
            assertEquals("A", restored.lineAt(0))
            fun doubleTap() {
                repeat(2) {
                    val now = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(now, now, action, 100f, 60f, 0)
                        restored.onTouchEvent(event)
                        event.recycle()
                    }
                }
            }
            val bindings = defaultGestures + (TerminalGesture.DoubleTap to GestureAction.Agent)
            restored.bind(0, false, bindings)
            doubleTap()
            assertTrue(actions.isEmpty())
            next.layout.value = original.layout.value!!.copy(channel = 9)
            next.state.value = ShellState.Active
            restored.bind(9, false, bindings)
            doubleTap()
            assertEquals(listOf("next_agent"), actions)
            assertEquals("A", restored.lineAt(0))
            Shadow.extract<TestSession>(next).output('B', 9)
            assertEquals("B", restored.lineAt(0))
        }
    }

    @Test fun hostsWrapOncePerConnectionAndResumeTheLastShell() {
        val a = open(first)
        val one = open(ssh)
        val b = open(second)
        val two = open(ssh)
        model.navigate(two, "next_host")
        assertSame(b, model.selected.value)
        assertSame(two, model.hostSession(ssh.id))
        model.navigate(b, "prev_host")
        assertSame(two, model.selected.value)
        model.navigate(two, "next_tab")
        assertSame(one, model.selected.value)
        model.navigate(one, "prev_host")
        assertSame(a, model.selected.value)
        model.navigate(a, "prev_host")
        assertSame(b, model.selected.value)
        model.navigate(b, "prev_host")
        assertSame(one, model.selected.value)
    }

    @Test fun shellOrderAndTabSwipesStayOnOneHost() {
        val other = open(ssh.copy(id = "other"))
        val one = open(ssh)
        val two = open(ssh)
        val three = open(ssh)
        model.move(three, 0)
        assertEquals(listOf(three, one, two), model.tabs.value.onHost(ssh.id))
        model.navigate(three, "prev_tab")
        assertSame(two, model.selected.value)
        model.navigate(two, "next_tab")
        assertSame(three, model.selected.value)
        model.navigate(three, "next_host")
        assertSame(other, model.selected.value)
        model.navigate(other, "next_tab")
        assertSame(other, model.selected.value)
    }

    @Test fun closingTheFirstShellStaysLocalThenReturnsToTheOtherHost() {
        val a = open(first)
        val one = open(ssh)
        val two = open(ssh)
        model.select(one)
        model.close(one)
        assertSame(two, model.selected.value)
        model.close(two)
        assertNull(model.hostSession(ssh.id))
        assertSame(a, model.selected.value)
        model.select(two)
        assertSame(a, model.selected.value)
        model.disconnectAll()
        assertNull(model.hostSession(first.id))
        assertNull(model.selected.value)
    }

    @Test fun skipDisconnectedHostsAndIgnoreStaleSwipes() {
        val a = open(first)
        val one = open(ssh)
        val two = open(ssh)
        val b = open(second)
        two.state.value = ShellState.Ended("Gone")
        model.navigate(b, "prev_host")
        assertSame(one, model.selected.value)
        model.navigate(b, "next_host")
        assertSame(one, model.selected.value)
        one.state.value = ShellState.Ended("Gone")
        model.navigate(one, "prev_host")
        assertSame(a, model.selected.value)
        model.navigate(a, "next_host")
        assertSame(b, model.selected.value)
        a.state.value = ShellState.Ended("Gone")
        val target = b.inputTarget()
        model.navigate(b, "next_host")
        assertTrue(target.current(model))
    }
}
