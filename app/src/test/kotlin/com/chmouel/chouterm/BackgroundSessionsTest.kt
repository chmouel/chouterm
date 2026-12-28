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
    private val sessions = BackgroundSessions(app, { disconnected++ }, { fail(it) })

    @Test fun overlappingActivitiesKeepTheSessionVisible() {
        sessions.activityStarted()
        sessions.connected(true)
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
        val old = shadowOf(sessions.disconnectAction()).savedIntent
        sessions.connected(false)
        sessions.connected(true)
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
        main.idleFor(Duration.ofHours(2))
        sessions.activityStopped()
        main.idleFor(Duration.ofMinutes(89))
        sessions.activityStarted()
        assertTrue(alarms.scheduledAlarms.isEmpty())
        sessions.activityStopped()
        main.idleFor(Duration.ofMinutes(89))
        sessions.connected(true)
        assertEquals(0, disconnected)
        main.idleFor(Duration.ofMinutes(1))
        assertEquals(1, disconnected)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun resumeAfterSleepChecksDeadlineBeforeRestoring() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.activityStopped()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(91))
        sessions.activityStarted()
        main.idleFor(Duration.ofHours(2))
        assertEquals(1, disconnected)
    }

    @Test fun closingLastSessionCancelsExpiryForNextConnection() {
        sessions.activityStarted()
        sessions.connected(true)
        sessions.activityStopped()
        sessions.connected(false)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        sessions.activityStarted()
        sessions.connected(true)
        main.idleFor(Duration.ofHours(2))
        assertEquals(0, disconnected)
    }
}
