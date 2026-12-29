package com.chmouel.chouterm

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private val inUse = booleanPreferencesKey("pinInUse")
private val envelope = stringPreferencesKey("pinEnvelope")
private val failures = intPreferencesKey("pinFailures")
private val retryAt = longPreferencesKey("pinRetryAt")

// Retire the master key in the same transaction that removes the last PIN-protected key.
internal fun MutablePreferences.updatePinUsage(used: Boolean) {
    if (used) this[inUse] = true
    else if (this[inUse] == true) {
        remove(inUse)
        remove(envelope)
        remove(failures)
        remove(retryAt)
    }
}

internal fun validPin(pin: String) = pin.length in 6..12 && pin.all { it in '0'..'9' }

internal class PinVault(private val context: Context, private val deviceKey: () -> SecretKey = KeyVault::pinKey) {
    private fun derive(pin: String, salt: ByteArray): SecretKey {
        val chars = pin.toCharArray()
        val spec = PBEKeySpec(chars, salt, 600_000, 256)
        chars.fill('0')
        val bytes = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        return try { SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
    }

    private fun seal(key: SecretKey, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(data)
    }

    private fun open(key: SecretKey, data: ByteArray, offset: Int = 0): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, offset, 12))
        return cipher.doFinal(data, offset + 12, data.size - offset - 12)
    }

    // Keep the salt and PIN-wrapped master key inside the device-bound envelope.
    private fun wrap(pin: String, master: ByteArray): String {
        require(validPin(pin))
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val inner = salt + seal(derive(pin, salt), master)
        return Base64.getEncoder().encodeToString(seal(deviceKey(), inner))
    }

    suspend fun setup(pin: String): SecretKey = withContext(Dispatchers.IO) {
        val master = ByteArray(32).also(SecureRandom()::nextBytes)
        try {
            val wrapped = wrap(pin, master)
            context.settings.edit {
                if (it[inUse] == true) throw VaultError("SSH keys already use a ChouTerm PIN.")
                it.remove(failures)
                it.remove(retryAt)
                it[envelope] = wrapped
            }
            SecretKeySpec(master, "AES")
        } finally { master.fill(0) }
    }

    suspend fun unlock(pin: String, replacement: String? = null): SecretKey = withContext(Dispatchers.IO) {
        require(validPin(pin))
        var key: SecretKey? = null
        // Serialize attempts and persist failures before reporting an incorrect PIN.
        context.settings.edit { prefs ->
            val remaining = (prefs[retryAt] ?: 0L) - System.currentTimeMillis()
            if (remaining > 0) throw VaultError("Try again in ${(remaining + 999) / 1000} seconds.")
            val wrapped = prefs[envelope] ?: throw VaultError("PIN data missing. Restore your SSH keys from backup.")
            val inner = open(deviceKey(), Base64.getDecoder().decode(wrapped))
            val master = try {
                open(derive(pin, inner.copyOf(16)), inner, 16)
            } catch (_: AEADBadTagException) {
                val count = ((prefs[failures] ?: 0) + 1).coerceAtMost(12)
                prefs[failures] = count
                if (count >= 3) prefs[retryAt] = System.currentTimeMillis() + (1000L shl (count - 3))
                return@edit
            }
            try {
                if (replacement != null) prefs[envelope] = wrap(replacement, master)
                prefs.remove(failures)
                prefs.remove(retryAt)
                key = SecretKeySpec(master, "AES")
            } finally { master.fill(0) }
        }
        key ?: throw VaultError("Incorrect ChouTerm PIN.")
    }
}
