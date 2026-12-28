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
    val core: Boolean = false,
    val focus: String = "",
) {
    val endpoint get() = "$address:$port"
    val identity get() = JSONArray(listOf(id, address, port, user)).toString().toByteArray()
}

internal data class Appearance(
    val systemFont: Boolean = false,
    val size: Int = 14,
    val light: Boolean = false,
    val cursor: Int = 1,
    val history: Int = 10000,
)

internal data class VaultKey(val id: String, val name: String, val encrypted: String)

internal data class Library(
    val hosts: List<Profile> = emptyList(),
    val last: String = "",
    val appearance: Appearance = Appearance(),
    val keys: List<VaultKey> = emptyList(),
) {
    fun withoutKey(key: VaultKey): Library {
        require(hosts.none { it.keyId == key.id })
        return copy(keys = keys - key)
    }
}

private val Context.settings by preferencesDataStore("terminal")
private val libraryKey = stringPreferencesKey("library")

internal class Hosts(private val context: Context) {
    suspend fun load(): Library {
        val raw = context.settings.data.first()[libraryKey] ?: return Library()
        val data = JSONObject(raw)
        val rows = data.getJSONArray("hosts")
        val hosts = List(rows.length()) {
            val row = rows.getJSONObject(it)
            Profile(row.getString("name"), row.getString("address"), row.getInt("port"),
                row.getString("user"), row.getInt("color").coerceIn(hostColors.indices), row.getString("encrypted"),
                row.getString("pin"), row.getString("id"), row.optString("keyId"), row.optBoolean("core"), row.optString("focus"))
        }
        val keys = data.optJSONArray("keys") ?: JSONArray()
        return Library(hosts, data.getString("last"), Appearance(
            data.getBoolean("systemFont"), data.getInt("size").coerceIn(9, 22), data.getBoolean("light"),
            data.getInt("cursor").coerceIn(0, 2), data.getInt("history").coerceIn(1000, 50000),
        ), List(keys.length()) {
            val row = keys.getJSONObject(it)
            VaultKey(row.getString("id"), row.getString("name"), row.getString("encrypted"))
        })
    }

    suspend fun save(library: Library) {
        val rows = JSONArray()
        for (host in library.hosts) {
            rows.put(JSONObject().put("id", host.id).put("name", host.name).put("address", host.address)
                .put("port", host.port).put("user", host.user).put("color", host.color)
                .put("pin", host.fingerprint).put("encrypted", host.encrypted).put("keyId", host.keyId)
                .put("core", host.core).put("focus", host.focus))
        }
        val keys = JSONArray()
        for (key in library.keys) {
            keys.put(JSONObject().put("id", key.id).put("name", key.name).put("encrypted", key.encrypted))
        }
        val value = with(library.appearance) {
            JSONObject().put("hosts", rows).put("keys", keys).put("last", library.last)
                .put("systemFont", systemFont).put("size", size).put("light", light)
                .put("cursor", cursor).put("history", history).toString()
        }
        context.settings.edit { it[libraryKey] = value }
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
