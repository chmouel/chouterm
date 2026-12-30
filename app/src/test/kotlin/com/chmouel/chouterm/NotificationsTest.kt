package com.chmouel.chouterm

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Looper
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NotificationsTest {

    private class FakePoster : SystemAlertPoster {
        val posted = mutableListOf<Pair<Int, TerminalAlert>>()
        val cancelled = mutableListOf<Int>()
        var allowed = true

        override fun post(notificationId: Int, alert: TerminalAlert): Boolean {
            if (!allowed) return false
            posted += notificationId to alert
            return true
        }

        override fun cancel(notificationId: Int) {
            cancelled += notificationId
        }
    }

    @Test
    fun visiblePaneSuppressesForegroundAlertsAndOutOfViewShowsReplaceableFiveSecondPopup() {
        var now = 1_000L
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val poster = FakePoster()
        val visibleTarget = AlertTarget.HerdrPane(1L, "t1", 100L)
        val hiddenTarget = AlertTarget.HerdrPane(1L, "t2", 200L)
        val dispatcher = NotificationDispatcher(
            isSessionConnected = { it == 1L },
            isTargetVisible = { it == visibleTarget },
            poster = poster,
            clock = { now },
            scheduleDismiss = { delay, task -> scheduled += delay to task },
            cancelDismiss = { task -> scheduled.removeAll { it.second === task } },
        )
        dispatcher.setForeground(true)

        // Visible pane suppresses both Herdr and OSC alerts.
        assertNull(dispatcher.dispatch(AlertSource.Agent, visibleTarget, "Work · p1", "", "Agent finished"))
        assertNull(dispatcher.dispatch(AlertSource.Terminal, visibleTarget, "Work · p1", "", "Build done"))
        assertNull(dispatcher.popup.value)
        assertTrue(poster.posted.isEmpty())

        // Out-of-view pane shows popup with 5s dismissal timer.
        val first = dispatcher.dispatch(AlertSource.Agent, hiddenTarget, "Work · p2", "Claude", "Finished patch")
        assertNotNull(first)
        assertEquals(first, dispatcher.popup.value)
        assertEquals(1, scheduled.size)
        assertEquals(POPUP_TIMEOUT_MS, scheduled.single().first)

        // A new alert replaces the current popup and resets the 5s timer.
        val second = dispatcher.dispatch(AlertSource.Terminal, AlertTarget.Shell(1L), "prod", "", "Deploy complete")
        assertNotNull(second)
        assertEquals(second, dispatcher.popup.value)
        assertEquals(1, scheduled.size)

        // Firing the 5s timer dismisses the popup.
        scheduled.removeAt(0).second.run()
        assertNull(dispatcher.popup.value)
        assertTrue(poster.posted.isEmpty())
    }

    @Test
    fun backgroundDeliveryUsesSeparatePrivateChannelsAndRespectsPermissionDenial() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        val shadowManager = shadowOf(manager)
        val shadowApp = shadowOf(app)

        // Permission denied -> does not post or throw.
        shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val poster = AndroidAlertPoster(app)
        val dispatcher = NotificationDispatcher(
            isSessionConnected = { it == 7L },
            isTargetVisible = { false },
            poster = poster,
        )
        dispatcher.setForeground(false)
        assertNull(
            dispatcher.dispatch(
                AlertSource.Agent,
                AlertTarget.HerdrPane(7L, "t2", 200L),
                "Work · Claude",
                "Done",
                "Secret build output",
            ),
        )
        assertTrue(shadowManager.allNotifications.isEmpty())

        // Permission granted -> posts on separate channels with private lock screen visibility.
        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val agentAlert = dispatcher.dispatch(
            AlertSource.Agent,
            AlertTarget.HerdrPane(7L, "t2", 200L),
            "Work · Claude",
            "Done",
            "Secret build output",
        )
        val oscAlert = dispatcher.dispatch(
            AlertSource.Terminal,
            AlertTarget.Shell(7L),
            "prod",
            "",
            "Tests passed",
        )
        assertNotNull(agentAlert)
        assertNotNull(oscAlert)

        val channels = manager.notificationChannels.associateBy { it.id }
        assertTrue(AGENT_ALERT_CHANNEL in channels)
        assertTrue(TERMINAL_ALERT_CHANNEL in channels)
        assertEquals(Notification.VISIBILITY_PRIVATE, channels.getValue(AGENT_ALERT_CHANNEL).lockscreenVisibility)
        assertEquals(Notification.VISIBILITY_PRIVATE, channels.getValue(TERMINAL_ALERT_CHANNEL).lockscreenVisibility)

        val posted = shadowManager.allNotifications
        assertEquals(2, posted.size)
        val byChannel = posted.associateBy { it.channelId }
        val agentNotif = byChannel.getValue(AGENT_ALERT_CHANNEL)
        val termNotif = byChannel.getValue(TERMINAL_ALERT_CHANNEL)
        assertEquals(Notification.VISIBILITY_PRIVATE, agentNotif.visibility)
        assertEquals(Notification.VISIBILITY_PRIVATE, termNotif.visibility)
        // Lock-screen publicVersion must not contain remote text.
        val publicAgentText = agentNotif.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        assertFalse(publicAgentText.orEmpty().contains("Secret"))
        val publicTermText = termNotif.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        assertFalse(publicTermText.orEmpty().contains("Tests passed"))

        // Discarding the session cancels posted Android notifications.
        dispatcher.discardSession(7L)
        assertTrue(shadowManager.allNotifications.isEmpty())
    }

    @Test
    fun oscRateLimitingAndSessionDisconnectBoundPendingAlerts() {
        var now = 10_000L
        val poster = FakePoster()
        val connected = mutableSetOf(1L)
        val dispatcher = NotificationDispatcher(
            isSessionConnected = { it in connected },
            isTargetVisible = { false },
            poster = poster,
            clock = { now },
        )
        dispatcher.setForeground(false)

        val target = AlertTarget.Shell(1L)
        // Duplicate OSC within cooldown is suppressed.
        assertNotNull(dispatcher.dispatch(AlertSource.Terminal, target, "prod", "", "ping"))
        now += 500L
        assertNull(dispatcher.dispatch(AlertSource.Terminal, target, "prod", "", "ping"))

        // Burst cap limits repeated OSC output to 3 within 5s window.
        now += 100L
        assertNotNull(dispatcher.dispatch(AlertSource.Terminal, target, "prod", "", "msg 2"))
        now += 100L
        assertNotNull(dispatcher.dispatch(AlertSource.Terminal, target, "prod", "", "msg 3"))
        now += 100L
        assertNull(dispatcher.dispatch(AlertSource.Terminal, target, "prod", "", "msg 4"))

        // After window elapses, new OSC is allowed again.
        now += 6_000L
        assertNotNull(dispatcher.dispatch(AlertSource.Terminal, target, "prod", "", "msg 5"))

        // Disconnected session drops new alerts.
        connected.clear()
        assertNull(dispatcher.dispatch(AlertSource.Agent, target, "prod", "", "After disconnect"))
    }

    @Test
    fun rexAlertsKeepTheirChannelAndBlockIdentity() {
        val app = RuntimeEnvironment.getApplication()
        val agent = CoreAlert("block:123", 0, "blocked", "Codex", "Permission requested")
        val osc = agent.copy(kind = "terminal", title = "Build", message = "")
        assertEquals(AlertSource.Agent, agent.source)
        assertEquals(AlertSource.Terminal, osc.source)
        assertEquals("", osc.body)
        val target = AlertTarget.HerdrPane(7L, agent.terminal, agent.created)
        val alert = TerminalAlert(1L, agent.source, target, "Work", agent.title, agent.body, 0)
        assertEquals(target, parseAlertIntent(createAlertIntent(app, alert)))
    }

    @Test
    fun movedPaneResolvesAgainstCurrentLayoutAndStaleIntentReturnsNullOrNoOp() {
        val packet = byteArrayOf(0) + """{
            "channel": 4,
            "idle": [],
            "canCreateWorkspace": true,
            "notice": null,
            "focus": {"space": "s1", "tab": "tab1", "pane": "p1", "terminal": "t1", "created": 10},
            "layout": {
                "space": "s1",
                "version": 9,
                "spaces": [
                    {
                        "id": "s1", "title": "Main", "shared": true,
                        "tabs": [{"id": "tab1", "title": "Shell", "panes": [
                            {"id": "p1", "terminal": "t1", "title": "zsh", "created": 10, "agent": null, "status": "idle", "cwd": "/tmp"}
                        ]}]
                    },
                    {
                        "id": "s2", "title": "MovedHere", "shared": true,
                        "tabs": [{"id": "tab9", "title": "Agent", "panes": [
                            {"id": "p9", "terminal": "t2", "title": "Claude", "created": 20, "agent": "claude", "status": "done", "cwd": "/tmp"}
                        ]}]
                    }
                ]
            },
            "alerts": [
                {"terminal": "t2", "created": 20, "kind": "done", "title": "Claude", "message": "Ready"}
            ]
        }""".toByteArray()

        val decoded = CoreLayout.decodePacket(packet)
        assertEquals(1, decoded.alerts.size)
        assertEquals("t2", decoded.alerts.single().terminal)
        assertEquals("done", decoded.alerts.single().kind)

        // Pane t2/20 moved to workspace s2, tab9, p9 -> resolveTerminal finds its current CoreFocus.
        val resolved = decoded.layout.resolveTerminal("t2", 20L)
        assertNotNull(resolved)
        assertEquals(CoreFocus("s2", "tab9", "p9", "t2", 20L), resolved!!.focus)

        // Stale/removed terminal returns null.
        assertNull(decoded.layout.resolveTerminal("t-removed", 99L))
        assertNull(decoded.layout.resolveTerminal("t2", 999L))

        // Intent round-trip for HerdrPane and Shell, ignoring Recents history replays.
        val app = RuntimeEnvironment.getApplication()
        val paneAlert = TerminalAlert(5L, AlertSource.Agent, AlertTarget.HerdrPane(3L, "t2", 20L), "Main", "Claude", "Ready", 0)
        val paneIntent = createAlertIntent(app, paneAlert)
        assertEquals(AlertTarget.HerdrPane(3L, "t2", 20L), parseAlertIntent(paneIntent))
        paneIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(parseAlertIntent(paneIntent))

        val shellAlert = TerminalAlert(6L, AlertSource.Terminal, AlertTarget.Shell(4L), "prod", "", "Done", 1)
        assertEquals(AlertTarget.Shell(4L), parseAlertIntent(createAlertIntent(app, shellAlert)))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [33], manifest = Config.NONE)
    fun alertPopupPlacesAboveWorkspaceNameInTopRightCorner() {
        ShadowChoreographer.setPaused(true)
        val alert = TerminalAlert(
            id = 1L,
            source = AlertSource.Agent,
            target = AlertTarget.HerdrPane(1L, "t2", 20L),
            sourceLabel = "Lab · Claude",
            title = "Done",
            message = "Build finished",
            accentIndex = 0,
        )
        var popupBottom = -1f
        var popupRight = -1f
        var workspaceTop = -1f

        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            controller.get().setContent {
                Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopRight) {
                    Column(horizontalAlignment = AbsoluteAlignment.Right) {
                        AlertPopup(
                            alert = alert,
                            light = false,
                            onOpen = {},
                            onDismiss = {},
                            modifier = Modifier.onGloballyPositioned {
                                val b = it.boundsInRoot()
                                popupBottom = b.bottom
                                popupRight = b.right
                            },
                        )
                        Box(
                            Modifier
                                .size(120.dp, 40.dp)
                                .onGloballyPositioned { workspaceTop = it.boundsInRoot().top },
                        )
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val root = controller.get().window.decorView
            val spec = MeasureSpec.makeMeasureSpec(600, MeasureSpec.EXACTLY)
            root.requestLayout()
            root.measure(spec, spec)
            root.layout(0, 0, 600, 600)

            assertTrue("Popup should be aligned to the top-right", popupRight >= 580f)
            assertTrue("Popup should sit above WorkspaceName ($popupBottom <= $workspaceTop)", popupBottom > 0f && popupBottom <= workspaceTop)
        }
    }

    @Test
    fun sanitizationTruncationOscDecodingAndTitleDedupBehaveCorrectly() {
        // Strips bidi/format and control characters, collapses whitespace.
        assertEquals("Title Line", sanitizeAlertText("\u202ETitle\t\n\u0001  Line\u2066", 80))
        // Truncation never emits a trailing space at word or surrogate-pair boundaries.
        assertEquals("hello", sanitizeAlertText("hello world", 6))
        assertEquals("hello w", sanitizeAlertText("hello world", 7))
        assertEquals("hello", sanitizeAlertText("hello 😀", 7))
        assertEquals("hello 😀", sanitizeAlertText("hello 😀", 8))
        assertEquals("a", sanitizeAlertText("a 😀", 3))
        assertEquals("", sanitizeAlertText("   \t\n\u202E", 20))
        assertEquals("", sanitizeAlertText("abc", 0))

        // OSC JSON decoding handles valid, malformed, and null/empty payloads.
        assertEquals(
            listOf("Build" to "Passed", "" to "Ping"),
            decodeOscNotifications("""[{"title":"Build","body":"Passed"},{"body":"Ping"}]"""),
        )
        assertTrue(decodeOscNotifications(null).isEmpty())
        assertTrue(decodeOscNotifications("").isEmpty())
        assertTrue(decodeOscNotifications("{not valid json").isEmpty())

        // Duplicate title == message collapses title to empty string.
        val poster = FakePoster()
        val dispatcher = NotificationDispatcher(
            isSessionConnected = { true },
            isTargetVisible = { false },
            poster = poster,
        )
        dispatcher.setForeground(false)
        val deduped = dispatcher.dispatch(AlertSource.Agent, AlertTarget.Shell(1L), "prod", "Done", "Done")
        assertNotNull(deduped)
        assertEquals("", deduped!!.title)
        assertEquals("Done", deduped.message)

        // When poster.post fails in background, dispatch returns null.
        poster.allowed = false
        assertNull(dispatcher.dispatch(AlertSource.Agent, AlertTarget.Shell(1L), "prod", "Title", "Body"))
    }

    @Test
    fun parseAlertIntentRejectsSpoofedTokensAndMalformedExtras() {
        val app = RuntimeEnvironment.getApplication()
        val alert = TerminalAlert(9L, AlertSource.Agent, AlertTarget.Shell(4L), "prod", "", "Done", 0)

        // Missing data URI is rejected.
        val noData = Intent(app, MainActivity::class.java)
            .setAction(ACTION_OPEN_ALERT)
            .putExtra(EXTRA_SESSION_ID, 4L)
        assertNull(parseAlertIntent(noData))

        // Wrong scheme is rejected.
        val wrongScheme = Intent(app, MainActivity::class.java)
            .setAction(ACTION_OPEN_ALERT)
            .setData(Uri.fromParts("https", "example/9", null))
            .putExtra(EXTRA_SESSION_ID, 4L)
        assertNull(parseAlertIntent(wrongScheme))

        // Wrong token is rejected before touching intent extras.
        val spoofed = object : Intent(app, MainActivity::class.java) {
            override fun getLongExtra(name: String?, defaultValue: Long): Long {
                throw AssertionError("extras must not be unparceled when token is invalid")
            }
        }
            .setAction(ACTION_OPEN_ALERT)
            .setData(Uri.fromParts("chouterm-alert", "forged-token/9", null))
        assertNull(parseAlertIntent(spoofed))

        // Malformed parcelable extra on a matching token intent returns null instead of crashing.
        val corrupted = object : Intent(createAlertIntent(app, alert)) {
            override fun getLongExtra(name: String?, defaultValue: Long): Long {
                throw BadParcelableException("untrusted parcelable")
            }
        }
        assertNull(parseAlertIntent(corrupted))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [TestSession::class])
class TerminalModelNotificationsTest {
    private val app = RuntimeEnvironment.getApplication() as ChouTermApp
    private val model = app.model
    private val coreHost = Profile("Core", "core", 22, "user", 0, backend = Backend.Herdr)
    private val sshHost = Profile("Shell", "shell", 22, "user", 1)

    @After
    fun cleanup() {
        model.setOverlayOpen(false)
        model.setForeground(false)
        model.disconnectAll()
    }

    private fun twoPaneLayout(focusedTerminal: String = "t1", focusedCreated: Long = 10L): CoreLayout {
        val packet = byteArrayOf(0) + """{
            "channel": 4,
            "idle": [],
            "canCreateWorkspace": true,
            "notice": null,
            "focus": {"space": "s1", "tab": "tab1", "pane": "p1", "terminal": "$focusedTerminal", "created": $focusedCreated},
            "layout": {
                "space": "s1",
                "version": 9,
                "spaces": [
                    {
                        "id": "s1", "title": "Main", "shared": true,
                        "tabs": [{"id": "tab1", "title": "Shell", "panes": [
                            {"id": "p1", "terminal": "t1", "title": "zsh", "created": 10, "agent": null, "status": "idle", "cwd": "/tmp"}
                        ]}]
                    },
                    {
                        "id": "s2", "title": "Agents", "shared": true,
                        "tabs": [{"id": "tab9", "title": "Agent", "panes": [
                            {"id": "p9", "terminal": "t2", "title": "Claude", "created": 20, "agent": "claude", "status": "done", "cwd": "/tmp"}
                        ]}]
                    }
                ]
            }
        }""".toByteArray()
        return CoreLayout.decode(packet)
    }

    private fun openActive(host: Profile, layout: CoreLayout? = null): TerminalSession {
        model.open(host)
        return model.selected.value!!.apply {
            if (layout != null) this.layout.value = layout
            state.value = ShellState.Active
        }
    }

    @Test
    fun openAlertTargetRoutesShellAndMovedHerdrPaneAndRespectsSelectPaneFailure() {
        val core = openActive(coreHost, twoPaneLayout())
        val shell = openActive(sshHost)
        model.setForeground(true)

        // Dispatch popup for core's moved pane t2 while shell is selected.
        val paneTarget = AlertTarget.HerdrPane(core.id, "t2", 20L)
        assertNotNull(model.notifications.dispatch(AlertSource.Agent, paneTarget, "Agents · Claude", "", "Done"))
        assertEquals(paneTarget, model.notifications.popup.value?.target)

        // When selectPane fails (e.g., switch already in flight), openAlertTarget returns false without side effects.
        ReflectionHelpers.setField(core, "switching", true)
        val beforeOpened = model.alertOpened.value
        assertFalse(model.openAlertTarget(paneTarget))
        assertSame(shell, model.selected.value)
        assertEquals(beforeOpened, model.alertOpened.value)
        assertEquals(paneTarget, model.notifications.popup.value?.target)

        // Once switching clears, openAlertTarget switches pane, selects session, clears popup, and increments alertOpened.
        ReflectionHelpers.setField(core, "switching", false)
        assertTrue(model.openAlertTarget(paneTarget))
        assertSame(core, model.selected.value)
        assertEquals(beforeOpened + 1, model.alertOpened.value)
        assertNull(model.notifications.popup.value)
        val cmd = Shadow.extract<TestSession>(core).selection
        assertEquals("t2", cmd.getJSONObject("target").getString("terminal"))

        // Opening a Shell alert switches back to the shell session and increments alertOpened.
        val shellTarget = AlertTarget.Shell(shell.id)
        assertNotNull(model.notifications.dispatch(AlertSource.Terminal, shellTarget, "Shell", "", "Build done"))
        assertTrue(model.openAlertTarget(shellTarget))
        assertSame(shell, model.selected.value)
        assertEquals(beforeOpened + 2, model.alertOpened.value)
        assertNull(model.notifications.popup.value)

        // Stale/unknown session ID returns false without side effects.
        assertFalse(model.openAlertTarget(AlertTarget.Shell(999_999L)))
        assertEquals(beforeOpened + 2, model.alertOpened.value)
    }

    @Test
    fun overlayOpenAndForegroundSelectControlVisibilitySuppressionAndClearing() {
        val core = openActive(coreHost, twoPaneLayout())
        val shell = openActive(sshHost)
        val shellTarget = AlertTarget.Shell(shell.id)
        val corePaneTarget = AlertTarget.HerdrPane(core.id, "t1", 10L)

        model.setForeground(true)
        model.setOverlayOpen(false)
        // Visible shell suppresses foreground alerts.
        assertNull(model.notifications.dispatch(AlertSource.Terminal, shellTarget, "Shell", "", "Suppressed"))

        // Opening a FullScreen overlay means the terminal is obscured: alert for active shell shows popup.
        model.setOverlayOpen(true)
        assertNotNull(model.notifications.dispatch(AlertSource.Terminal, shellTarget, "Shell", "", "Visible over overlay"))
        assertEquals(shellTarget, model.notifications.popup.value?.target)

        // Closing the overlay while foregrounded clears the now-visible target.
        model.setOverlayOpen(false)
        assertNull(model.notifications.popup.value)

        // Selecting another tab clears notifications for the newly visible target.
        assertNotNull(model.notifications.dispatch(AlertSource.Agent, corePaneTarget, "Main · zsh", "", "Ready"))
        assertEquals(corePaneTarget, model.notifications.popup.value?.target)
        model.select(core)
        assertNull(model.notifications.popup.value)
    }

    @Test
    fun reconnectAndCloseDiscardNotificationsAndInvalidateOldSessionIntents() {
        val manager = app.getSystemService(NotificationManager::class.java)
        val shadowManager = shadowOf(manager)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val core = openActive(coreHost, twoPaneLayout())
        val oldId = core.id
        val oldTarget = AlertTarget.HerdrPane(oldId, "t2", 20L)

        model.setForeground(false)
        val alert = model.notifications.dispatch(AlertSource.Agent, oldTarget, "Agents · Claude", "", "Finished")
        assertNotNull(alert)
        assertEquals(1, shadowManager.allNotifications.size)

        // Reconnect allocates a new session ID and discards old notifications.
        core.state.value = ShellState.Reconnecting
        model.reconnect(core)
        val replacement = model.selected.value!!
        assertNotSame(core, replacement)
        assertNotEquals(oldId, replacement.id)
        assertTrue(shadowManager.allNotifications.isEmpty())
        assertFalse(model.openAlertTarget(oldTarget))

        // Close also cancels posted notifications for that session.
        replacement.state.value = ShellState.Active
        val newTarget = AlertTarget.HerdrPane(replacement.id, "t2", 20L)
        assertNotNull(model.notifications.dispatch(AlertSource.Agent, newTarget, "Agents · Claude", "", "Again"))
        assertEquals(1, shadowManager.allNotifications.size)
        model.close(replacement)
        assertTrue(shadowManager.allNotifications.isEmpty())
        assertFalse(model.openAlertTarget(newTarget))
    }
}
