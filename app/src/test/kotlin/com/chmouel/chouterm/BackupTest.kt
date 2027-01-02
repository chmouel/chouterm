package com.chmouel.chouterm

import java.util.Base64
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BackupTest {
    private val password = "test only café"
    private val id = UUID.randomUUID().toString()
    private val key = BackupKey(id, "Work", "-----BEGIN PRIVATE KEY-----\nfixture\n-----END PRIVATE KEY-----\n", true)
    private val snippet = Snippet(UUID.randomUUID().toString(), "Status", "git status", false)
    private val host = Profile("Test 👨‍💻", "example.org", 2222, "tester", 2, encrypted = "localOnly",
        fingerprint = "pin", keyId = id, backend = Backend.Herdr, focus = "last pane", projectsDirectory = "~/personal")
    private val login = host.copy(name = "Shell", id = UUID.randomUUID().toString(), keyId = "", backend = Backend.SSH)
    private val backup = Backup(listOf(host, login), listOf(key), listOf(snippet))

    @Test fun saveExplainsShortMissingAndMismatchedPasswords() {
        val valid = "abcdefghijkl"
        assertTrue(backupPasswordHint("12345678", "12345678")!!.contains("8 of 12"))
        assertTrue(backupPasswordHint(valid, "")!!.contains("confirm"))
        assertTrue(backupPasswordHint(valid, valid.uppercase())!!.contains("match"))
        assertNull(backupPasswordHint(valid, valid))
        val longest = "a".repeat(1024)
        assertNull(backupPasswordHint(longest, longest))
        assertNotNull(backupPasswordHint(longest + "x", longest + "x"))
    }

    @Test fun roundTripExcludesLocalCredentialsAndTrust() {
        val bytes = backup.encrypt(password)
        assertFalse(bytes.decodeToString().contains(key.pem))
        assertFalse(bytes.contentEquals(backup.encrypt(password)))
        val result = Backup.read(bytes.inputStream(), password)
        assertEquals(listOf(host, login).map { it.copy(encrypted = "", fingerprint = "", focus = "") }, result.hosts)
        assertEquals(key.pem, result.keys.single().pem)
        assertTrue(result.keys.single().needsPassphrase)
        assertEquals(id, result.keys.single().id)
        assertEquals(listOf(snippet), result.snippets)
    }

    @Test fun readsLegacyBackupsWithoutSnippets() {
        val bytes = Base64.getDecoder().decode("Q2hvdVRlcm0xAAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGwo8o4v5IFk0vaqA08gnFoNrZ+bJEIWE8ZJXUlxVWWXrQfXPpgVM")
        val restored = Backup.read(bytes.inputStream(), "legacy backup password")
        assertTrue(restored.snippets.isEmpty())
    }

    @Test fun rexIsDistinctFromHerdrOnTheSameHost() {
        val rex = host.copy(id = UUID.randomUUID().toString(), backend = Backend.Rex)
        val restored = Backup.read(Backup(listOf(rex), listOf(key)).encrypt(password).inputStream(), password)
        assertTrue(restored.missing(Library(hosts = listOf(host))).hosts.single().rex)
    }

    @Test fun refusesWrongPasswordCorruptionAndTruncation() {
        val bytes = backup.encrypt(password)
        for ((input, pass) in listOf(bytes to "wrong password", bytes.copyOf(20) to password,
            bytes.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() } to password)) {
            assertThrows(Exception::class.java) { Backup.read(input.inputStream(), pass) }
        }
        assertThrows(IllegalArgumentException::class.java) { backup.encrypt("short") }
    }

    @Test fun refusesMisleadingLabelsAndHiddenAddressCharacters() {
        for (invalid in listOf(host.copy(name = "broken\nname"), host.copy(user = "a\u202eb"),
            host.copy(name = "a\u2066b"), host.copy(address = "a\u200db"), host.copy(projectsDirectory = "/bad\npath"))) {
            assertThrows(IllegalArgumentException::class.java) {
                Backup(listOf(invalid), listOf(key)).encrypt(password)
            }
        }
    }

    @Test fun refusesInvalidSnippets() {
        for (invalid in listOf(snippet.copy(id = " "), snippet.copy(title = "bad\ntitle"), snippet.copy(command = ""))) {
            assertThrows(IllegalArgumentException::class.java) {
                Backup(emptyList(), emptyList(), listOf(invalid)).encrypt(password)
            }
        }
    }

    @Test fun mergeKeepsEditsAndNeverMatchesKeysByNameAlone() {
        val existing = VaultKey("device", "Work", "sealed", source = id)
        val library = Library(hosts = listOf(login.copy(name = "Edited")), keys = listOf(existing))
        val missing = backup.missing(library)
        assertEquals(listOf(host), missing.hosts)
        assertTrue(missing.keys.isEmpty())
        val conflict = backup.missing(library.copy(keys = listOf(existing.copy(source = "other"))))
        assertTrue(conflict.keys.isEmpty())
        assertTrue(conflict.hosts.isEmpty())
        assertEquals(2, backup.missing(Library()).hosts.size)
    }

    @Test fun mergeKeepsExistingSnippetsAndAddsMissingOnes() {
        val other = Snippet(UUID.randomUUID().toString(), "Deploy", "./deploy", true)
        val edited = snippet.copy(command = "edited locally")
        val missing = Backup(emptyList(), emptyList(), listOf(snippet, other)).missing(Library(snippets = listOf(edited)))
        assertEquals(listOf(other), missing.snippets)
    }
}
