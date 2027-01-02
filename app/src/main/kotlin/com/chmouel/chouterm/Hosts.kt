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
import java.util.Locale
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
    val projectsDirectory: String = "",
    val projectSort: ProjectSort = ProjectSort.Recent,
    val recentProjects: List<String> = emptyList(),
) {
    fun usedProject(path: String) = copy(recentProjects = (listOf(path) + (recentProjects - path)).take(100))

    val core get() = backend != Backend.SSH
    val rex get() = backend == Backend.Rex
    val canAutoConnect get() = id.isNotBlank() && fingerprint.isNotBlank() && encrypted.isNotEmpty()
    val endpoint get() = "$address:$port"
    val identity get() = JSONArray(listOf(id, address, port, user)).toString().toByteArray()
}

internal val fontSizes = 6..36
internal val scrollbackLines = 1..100_000
internal val lineHeights = 100..200

internal enum class Bell { Off, Flash, Vibrate }

internal val blinkIntervals = 150..2000
internal val characterSpacing = 0..8
internal val sidePadding = 0..48
internal val scrollSpeeds = 25..400

internal data class Appearance(
    val systemFont: Boolean = false,
    val size: Int = 14,
    val light: Boolean = false,
    val cursor: Int = 1,
    val history: Int = 10000,
    val keyboardResize: KeyboardResize = KeyboardResize.Auto,
    val lineHeightPercent: Int = 100,
    val colors: List<Int> = List(18) { -1 },
    val blink: Boolean = false,
    val blinkMs: Int = 500,
    val spacing: Int = 0,
    val padding: Int = 4,
    val scrollPercent: Int = 100,
    val followOutput: Boolean = false,
    val bell: Bell = Bell.Off,
    val copyOnSelect: Boolean = false,
    val confirmAll: Boolean = false,
) {
    val foreground get() = colors[0].takeIf { it >= 0 } ?: if (light) 0x101318 else 0xdfe7ef
    val background get() = colors[1].takeIf { it >= 0 } ?: if (light) 0xdfe7ef else 0x101318

    fun withDisplay(other: Appearance) = copy(systemFont = other.systemFont, size = other.size,
        light = other.light, cursor = other.cursor, lineHeightPercent = other.lineHeightPercent,
        colors = other.colors, blink = other.blink, blinkMs = other.blinkMs,
        spacing = other.spacing, padding = other.padding)
}

private fun JSONObject.display() = Appearance(
    systemFont = optBoolean("systemFont"), size = optInt("size", 14).coerceIn(fontSizes), light = optBoolean("light"),
    cursor = optInt("cursor", 1).coerceIn(0, 2), lineHeightPercent = optInt("lineHeightPercent", 100).coerceIn(lineHeights),
    colors = optJSONArray("colors")?.let { values ->
        List(18) { values.optInt(it, -1).takeIf { rgb -> rgb in 0..0xffffff } ?: -1 }
    } ?: List(18) { -1 },
    blink = optBoolean("blink"), blinkMs = optInt("blinkMs", 500).coerceIn(blinkIntervals),
    spacing = optInt("spacing").coerceIn(characterSpacing), padding = optInt("padding", 4).coerceIn(sidePadding),
)

private fun Appearance.displayJson() = JSONObject()
    .put("systemFont", systemFont).put("size", size).put("light", light).put("cursor", cursor)
    .put("lineHeightPercent", lineHeightPercent).put("colors", JSONArray(colors))
    .put("blink", blink).put("blinkMs", blinkMs).put("spacing", spacing).put("padding", padding)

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
    val hostStyles: Map<String, Appearance> = emptyMap(),
    val agentShortcuts: Map<AgentMark, AgentShortcutConfig> = emptyMap(),
) {
    fun withoutHostKey(endpoint: String) = copy(hosts = hosts.map { host ->
        if (host.endpoint == endpoint) host.copy(fingerprint = "") else host
    })

    fun styleFor(id: String) = hostStyles[id]?.let(appearance::withDisplay) ?: appearance

    fun agentShortcutsFor(agent: AgentMark) = agentShortcuts[agent] ?: agent.defaultShortcuts()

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

private fun parseAgentShortcuts(value: JSONObject?): Map<AgentMark, AgentShortcutConfig> = buildMap {
    for (agent in AgentMark.entries) {
        val saved = value?.optJSONObject(agent.name) ?: continue
        val config = runCatching {
            val commandsJson = saved.getJSONArray("commands")
            require(commandsJson.length() <= 32)
            val commands = List(commandsJson.length()) { index ->
                val row = commandsJson.getJSONObject(index)
                val command = row.getString("command")
                require(validAgentCommand(command) == command)
                AgentShortcutCommand(command, row.optBoolean("sendEnter"))
            }
            require(commands.map { it.command.lowercase(Locale.ROOT) }.distinct().size == commands.size)
            val snippetsValue = saved.opt("snippets")
            val snippetsJson = if (snippetsValue == null || snippetsValue == JSONObject.NULL) JSONArray()
                else saved.getJSONArray("snippets")
            require(snippetsJson.length() <= 32)
            val snippets = List(snippetsJson.length()) { index ->
                val row = snippetsJson.getJSONObject(index)
                val id = row.getString("id")
                require(id.isNotBlank() && id.length <= 128)
                val sendEnter = row.opt("sendEnter")?.takeUnless { it == JSONObject.NULL }?.let { it as Boolean }
                AgentShortcutSnippet(id, sendEnter)
            }
            require(snippets.map { it.id }.distinct().size == snippets.size)
            val keysJson = saved.getJSONArray("keys")
            require(keysJson.length() <= 32)
            val keys = List(keysJson.length()) { index ->
                val row = keysJson.getJSONObject(index)
                val label = row.getString("label")
                require(label.isNotBlank() && label.length <= 64 && label.none(Char::isISOControl))
                val stepsJson = row.getJSONArray("steps")
                require(stepsJson.length() in 1..64)
                val steps = List(stepsJson.length()) { step -> KeyStep.parse(stepsJson.getString(step)).json() }
                AgentShortcutKey(label, steps)
            }
            require(keys.map { it.label.lowercase(Locale.ROOT) }.distinct().size == keys.size)
            AgentShortcutConfig(commands, snippets, keys)
        }.getOrNull() ?: continue
        if (config != agent.defaultShortcuts()) put(agent, config)
    }
}

internal fun validAgentCommand(value: String): String? {
    if (value.any(Char::isISOControl)) return null
    val command = value.trim().let { if (it.startsWith('/')) it else "/$it" }
    return command.takeIf { it.length in 2..80 && it.drop(1).firstOrNull()?.isWhitespace() != true }
}

internal class Hosts(private val context: Context) {
    suspend fun load(): Library {
        val raw = context.settings.data.first()[libraryKey] ?: return Library()
        val data = JSONObject(raw)
        val rows = data.getJSONArray("hosts")
        val hosts = List(rows.length()) {
            val row = rows.getJSONObject(it)
            val recent = row.optJSONArray("recentProjects") ?: JSONArray()
            val collapsed = row.optJSONArray("collapsedWorkspaces") ?: JSONArray()
            Profile(row.getString("name"), row.getString("address"), row.getInt("port"),
                row.getString("user"), row.getInt("color").coerceIn(hostColors.indices), row.getString("encrypted"),
                row.getString("pin"), row.getString("id"), row.optString("keyId"), row.backend(), row.optString("focus"),
                buildSet { for (i in 0 until collapsed.length()) add(collapsed.getString(i)) }, row.optString("avatar"),
                row.optString("rexSocket"), row.optString("projectsDirectory"),
                ProjectSort.entries.find { it.name == row.optString("projectSort") } ?: ProjectSort.Recent,
                List(recent.length()) { recent.getString(it) })
        }
        val keys = data.optJSONArray("keys") ?: JSONArray()
        val snippets = data.optJSONArray("snippets") ?: JSONArray()
        val gestures = data.optJSONObject("gestures")
        val wheel = data.optJSONArray("wheel")
        val keyboard = data.optString("keyboard").takeIf { it.isNotBlank() }?.let {
            KeyboardLayout.parse(it, KeySize.valueOf(data.getString("keySize")), data.getString("prefix"))
                .takeUnless { layout -> layout == KeyboardLayout.defaultWithoutMic }
        } ?: KeyboardLayout.default
        return Library(hosts, data.optString("autoConnect"), data.display().copy(
            history = data.getInt("history").coerceIn(scrollbackLines),
            keyboardResize = KeyboardResize.entries.find { it.name == data.optString("keyboardResize") } ?: KeyboardResize.Auto,
            scrollPercent = data.optInt("scrollPercent", 100).coerceIn(scrollSpeeds),
            followOutput = data.optBoolean("followOutput"),
            bell = Bell.entries.find { it.name == data.optString("bell") } ?: Bell.Off,
            copyOnSelect = data.optBoolean("copyOnSelect"), confirmAll = data.optBoolean("confirmAll"),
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
            List((wheel?.length() ?: defaultWheel.size).coerceIn(6, 12)) { index ->
                parseWheelAction(wheel?.opt(index), defaultWheel[index % defaultWheel.size])
            }.takeUnless { it == previousDefaultWheel } ?: defaultWheel, hosts.mapNotNull { host ->
                data.optJSONObject("hostStyles")?.optJSONObject(host.id)?.let { host.id to it.display() }
            }.toMap(), parseAgentShortcuts(data.optJSONObject("agentShortcuts")))
    }

    suspend fun save(library: Library) {
        val rows = JSONArray()
        for (host in library.hosts) {
            rows.put(JSONObject().put("id", host.id).put("name", host.name).put("address", host.address)
                .put("port", host.port).put("user", host.user).put("color", host.color)
                .put("pin", host.fingerprint).put("encrypted", host.encrypted).put("keyId", host.keyId)
                .put("core", host.core).put("rex", host.rex).put("focus", host.focus).put("avatar", host.avatar)
                .put("rexSocket", host.rexSocket).put("projectsDirectory", host.projectsDirectory)
                .put("projectSort", host.projectSort.name).put("recentProjects", JSONArray(host.recentProjects))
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
            displayJson().put("hosts", rows).put("keys", keys).put("autoConnect", library.autoConnect)
                .put("backgroundMinutes", library.backgroundMinutes)
                .put("gestures", JSONObject(library.gestures.entries.associate { it.key.name to it.value.name }))
                .put("wheel", JSONArray(library.wheel.map(::wheelActionJson)))
                .put("primaryKeyboard", library.primaryKeyboard.name).put("secondaryEnabled", library.secondaryEnabled)
                .put("keyboard", library.keyboard.configJson()).put("keySize", library.keyboard.size.name)
                .put("prefix", library.keyboard.prefix).put("snippets", snippets)
                .put("hostStyles", JSONObject(library.hostStyles.mapValues { it.value.displayJson() }))
                .put("agentShortcuts", JSONObject(library.agentShortcuts.mapKeys { it.key.name }.mapValues { (_, config) ->
                    JSONObject().put("commands", JSONArray(config.commands.map { command ->
                        JSONObject().put("command", command.command).put("sendEnter", command.sendEnter)
                    })).put("snippets", JSONArray(config.snippets.map { snippet ->
                        JSONObject().put("id", snippet.id).put("sendEnter", snippet.sendEnter)
                    })).put("keys", JSONArray(config.keys.map { key ->
                        JSONObject().put("label", key.label).put("steps", JSONArray(key.steps))
                    }))
                }))
                .put("scrollPercent", scrollPercent).put("followOutput", followOutput).put("bell", bell.name)
                .put("copyOnSelect", copyOnSelect).put("confirmAll", confirmAll)
                .put("history", history).put("keyboardResize", keyboardResize.name)
                .toString()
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
