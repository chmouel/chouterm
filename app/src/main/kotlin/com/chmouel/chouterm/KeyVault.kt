package com.chmouel.chouterm

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.KeyStoreException
import android.security.keystore.UserNotAuthenticatedException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class VaultError(message: String, val offerHardwareRetry: Boolean = false) : Exception(message)

internal fun Exception.authenticationRejected(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.any {
        it is UserNotAuthenticatedException ||
            (Build.VERSION.SDK_INT >= 33 && it is KeyStoreException && it.requiresUserAuthentication())
    }

internal object KeyVault {
    private const val STORE = "AndroidKeyStore"
    private const val PREFIX = "chouterm.vault."

    @RequiresApi(30)
    private fun generate(alias: String, strongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            .setInvalidatedByBiometricEnrollment(true)
            .setIsStrongBoxBacked(strongBox)
            .build())
        return generator.generateKey()
    }

    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

    fun delete(id: String) = store().deleteEntry(PREFIX + id)

    suspend fun importKey(context: Context, name: String, passphrase: String, text: String,
        preferStrongBox: Boolean): VaultKey {
        val strongBox = Build.VERSION.SDK_INT >= 30 && preferStrongBox &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        val id = UUID.randomUUID().toString()
        try {
            val cipher = authorize(context, id, "Save SSH key", name, null, strongBox)
            return withContext(Dispatchers.IO) {
                cipher.updateAAD(id.toByteArray())
                val data = JSONArray(listOf(passphrase, text)).toString().toByteArray()
                val sealed = try { cipher.iv + cipher.doFinal(data) } finally { data.fill(0) }
                VaultKey(id, name, Base64.encodeToString(sealed, Base64.NO_WRAP))
            }
        } catch (e: Exception) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { delete(id) } }
            if (e.authenticationRejected()) {
                if (strongBox) throw VaultError(
                    "StrongBox rejected authentication. Retry with the device’s hardware-backed Keystore and scan again.",
                    offerHardwareRetry = true)
                throw VaultError("Keystore rejected authentication. Unlock the phone and try again.")
            }
            throw e
        }
    }

    suspend fun unlock(context: Context, key: VaultKey, host: Profile): Pair<String, String> {
        val bytes = Base64.decode(key.encrypted, Base64.NO_WRAP)
        val cipher = authorize(context, key.id, "Unlock SSH key", "${key.name} · ${host.user}@${host.endpoint}", bytes)
        return withContext(Dispatchers.IO) {
            cipher.updateAAD(key.id.toByteArray())
            val data = cipher.doFinal(bytes, 12, bytes.size - 12)
            try {
                val values = JSONArray(data.decodeToString())
                values.getString(0) to values.getString(1)
            } finally { data.fill(0) }
        }
    }

    private suspend fun authorize(context: Context, id: String, title: String, subtitle: String,
        bytes: ByteArray?, strongBox: Boolean = false): Cipher {
        if (Build.VERSION.SDK_INT < 30) throw VaultError("SSH keys require Android 11 or later.")
        val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG
        if (context.getSystemService(BiometricManager::class.java).canAuthenticate(strong) != BiometricManager.BIOMETRIC_SUCCESS)
            throw VaultError("Check that a strong biometric is enrolled and available.")
        val cipher = withContext(Dispatchers.IO) {
            val alias = PREFIX + id
            val key = if (bytes == null) {
                try {
                    generate(alias, strongBox)
                } catch (_: StrongBoxUnavailableException) { generate(alias, false) }
            } else store().getKey(alias, null) as SecretKey
            val info = SecretKeyFactory.getInstance(key.algorithm, STORE).getKeySpec(key, KeyInfo::class.java) as KeyInfo
            @Suppress("DEPRECATION")
            if (!info.isInsideSecureHardware || !info.isUserAuthenticationRequirementEnforcedBySecureHardware)
                throw VaultError("Hardware-backed biometric protection is unavailable.")
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                if (bytes == null) init(Cipher.ENCRYPT_MODE, key)
                else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            }
        }
        return suspendCancellableCoroutine { result ->
            val cancel = CancellationSignal()
            result.invokeOnCancellation { cancel.cancel() }
            val executor = context.mainExecutor
            BiometricPrompt.Builder(context).setTitle(title).setSubtitle(subtitle)
                .setAllowedAuthenticators(strong)
                .setNegativeButton("Cancel", executor) { _, _ ->
                    result.resumeWithException(VaultError("Key access cancelled."))
                }.build().authenticate(BiometricPrompt.CryptoObject(cipher), cancel, executor,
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
