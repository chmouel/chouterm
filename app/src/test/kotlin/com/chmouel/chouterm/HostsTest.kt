package com.chmouel.chouterm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HostsTest {
    private val host = Profile("Test", "localhost", 2222, "tester", 2, "sealed fixture", "test pin")

    @Test fun changingTheLoginOrEndpointInvalidatesCredentialBinding() {
        assertArrayEquals(host.identity, host.copy(name = "Renamed", color = 3).identity)
        for (different in listOf(host.copy(id = "new"), host.copy(address = "other"),
                host.copy(port = 22), host.copy(user = "different"))) {
            assertFalse(host.identity.contentEquals(different.identity))
        }
    }

    @Test fun savedHostsPinsAndSettingsSurviveReload() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val second = host.copy(id = "second", user = "other", encrypted = "other fixture")
        val saved = Library(listOf(host, second), host.id, Appearance(true, 18, true, 2, 50000))
        Hosts(app).save(saved)
        assertEquals(saved, Hosts(app).load())
        Hosts(app).save(Library())
        assertEquals(Library(), Hosts(app).load())
    }
}
