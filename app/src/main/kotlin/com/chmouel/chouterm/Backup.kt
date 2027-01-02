package com.chmouel.chouterm

import java.io.InputStream
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

internal class BackupKey(val id: String, val name: String, val pem: String, val needsPassphrase: Boolean)

internal class Backup(
    val hosts: List<Profile>,
    val keys: List<BackupKey>,
    val snippets: List<Snippet> = emptyList(),
) {
    fun missing(library: Library): Backup {
        val known = library.keys.map { it.source }.toSet()
        val add = keys.filter { key -> key.id !in known && library.keys.none { it.name.equals(key.name, true) } }
        val available = known + add.map { it.id }
        val connections = hosts.filter { host ->
            (host.keyId.isEmpty() || host.keyId in available) && library.hosts.none {
                it.id == host.id || (it.endpoint == host.endpoint && it.user == host.user &&
                    it.backend == host.backend && it.name == host.name && it.rexSocket == host.rexSocket)
            }
        }
        val savedSnippets = snippets.filter { snippet -> library.snippets.none { it.id == snippet.id } }
        return Backup(connections, add, savedSnippets)
    }

    fun encrypt(password: String): ByteArray {
        require(hosts.all { validLabel(it.name) && validLabel(it.user) && validAddress(it.address) &&
            validProjectsDirectory(it.projectsDirectory) &&
            it.rexSocket.none(Char::isISOControl) && (it.rexSocket.isEmpty() || it.rexSocket.startsWith('/')) } &&
            keys.all { validLabel(it.name) })
        require(snippets.all(::validSnippet) && snippets.map { it.id }.distinct().size == snippets.size)
        val rows = JSONArray(hosts.map {
            JSONObject().put("id", it.id).put("name", it.name).put("address", it.address)
                .put("user", it.user).put("port", it.port).put("core", it.core).put("rex", it.rex)
                .put("color", it.color).put("key", it.keyId).put("avatar", it.avatar)
                .put("rexSocket", it.rexSocket).put("projectsDirectory", it.projectsDirectory)
        })
        val entries = JSONArray(keys.map {
            JSONObject().put("id", it.id).put("name", it.name).put("pem", it.pem)
                .put("protected", it.needsPassphrase)
        })
        val savedSnippets = JSONArray(snippets.map {
            JSONObject().put("id", it.id).put("title", it.title).put("command", it.command)
                .put("sendEnter", it.sendEnter)
        })
        val bytes = JSONObject().put("hosts", rows).put("keys", entries).put("snippets", savedSnippets)
            .toString().toByteArray()
        try {
            require(bytes.size <= LIMIT - 64)
            val random = SecureRandom()
            val salt = ByteArray(16).also(random::nextBytes)
            val iv = ByteArray(12).also(random::nextBytes)
            return header + salt + iv + cipher(Cipher.ENCRYPT_MODE, password, salt, iv).doFinal(bytes)
        } finally { bytes.fill(0) }
    }

    companion object {
        private fun validLabel(value: String) = value.isNotBlank() && value.none {
            it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069
        }

        private fun validSnippet(snippet: Snippet) = validLabel(snippet.id) && validLabel(snippet.title) &&
            snippet.command.isNotEmpty()

        private fun validAddress(value: String) = validLabel(value) && value.none {
            it.isWhitespace() || it.category == CharCategory.FORMAT || it in "/@"
        }

        val passwordLength = 12..1024
        private const val LIMIT = 8 * 1024 * 1024
        private val header = "ChouTerm1".toByteArray()

        private fun cipher(mode: Int, password: String, salt: ByteArray, iv: ByteArray): Cipher {
            require(password.length in passwordLength)
            val chars = password.toCharArray()
            val spec = PBEKeySpec(chars, salt, 600_000, 256)
            chars.fill(0.toChar())
            val raw = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
                finally { spec.clearPassword() }
            val key = try { SecretKeySpec(raw, "AES") } finally { raw.fill(0) }
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, key, GCMParameterSpec(128, iv))
                updateAAD(header)
            }
        }

        fun read(input: InputStream, password: String): Backup {
            val stream = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                require(n > 0 && stream.size() + n <= LIMIT)
                stream.write(buf, 0, n)
            }
            val bytes = stream.toByteArray()
            val start = header.size
            require(bytes.size >= start + 44 && bytes.copyOfRange(0, start).contentEquals(header))
            val salt = bytes.copyOfRange(start, start + 16)
            val iv = bytes.copyOfRange(start + 16, start + 28)
            val raw = cipher(Cipher.DECRYPT_MODE, password, salt, iv)
                .doFinal(bytes, start + 28, bytes.size - start - 28)
            val data = try { JSONObject(raw.decodeToString()) } finally { raw.fill(0) }
            fun JSONObject.label(field: String) = getString(field).also { value ->
                require(validLabel(value))
            }
            fun JSONObject.id() = UUID.fromString(getString("id")).toString()
            val entries = data.getJSONArray("keys")
            val keys = List(entries.length()) {
                with(entries.getJSONObject(it)) {
                    BackupKey(id(), label("name"), requireNotNull(normalizePrivateKey(getString("pem"))), getBoolean("protected"))
                }
            }
            val ids = keys.map { it.id }.toSet()
            require(ids.size == keys.size && keys.distinctBy { it.name.lowercase() }.size == keys.size)
            val snippetsValue = data.opt("snippets")
            val savedSnippets = if (snippetsValue == null || snippetsValue == JSONObject.NULL) JSONArray()
                else data.getJSONArray("snippets")
            val snippets = List(savedSnippets.length()) {
                with(savedSnippets.getJSONObject(it)) {
                    Snippet(getString("id"), getString("title"), getString("command"), getBoolean("sendEnter"))
                }
            }
            require(snippets.all(::validSnippet) && snippets.map { it.id }.distinct().size == snippets.size)
            val rows = data.getJSONArray("hosts")
            val hosts = List(rows.length()) {
                with(rows.getJSONObject(it)) {
                    val address = label("address")
                    require(validAddress(address))
                    val projectsDirectory = optString("projectsDirectory")
                    require(validProjectsDirectory(projectsDirectory))
                    val rexSocket = optString("rexSocket")
                    require(rexSocket.none(Char::isISOControl) &&
                        (rexSocket.isEmpty() || rexSocket.startsWith('/')))
                    val host = Profile(label("name"), address, getInt("port"), label("user"), getInt("color"),
                        id = id(), keyId = getString("key"), backend = backend(),
                        avatar = optString("avatar").takeIf { avatarBitmap(it) != null }.orEmpty(),
                        rexSocket = rexSocket, projectsDirectory = projectsDirectory)
                    require(host.port in 1..65535 && host.color in hostColors.indices)
                    require(host.keyId.isEmpty() || host.keyId in ids)
                    host
                }
            }
            require(hosts.distinctBy { it.id }.size == hosts.size)
            return Backup(hosts, keys, snippets)
        }
    }
}

internal suspend fun exportBackup(context: android.content.Context, library: Library,
    requestPin: suspend () -> SecretKey): Backup {
    val pinKey = if (library.usesPin) requestPin() else null
    val keys = library.keys.associate { it.id to KeyVault.export(context, it, pinKey) }
    return Backup(library.hosts.map { host ->
        val source = if (host.keyId.isEmpty()) "" else keys.getValue(host.keyId).id
        host.copy(keyId = source, encrypted = "", fingerprint = "", focus = "")
    }, keys.values.toList(), library.snippets)
}
