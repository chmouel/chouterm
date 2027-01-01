package com.chmouel.chouterm

import android.app.AlarmManager
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BackgroundSessionsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
    private val main = shadowOf(Looper.getMainLooper())
    private var disconnected = 0
    private var reported = 0
    private val sessions = BackgroundSessions(app, { disconnected++ }, { reported++ })

    @Test fun customMinutesUpdateTheNotificationAndExpiry() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        assertNotNull(shadowOf(app).nextStartedService)
        sessions.configure(7)
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals("Disconnects after 7 minutes in the background", sessions.description)
        sessions.activityStopped()
        assertEquals(1, alarms.scheduledAlarms.size)
        main.idleFor(Duration.ofMinutes(6))
        assertEquals(0, disconnected)
        main.idleFor(Duration.ofMinutes(1))
        assertEquals(1, disconnected)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun noTimeLimitCancelsTheTimerButKeepsManualDisconnect() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        sessions.activityStopped()
        sessions.configure(BackgroundSessions.UNLIMITED)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        main.idleFor(Duration.ofHours(5))
        ShadowSystemClock.simulateDeepSleep(Duration.ofHours(5))
        sessions.activityStarted()
        assertEquals(0, disconnected)
        assertTrue(sessions.running)
        sessions.receive(shadowOf(sessions.disconnectAction()).savedIntent)
        assertEquals(1, disconnected)
    }

    @Test fun turningOffBackgroundSessionsStopsTheServiceAndPreservesRotation() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        val old = shadowOf(sessions.disconnectAction()).savedIntent
        sessions.configure(BackgroundSessions.OFF)
        assertFalse(sessions.running)
        assertNotNull(shadowOf(app).nextStoppedService)
        sessions.receive(old)
        sessions.activityStopped(changingConfigurations = true)
        sessions.activityStarted()
        assertFalse(sessions.running)
        assertEquals(0, disconnected)
        sessions.activityStopped()
        assertEquals(1, disconnected)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun disconnectingWhileForegroundStartupIsPendingLetsTheServiceStopItself() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.connected(false)
        assertFalse(sessions.running)
        assertNull(shadowOf(app).nextStoppedService)

        assertTrue(sessions.serviceStarted())

        assertNull(shadowOf(app).nextStoppedService)
    }

    @Test fun overlappingForegroundStartsRemainPendingUntilEachCallbackRuns() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.configure(7)
        sessions.connected(false)
        assertNull(shadowOf(app).nextStoppedService)

        assertTrue(sessions.serviceStarted())
        sessions.connected(true)
        sessions.connected(false)
        assertNull(shadowOf(app).nextStoppedService)
        assertTrue(sessions.serviceStarted())
        assertTrue(sessions.serviceStarted())

        sessions.connected(true)
        sessions.serviceStarted()
        sessions.connected(false)
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun failedForegroundStartClearsOnlyItsPendingRequest() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.configure(7)
        assertTrue(sessions.failed())
        assertFalse(sessions.running)
        assertEquals(1, reported)
        assertNull(shadowOf(app).nextStoppedService)

        assertTrue(sessions.serviceStarted())
        sessions.connected(true)
        sessions.connected(false)
        assertNull(shadowOf(app).nextStoppedService)
        assertTrue(sessions.serviceStarted())
    }

    @Test fun failedForegroundRefreshKeepsTheActiveServiceAndDisconnectAction() {
        sessions.activityStarted()
        sessions.connected(true)
        assertFalse(sessions.serviceStarted())
        val disconnect = shadowOf(sessions.disconnectAction()).savedIntent

        sessions.configure(7)
        assertFalse(sessions.failed())

        assertTrue(sessions.running)
        assertEquals(1, reported)
        sessions.receive(disconnect)
        assertEquals(1, disconnected)
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun failedServiceRefreshKeepsTheActiveServiceAndDisconnectAction() {
        sessions.activityStarted()
        sessions.connected(true)
        assertFalse(sessions.serviceStarted())
        val disconnect = shadowOf(sessions.disconnectAction()).savedIntent

        sessions.configure(7)
        sessions.startRequestFailed()

        assertTrue(sessions.running)
        assertEquals(1, reported)
        sessions.receive(disconnect)
        assertEquals(1, disconnected)
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun failedNotificationRefreshRemainsEligibleForRetry() {
        var notificationsEnabled = true
        var rejectStart = false
        var starts = 0
        val refresh = BackgroundSessions(app, {}, {}, { notificationsEnabled }) {
            starts++
            if (rejectStart) throw IllegalStateException("rejected")
        }
        refresh.activityStarted()
        refresh.connected(true)
        assertEquals(1, starts)
        assertFalse(refresh.serviceStarted())

        notificationsEnabled = false
        rejectStart = true
        refresh.sync()
        assertEquals(2, starts)
        assertTrue(refresh.running)

        rejectStart = false
        refresh.sync()
        assertEquals(3, starts)
        assertFalse(refresh.failed())
        refresh.sync()
        assertEquals(4, starts)
    }

    @Test fun overlappingActivitiesKeepTheSessionVisible() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        sessions.activityStarted()
        sessions.activityStopped()
        main.idleFor(Duration.ofHours(2))
        assertEquals(0, disconnected)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        sessions.activityStopped()
        main.idleFor(Duration.ofMinutes(90))
        assertEquals(1, disconnected)
    }

    @Test fun disconnectTargetsOnlyTheCurrentServiceLifetime() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        val old = shadowOf(sessions.disconnectAction()).savedIntent
        sessions.connected(false)
        sessions.connected(true)
        sessions.serviceStarted()
        sessions.receive(old)
        assertTrue(sessions.running)
        assertEquals(0, disconnected)
        sessions.receive(shadowOf(sessions.disconnectAction()).savedIntent)
        assertFalse(sessions.running)
        assertEquals(1, disconnected)
    }

    @Test fun onlyTimeContinuouslyHiddenCounts() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        main.idleFor(Duration.ofHours(2))
        sessions.activityStopped()
        main.idleFor(Duration.ofMinutes(89))
        sessions.activityStarted()
        assertTrue(alarms.scheduledAlarms.isEmpty())
        sessions.activityStopped()
        main.idleFor(Duration.ofMinutes(89))
        sessions.connected(true)
        sessions.serviceStarted()
        assertEquals(0, disconnected)
        main.idleFor(Duration.ofMinutes(1))
        assertEquals(1, disconnected)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun resumeAfterSleepChecksDeadlineBeforeRestoring() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        sessions.activityStopped()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(91))
        sessions.activityStarted()
        main.idleFor(Duration.ofHours(2))
        assertEquals(1, disconnected)
    }

    @Test fun closingLastSessionCancelsExpiryForNextConnection() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        sessions.activityStopped()
        sessions.connected(false)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        sessions.activityStarted()
        sessions.connected(true)
        sessions.serviceStarted()
        main.idleFor(Duration.ofHours(2))
        assertEquals(0, disconnected)
    }
}
