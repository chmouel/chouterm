package com.chmouel.chouterm

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ChouTermApp::class, manifest = Config.NONE)
class SessionServiceTest {
    @Test fun pendingStartPromotesThenStopsWhenTheConnectionHasEnded() {
        val app = RuntimeEnvironment.getApplication() as ChouTermApp
        app.sessions.activityStarted()
        app.sessions.connected(true)
        app.sessions.connected(false)

        val service = Robolectric.buildService(SessionService::class.java).create().startCommand(0, 1).get()

        assertTrue(shadowOf(service).isStoppedBySelf)
    }
}
