package com.chmouel.chouterm

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun JSONObject.backend() = when {
    optBoolean("rex") -> Backend.Rex
    optBoolean("core") -> Backend.Herdr
    else -> Backend.SSH
}

internal enum class Backend(val label: String) {
    SSH("SSH"), Herdr("Herdr Core"), Rex("Rex")
}

internal data class Profile(
    val name: String,
    val address: String,
    val port: Int,
    val user: String,
    val color: Int,
    val encrypted: String = "",
    val fingerprint: String = "",
    val id: String = UUID.randomUUID().toString(),
    val keyId: String = "",
    val backend: Backend = Backend.SSH,
    val focus: String = "",
    val collapsedWorkspaces: Set<String> = emptySet(),
    val avatar: String = "",
    val rexSocket: String = "",
) {
    val core get() = backend != Backend.SSH
    val rex get() = backend == Backend.Rex
    val canAutoConnect get() = id.isNotBlank() && fingerprint.isNotBlank() && encrypted.isNotEmpty()
    val endpoint get() = "$address:$port"
    val identity get() = JSONArray(listOf(id, address, port, user)).toString().toByteArray()
}

internal val fontSizes = 6..36
internal val scrollbackLines = 1..100_000
internal val lineHeights = 100..200

internal data class Appearance(
    val systemFont: Boolean = false,
    val size: Int = 14,
    val light: Boolean = false,
    val cursor: Int = 1,
    val history: Int = 10000,
    val keyboardResize: KeyboardResize = KeyboardResize.Auto,
    val lineHeightPercent: Int = 100,
)

internal enum class KeyProtection(val label: String) {
    Biometric("Biometrics"), Device("Device lock"), Pin("ChouTerm PIN")
}

internal data class VaultKey(
    val id: String, val name: String, val encrypted: String,
    val source: String = id, val askPassphrase: Boolean = false,
    val protection: KeyProtection = KeyProtection.Biometric,
)

internal enum class KeyboardBar(val label: String) {
    Custom("Custom"), Herdr("Compact");

    val other get() = if (this == Custom) Herdr else Custom
}

internal data class Library(
    val hosts: List<Profile> = emptyList(),
    val autoConnect: String = "",
    val appearance: Appearance = Appearance(),
    val keys: List<VaultKey> = emptyList(),
    val keyboard: KeyboardLayout = KeyboardLayout.default,
    val snippets: List<Snippet> = emptyList(),
    val primaryKeyboard: KeyboardBar = KeyboardBar.Custom,
    val secondaryEnabled: Boolean = true,
    val backgroundMinutes: Int = BackgroundSessions.DEFAULT_MINUTES,
    val gestures: Map<TerminalGesture, GestureAction> = defaultGestures,
    val wheel: List<WheelAction> = defaultWheel,
) {
    val usesPin get() = keys.any { it.protection == KeyProtection.Pin }
    val startupHost get() = hosts.firstOrNull { it.id == autoConnect && it.canAutoConnect }

    fun withoutKey(key: VaultKey): Library {
        require(hosts.none { it.keyId == key.id })
        return copy(keys = keys - key)
    }

    fun toggleWorkspace(hostId: String, spaceId: String) = copy(hosts = hosts.map { host ->
        if (host.id != hostId) return@map host
        val collapsed = host.collapsedWorkspaces
        host.copy(collapsedWorkspaces = if (spaceId in collapsed) collapsed - spaceId else collapsed + spaceId)
    })
}

internal val Context.settings by preferencesDataStore("terminal")
private val libraryKey = stringPreferencesKey("library")

internal class Hosts(private val context: Context) {
    suspend fun load(): Library {
        val raw = context.settings.data.first()[libraryKey] ?: return Library()
        val data = JSONObject(raw)
        val rows = data.getJSONArray("hosts")
        val hosts = List(rows.length()) {
            val row = rows.getJSONObject(it)
            val collapsed = row.optJSONArray("collapsedWorkspaces") ?: JSONArray()
            Profile(row.getString("name"), row.getString("address"), row.getInt("port"),
                row.getString("user"), row.getInt("color").coerceIn(hostColors.indices), row.getString("encrypted"),
                row.getString("pin"), row.getString("id"), row.optString("keyId"), row.backend(), row.optString("focus"),
                buildSet { for (i in 0 until collapsed.length()) add(collapsed.getString(i)) }, row.optString("avatar"),
                row.optString("rexSocket"))
        }
        val keys = data.optJSONArray("keys") ?: JSONArray()
        val snippets = data.optJSONArray("snippets") ?: JSONArray()
        val gestures = data.optJSONObject("gestures")
        val wheel = data.optJSONArray("wheel")
        val keyboard = data.optString("keyboard").takeIf { it.isNotBlank() }?.let {
            KeyboardLayout.parse(it, KeySize.valueOf(data.getString("keySize")), data.getString("prefix"))
                .takeUnless { layout -> layout == KeyboardLayout.defaultWithoutMic }
        } ?: KeyboardLayout.default
        return Library(hosts, data.optString("autoConnect"), Appearance(
            data.getBoolean("systemFont"), data.getInt("size").coerceIn(fontSizes), data.getBoolean("light"),
            data.getInt("cursor").coerceIn(0, 2), data.getInt("history").coerceIn(scrollbackLines),
            KeyboardResize.entries.find { it.name == data.optString("keyboardResize") } ?: KeyboardResize.Auto,
            data.optInt("lineHeightPercent", 100).coerceIn(lineHeights),
        ), List(keys.length()) {
            val row = keys.getJSONObject(it)
            val id = row.getString("id")
            VaultKey(id, row.getString("name"), row.getString("encrypted"),
                row.optString("source", id), row.optBoolean("askPassphrase"),
                KeyProtection.valueOf(row.optString("protection", KeyProtection.Biometric.name)))
        }, keyboard, List(snippets.length()) {
            val row = snippets.getJSONObject(it)
            Snippet(row.getString("id"), row.getString("title"), row.getString("command"), row.getBoolean("sendEnter"))
        }, KeyboardBar.entries.find { it.name == data.optString("primaryKeyboard") } ?: KeyboardBar.Custom,
            data.optBoolean("secondaryEnabled", true),
            data.optInt("backgroundMinutes", BackgroundSessions.DEFAULT_MINUTES)
                .takeIf { it >= BackgroundSessions.UNLIMITED } ?: BackgroundSessions.DEFAULT_MINUTES,
            TerminalGesture.entries.associateWith { gesture ->
                val action = gestures?.optString(gesture.name)
                gesture.actions.find { it.name == action } ?: gesture.default
            },
            List((wheel?.length() ?: 6).coerceIn(6, 12)) { index ->
                parseWheelAction(wheel?.opt(index), defaultWheel[index % defaultWheel.size])
            })
    }

    suspend fun save(library: Library) {
        val rows = JSONArray()
        for (host in library.hosts) {
            rows.put(JSONObject().put("id", host.id).put("name", host.name).put("address", host.address)
                .put("port", host.port).put("user", host.user).put("color", host.color)
                .put("pin", host.fingerprint).put("encrypted", host.encrypted).put("keyId", host.keyId)
                .put("core", host.core).put("rex", host.rex).put("focus", host.focus).put("avatar", host.avatar)
                .put("rexSocket", host.rexSocket)
                .put("collapsedWorkspaces", JSONArray(host.collapsedWorkspaces)))
        }
        val keys = JSONArray()
        for (key in library.keys) {
            keys.put(JSONObject().put("id", key.id).put("name", key.name).put("encrypted", key.encrypted)
                .put("source", key.source).put("askPassphrase", key.askPassphrase).put("protection", key.protection.name))
        }
        val snippets = JSONArray(library.snippets.map {
            JSONObject().put("id", it.id).put("title", it.title).put("command", it.command).put("sendEnter", it.sendEnter)
        })
        val value = with(library.appearance) {
            JSONObject().put("hosts", rows).put("keys", keys).put("autoConnect", library.autoConnect)
                .put("backgroundMinutes", library.backgroundMinutes)
                .put("gestures", JSONObject(library.gestures.entries.associate { it.key.name to it.value.name }))
                .put("wheel", JSONArray(library.wheel.map(::wheelActionJson)))
                .put("primaryKeyboard", library.primaryKeyboard.name).put("secondaryEnabled", library.secondaryEnabled)
                .put("keyboard", library.keyboard.configJson()).put("keySize", library.keyboard.size.name)
                .put("prefix", library.keyboard.prefix).put("snippets", snippets)
                .put("systemFont", systemFont).put("size", size).put("light", light)
                .put("cursor", cursor).put("history", history).put("keyboardResize", keyboardResize.name)
                .put("lineHeightPercent", lineHeightPercent).toString()
        }
        context.settings.edit {
            it[libraryKey] = value
            it.updatePinUsage(library.usesPin)
        }
    }
}

internal object Credentials {
    private const val ALIAS = "chouterm.ssh"
    private const val STORE = "AndroidKeyStore"

    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    fun seal(host: Profile, password: String): Profile {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(host.identity)
        require(password.isEmpty() == host.keyId.isNotEmpty())
        val data = JSONArray(listOf(password, "", host.keyId)).toString().toByteArray()
        val sealed = cipher.iv + cipher.doFinal(data)
        return host.copy(encrypted = Base64.encodeToString(sealed, Base64.NO_WRAP))
    }

    fun open(host: Profile): String {
        val bytes = Base64.decode(host.encrypted, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(host.identity)
        val values = JSONArray(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
        return readPassword(host, values)
    }

    fun readPassword(host: Profile, values: JSONArray): String {
        if (values.getString(1).isNotEmpty()) throw ReimportRequired()
        require(values.optString(2) == host.keyId)
        return values.getString(0)
    }
}

internal class ReimportRequired : Exception()
