package com.chmouel.chouterm

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.KeyStoreException
import android.security.keystore.UserNotAuthenticatedException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class VaultError(message: String) : Exception(message)

internal fun Exception.authenticationRejected(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.any {
        it is UserNotAuthenticatedException ||
            (Build.VERSION.SDK_INT >= 33 && it is KeyStoreException && it.requiresUserAuthentication())
    }

internal fun selectProtection(available: (KeyProtection) -> Boolean): KeyProtection = when {
    available(KeyProtection.Biometric) -> KeyProtection.Biometric
    available(KeyProtection.Device) -> KeyProtection.Device
    else -> KeyProtection.Pin
}

internal object KeyVault {
    private const val STORE = "AndroidKeyStore"
    private const val PREFIX = "chouterm.vault."
    private const val PIN_ALIAS = "chouterm.pin"

    @Synchronized
    fun pinKey(): SecretKey = store().getKey(PIN_ALIAS, null) as? SecretKey
        ?: generate(PIN_ALIAS, KeyProtection.Pin)

    private fun generate(alias: String, protection: KeyProtection): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        if (protection != KeyProtection.Pin) {
            if (Build.VERSION.SDK_INT < 30) throw VaultError("This key requires Android 11 or later.")
            val biometric = protection == KeyProtection.Biometric
            spec.setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, if (biometric) KeyProperties.AUTH_BIOMETRIC_STRONG
                    else KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setInvalidatedByBiometricEnrollment(biometric)
        }
        generator.init(spec.build())
        return generator.generateKey()
    }

    private fun hardwareProtected(key: SecretKey): Boolean {
        val info = SecretKeyFactory.getInstance(key.algorithm, STORE).getKeySpec(key, KeyInfo::class.java) as KeyInfo
        @Suppress("DEPRECATION")
        return info.isInsideSecureHardware && info.isUserAuthenticationRequirementEnforcedBySecureHardware
    }

    private suspend fun newProtection(context: Context, id: String): KeyProtection = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 30) return@withContext KeyProtection.Pin
        val manager = context.getSystemService(BiometricManager::class.java)
        selectProtection { mode ->
            if (manager.canAuthenticate(authenticator(mode)) != BiometricManager.BIOMETRIC_SUCCESS)
                return@selectProtection false
            val key = try {
                generate(PREFIX + id, mode)
            } catch (_: InvalidAlgorithmParameterException) {
                return@selectProtection false
            }
            if (mode == KeyProtection.Device || hardwareProtected(key)) true
            else {
                delete(id)
                false
            }
        }
    }

    @RequiresApi(30)
    private fun authenticator(mode: KeyProtection) = when (mode) {
        KeyProtection.Biometric -> BiometricManager.Authenticators.BIOMETRIC_STRONG
        KeyProtection.Device -> BiometricManager.Authenticators.DEVICE_CREDENTIAL
        KeyProtection.Pin -> error("ChouTerm PIN does not use a system prompt")
    }

    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

    fun delete(id: String) = store().deleteEntry(PREFIX + id)

    suspend fun importKey(context: Context, name: String, passphrase: String, text: String,
        requestPin: suspend () -> SecretKey): VaultKey {
        val id = UUID.randomUUID().toString()
        try {
            val mode = newProtection(context, id)
            val pinKey = if (mode == KeyProtection.Pin) requestPin() else null
            val cipher = authorize(context, id, mode, "Save SSH key", name, null, pinKey)
            return VaultKey(id, name, sealPayload(cipher, id, passphrase, text), protection = mode)
        } catch (e: Exception) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { delete(id) } }
            if (e.authenticationRejected()) {
                throw VaultError("Keystore rejected authentication. Unlock the phone and try again.")
            }
            throw e
        }
    }

    suspend fun savePassphrase(context: Context, key: VaultKey, passphrase: String, pem: String,
        pinKey: SecretKey?, verify: (String, String) -> Boolean = SshNative::checkKey): VaultKey {
        if (!withContext(Dispatchers.Default) { verify(pem, passphrase) }) {
            throw VaultError("Incorrect passphrase for this SSH key.")
        }
        try {
            val cipher = authorize(context, key.id, key.protection, "Save passphrase", key.name, null, pinKey)
            return key.copy(encrypted = sealPayload(cipher, key.id, passphrase, pem), askPassphrase = false)
        } catch (e: Exception) {
            if (e.authenticationRejected()) {
                throw VaultError("Keystore rejected authentication. Unlock the phone and try again.")
            }
            throw e
        }
    }

    suspend fun updatePassphrase(context: Context, key: VaultKey, passphrase: String,
        requestPin: suspend () -> SecretKey, verify: (String, String) -> Boolean = SshNative::checkKey): VaultKey {
        val pinKey = if (key.protection == KeyProtection.Pin) requestPin() else null
        val (_, pem) = try {
            read(context, key, "Update passphrase", key.name, pinKey)
        } catch (e: Exception) {
            if (e.authenticationRejected()) {
                throw VaultError("Keystore rejected authentication. Unlock the phone and try again.")
            }
            throw e
        }
        return savePassphrase(context, key, passphrase, pem, pinKey, verify)
    }

    private suspend fun sealPayload(cipher: Cipher, id: String, passphrase: String, text: String): String =
        withContext(Dispatchers.IO) {
            cipher.updateAAD(id.toByteArray())
            val data = JSONArray(listOf(passphrase, text)).toString().toByteArray()
            val sealed = try { cipher.iv + cipher.doFinal(data) } finally { data.fill(0) }
            Base64.getEncoder().encodeToString(sealed)
        }

    suspend fun unlock(context: Context, key: VaultKey, host: Profile, pinKey: SecretKey?): Pair<String, String> =
        read(context, key, "Unlock SSH key", "${key.name} · ${host.user}@${host.endpoint}", pinKey)

    suspend fun export(context: Context, key: VaultKey, pinKey: SecretKey?): BackupKey {
        val (password, pem) = read(context, key, "Back up SSH key", key.name, pinKey)
        return BackupKey(key.source, key.name, pem, key.askPassphrase || password.isNotEmpty())
    }

    private suspend fun read(context: Context, key: VaultKey, title: String, subtitle: String,
        pinKey: SecretKey?): Pair<String, String> {
        val bytes = Base64.getDecoder().decode(key.encrypted)
        val cipher = authorize(context, key.id, key.protection, title, subtitle, bytes, pinKey)
        return withContext(Dispatchers.IO) {
            cipher.updateAAD(key.id.toByteArray())
            val data = cipher.doFinal(bytes, 12, bytes.size - 12)
            try {
                val values = JSONArray(data.decodeToString())
                values.getString(0) to values.getString(1)
            } finally { data.fill(0) }
        }
    }

    private suspend fun authorize(context: Context, id: String, mode: KeyProtection, title: String,
        subtitle: String, bytes: ByteArray?, pinKey: SecretKey?): Cipher {
        val cipher = withContext(Dispatchers.IO) {
            val key = if (mode == KeyProtection.Pin) requireNotNull(pinKey)
                else store().getKey(PREFIX + id, null) as SecretKey
            if (mode == KeyProtection.Biometric && !hardwareProtected(key))
                throw VaultError("Hardware-backed biometric protection is unavailable.")
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                if (bytes == null) init(Cipher.ENCRYPT_MODE, key)
                else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            }
        }
        if (mode == KeyProtection.Pin) return cipher
        if (Build.VERSION.SDK_INT < 30) throw VaultError("This key requires Android 11 or later.")
        return prompt(context, mode, title, subtitle, cipher)
    }

    @RequiresApi(30)
    private suspend fun prompt(context: Context, mode: KeyProtection, title: String, subtitle: String,
        cipher: Cipher): Cipher {
        return suspendCancellableCoroutine { result ->
            val cancel = CancellationSignal()
            result.invokeOnCancellation { cancel.cancel() }
            val executor = context.mainExecutor
            val builder = BiometricPrompt.Builder(context).setTitle(title).setSubtitle(subtitle)
                .setAllowedAuthenticators(authenticator(mode))
            if (mode == KeyProtection.Biometric) builder.setNegativeButton("Cancel", executor) { _, _ ->
                result.resumeWithException(VaultError("Key access cancelled."))
            }
            builder.build().authenticate(BiometricPrompt.CryptoObject(cipher), cancel, executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                        if (auth.cryptoObject?.cipher === cipher) result.resume(cipher)
                        else result.resumeWithException(VaultError("Key authorization failed."))
                    }

                    override fun onAuthenticationError(code: Int, message: CharSequence) {
                        result.resumeWithException(VaultError(message.toString()))
                    }
                })
        }
    }
}

internal fun normalizePrivateKey(text: String): String? {
    if (text.length > 65536) return null
    val pem = text.trim().replace("\r\n", "\n")
    val header = pem.substringBefore('\n')
    if (!header.startsWith("-----BEGIN ") || !header.endsWith("PRIVATE KEY-----")) return null
    if (pem.substringAfterLast('\n') != header.replaceFirst("BEGIN", "END")) return null
    if (pem.substringAfter('\n').substringBeforeLast('\n', "").isBlank()) return null
    return pem + "\n"
}
