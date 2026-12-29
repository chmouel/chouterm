package com.chmouel.chouterm

import android.hardware.biometrics.BiometricManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.annotation.Config
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class PinVaultTest {
    private val app = RuntimeEnvironment.getApplication()
    private val device = KeyGenerator.getInstance("AES").generateKey()
    private val pin = "012345"

    @Test fun preferBiometricsThenDeviceCredentialThenPin() {
        assertEquals(KeyProtection.Biometric, selectProtection { true })
        assertEquals(KeyProtection.Device, selectProtection { it == KeyProtection.Device })
        assertEquals(KeyProtection.Pin, selectProtection { false })
        assertThrows(VaultError::class.java) { selectProtection { throw VaultError("Cancelled") } }
    }

    @Test fun pinAllowsLeadingZerosAndOnlySixToTwelveDigits() {
        assertTrue(validPin(pin))
        assertTrue(validPin("012345678901"))
        for (invalid in listOf("", "12345", "1234567890123", "12345a", "12345 ")) assertFalse(validPin(invalid))
    }

    @Test fun savedKeysKeepTheirProtectionAcrossRestarts() = runBlocking {
        val store = Hosts(app)
        val library = Library(keys = KeyProtection.entries.map {
            VaultKey(it.name, it.label, "sealed", protection = it)
        })
        store.save(library)
        assertEquals(library, store.load())
        store.save(Library())
    }

    @Test fun setupCannotReplaceThePinUntilItsLastKeyIsDeleted() = runBlocking {
        val store = Hosts(app)
        val vault = PinVault(app) { device }
        val original = vault.setup(pin)
        val key = KeyVault.importKey(app, "Work", "", "private key") { original }
        store.save(Library(keys = listOf(key)))
        assertTrue(runCatching { vault.setup("123456") }.exceptionOrNull() is VaultError)
        assertEquals(original, vault.unlock(pin))
        store.save(Library())
        assertTrue(runCatching { vault.unlock(pin) }.exceptionOrNull() is VaultError)
        assertNotEquals(original, vault.setup("123456"))
    }

    @Test fun changingPinKeepsKeysAndBackupPortable() = runBlocking {
        val vault = PinVault(app) { device }
        val original = vault.setup(pin)
        val first = KeyVault.importKey(app, "Work", "passphrase", "private key") { original }
        val second = KeyVault.importKey(app, "Home", "", "another key") { original }
        assertEquals(KeyProtection.Pin, first.protection)
        val host = Profile("Test", "localhost", 22, "tester", 0)
        assertTrue(runCatching { vault.unlock("123456", "654321") }.exceptionOrNull() is VaultError)
        vault.unlock(pin, "654321")
        assertTrue(runCatching { vault.unlock(pin) }.exceptionOrNull() is VaultError)
        val reopened = PinVault(app) { device }.unlock("654321")
        assertEquals("passphrase" to "private key", KeyVault.unlock(app, first, host, reopened))
        assertTrue(runCatching { KeyVault.unlock(app, first.copy(id = second.id), host, reopened) }
            .exceptionOrNull() is AEADBadTagException)
        var requests = 0
        val backup = exportBackup(app, Library(keys = listOf(first, second))) { requests++; reopened }
        assertEquals(1, requests)
        assertEquals(listOf("private key", "another key"), backup.keys.map { it.pem })
        assertEquals(listOf(true, false), backup.keys.map { it.needsPassphrase })
    }

    @Test fun retriesPersistAndAnotherDeviceCannotOpenTheVault() = runBlocking {
        val vault = PinVault(app) { device }
        vault.setup(pin)
        val other = PinVault(app) { KeyGenerator.getInstance("AES").generateKey() }
        assertTrue(runCatching { other.unlock(pin) }.exceptionOrNull() is AEADBadTagException)
        repeat(3) {
            assertEquals("Incorrect ChouTerm PIN.", runCatching { vault.unlock("999999") }.exceptionOrNull()?.message)
        }
        val reopened = PinVault(app) { device }
        assertTrue(runCatching { reopened.unlock(pin) }.exceptionOrNull()?.message.orEmpty().startsWith("Try again"))
    }

    @Config(sdk = [35])
    @Test fun restoreWithoutSystemAuthenticationAsksOnceForAllMissingKeys() = runBlocking {
        val manager = app.getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(manager).setCanAuthenticate(false)
        val model = (app as ChouTermApp).model
        val vault = PinVault(app) { device }
        val backup = Backup(emptyList(), listOf(BackupKey("a", "One", "first", true),
            BackupKey("b", "Two", "second", false)))
        var prompts = 0
        model.restore(app, backup) { prompts++; vault.setup(pin) }
        assertEquals(1, prompts)
        val store = Hosts(app)
        val restored = store.load()
        assertTrue(restored.keys.all { it.protection == KeyProtection.Pin })
        assertEquals(listOf(true, false), restored.keys.map { it.askPassphrase })
        val exported = exportBackup(app, restored) { vault.unlock(pin) }
        assertEquals(backup.keys.map { it.id to it.pem }, exported.keys.map { it.id to it.pem })
        store.save(Library())
    }

    @Test fun cancellingImportDoesNotReturnAKey() = runBlocking {
        val failure = VaultError("Cancelled")
        assertSame(failure, runCatching { KeyVault.importKey(app, "Key", "", "private key") { throw failure } }
            .exceptionOrNull())
    }
}
