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
class WheelActionTest {
    private val packet = """
        {"idle":[],"canCreateWorkspace":%s,"channel":9,"focus":null,
        "layout":{"space":"a","version":4,"spaces":[]}}
    """.trimIndent()

    private fun layout(canCreateWorkspace: Boolean) =
        CoreLayout.decode(byteArrayOf(0) + packet.format(canCreateWorkspace).toByteArray())

    @Test fun newWorkspaceIsAvailableOnlyWhenTheLayoutCanCreateOne() {
        val available = WheelBuiltin.NewWorkspace.available(layout(true), 1, false)
        assertTrue(available)
        assertFalse(WheelBuiltin.NewWorkspace.available(layout(false), 1, false))
        assertFalse(WheelBuiltin.NewWorkspace.available(null, 1, false))
    }

    @Test fun sshHostsWithTheDefaultWheelGetTheSshDefault() {
        val ssh = Profile("Test", "demo", 22, "user", 0)
        val herdr = Profile("Test", "demo", 22, "user", 0, backend = Backend.Herdr)
        assertEquals(sshDefaultWheel, wheelFor(ssh, defaultWheel))
        assertEquals(defaultWheel, wheelFor(herdr, defaultWheel))
        val custom = defaultWheel.reversed()
        assertEquals(custom, wheelFor(ssh, custom))
    }

    @Test fun storedSixSlotDefaultWheelMigratesToTheNewDefault() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        store.save(Library(wheel = previousDefaultWheel))
        assertEquals(defaultWheel, store.load().wheel)
        val custom = previousDefaultWheel.toMutableList().apply { set(1, WheelAction.Snippets) }
        store.save(Library(wheel = custom))
        assertEquals(custom, store.load().wheel)
        store.save(Library())
    }
}
