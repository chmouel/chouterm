package com.chmouel.chouterm

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HostsTest {
    private val host = Profile("Test", "localhost", 2222, "tester", 2, "sealed fixture", "test pin")

    @Test fun forgettingHostKeyClearsEveryProfileAtThatEndpointOnly() {
        val matching = host.copy(id = "other", name = "Production", fingerprint = "same pin")
        val unrelated = host.copy(id = "different", address = "other.example", name = "Other")
        val updated = Library(hosts = listOf(host, matching, unrelated)).withoutHostKey(host.endpoint)

        assertEquals(listOf("", "", "test pin"), updated.hosts.map { it.fingerprint })
        assertEquals(listOf(host, matching).map { it.copy(fingerprint = "") },
            updated.hosts.take(2))
        assertEquals(unrelated, updated.hosts.last())
    }

    @Test fun changingTheLoginOrEndpointInvalidatesCredentialBinding() {
        assertArrayEquals(host.identity, host.copy(name = "Renamed", color = 3).identity)
        for (different in listOf(host.copy(id = "new"), host.copy(address = "other"),
                host.copy(port = 22), host.copy(user = "different"))) {
            assertFalse(host.identity.contentEquals(different.identity))
        }
    }

    @Test fun biometricRejectionIsDistinctFromCancellationAndOtherFailures() {
        val failure = android.security.keystore.UserNotAuthenticatedException()
        assertTrue(java.security.ProviderException(failure).authenticationRejected())
        assertFalse(VaultError("Cancelled").authenticationRejected())
        assertFalse(java.security.ProviderException("Other failure").authenticationRejected())
    }

    @Test fun pastedKeysPreserveLineBreaksAndRejectIncompleteInput() {
        val header = "-----BEGIN OPENSSH PRIVATE KEY-----"
        val footer = header.replace("BEGIN", "END")
        assertEquals("$header\nsample\n$footer\n",
            normalizePrivateKey("  $header\r\nsample\r\n$footer  "))
        assertNull(normalizePrivateKey("unrelated"))
        assertNull(normalizePrivateKey("$header\nsample"))
        assertNull(normalizePrivateKey("$header\n$footer"))
        assertNull(normalizePrivateKey("$header\nsample\n" + footer.replace("OPENSSH", "RSA")))
        assertNull(normalizePrivateKey("$header\n" + "x".repeat(65536) + "\n$footer"))
    }

    @Test fun hostBindingsCannotSubstituteKeysOrUseInlineKeys() {
        val keyed = host.copy(keyId = "work")
        val binding = JSONArray(listOf("", "", "work"))
        assertEquals("", Credentials.readPassword(keyed, binding))
        assertThrows(IllegalArgumentException::class.java) {
            Credentials.readPassword(keyed.copy(keyId = "other"), binding)
        }
        assertThrows(ReimportRequired::class.java) {
            Credentials.readPassword(host, JSONArray(listOf("", "inline")))
        }
        assertEquals("sample", Credentials.readPassword(host, JSONArray(listOf("sample", ""))))
    }

    @Test fun sharedKeysRemainUntilLastReferenceIsRemoved() = runBlocking {
        val key = VaultKey("work", "Work", "sealed")
        val first = host.copy(keyId = key.id)
        val second = first.copy(id = "other")
        val library = Library(hosts = listOf(first, second), keys = listOf(key))
        val store = Hosts(RuntimeEnvironment.getApplication())
        store.save(library)
        assertEquals(library, store.load())
        assertThrows(IllegalArgumentException::class.java) {
            library.copy(hosts = listOf(second)).withoutKey(key)
        }
        assertEquals(Library(), library.copy(hosts = emptyList()).withoutKey(key))
        store.save(Library())
    }

    @Test fun paneSelectionUsesStableIdsEvenWithDuplicateTitles() {
        val packet = """{"idle":[],"canCreateWorkspace":true,"channel":17,"focus":{"space":"w","tab":"a","pane":"y","terminal":"t2","created":2},
            "layout":{"space":"w","version":9,"spaces":[{"id":"w","title":"Work","shared":true,"tabs":[
              {"id":"a","title":"tests","panes":[
                {"id":"x","title":"sh","terminal":"t1","created":1,"status":"unknown"},{"id":"y","title":"sh","terminal":"t2","created":2,"status":"unknown"}
              ]}]}]}}"""
        val layout = CoreLayout.decode(byteArrayOf(0) + packet.toByteArray())
        val tab = layout.tabs.single()
        assertEquals(layout.focus, layout.target(tab, tab.panes.last()))
        assertNotEquals(layout.focus, layout.target(tab, tab.panes.first()))
    }

    @Test fun sortAndRecentCheckoutsAreRememberedPerHost() = runBlocking {
        val first = host.copy(backend = Backend.Herdr, projectSort = ProjectSort.Git)
            .usedProject("/src/b").usedProject("/src/a").usedProject("/src/b")
        val store = Hosts(RuntimeEnvironment.getApplication())
        store.save(Library(hosts = listOf(first, host.copy(id = "other"))))
        val saved = store.load().hosts
        assertEquals(listOf("/src/b", "/src/a"), saved.first().recentProjects)
        assertEquals(ProjectSort.Git, saved.first().projectSort)
        assertTrue(saved.last().recentProjects.isEmpty())
        assertEquals(ProjectSort.Recent, saved.last().projectSort)
        store.save(Library())
    }

    @Test fun workspaceExpansionIsRememberedPerHost() = runBlocking {
        val first = host.copy(backend = Backend.Herdr, projectsDirectory = "~/git/perso")
        val second = first.copy(id = "second", projectsDirectory = "/srv/apps")
        val library = Library(hosts = listOf(first, second))
        val store = Hosts(RuntimeEnvironment.getApplication())
        assertTrue(first.collapsedWorkspaces.isEmpty())
        store.save(library.toggleWorkspace(first.id, "work").toggleWorkspace(first.id, "logs"))
        val saved = store.load()
        assertEquals(setOf("work", "logs"), saved.hosts.first().collapsedWorkspaces)
        assertTrue(saved.hosts.last().collapsedWorkspaces.isEmpty())
        assertEquals(listOf("~/git/perso", "/srv/apps"), saved.hosts.map { it.projectsDirectory })
        store.save(saved.toggleWorkspace(first.id, "work"))
        assertEquals(setOf("logs"), store.load().hosts.first().collapsedWorkspaces)
        store.save(Library())
    }

    @Test fun startupUsesOnlyTheChosenTrustedHostWithLocalCredentials() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        val second = host.copy(id = "second", backend = Backend.Herdr, focus = "last pane")
        val library = Library(hosts = listOf(host, second))
        store.save(library)
        assertNull(store.load().startupHost)
        store.save(library.copy(autoConnect = second.id))
        assertEquals(second, store.load().startupHost)
        for (invalid in listOf(second.copy(fingerprint = ""), second.copy(encrypted = ""), second.copy(id = "other"))) {
            assertNull(Library(listOf(host, invalid), autoConnect = second.id).startupHost)
        }
        store.save(Library())
    }

    @Test fun backgroundTimeoutSurvivesReloadInEveryMode() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        assertEquals(90, Library().backgroundMinutes)
        for (minutes in listOf(BackgroundSessions.OFF, BackgroundSessions.UNLIMITED, 1, 150)) {
            store.save(Library(backgroundMinutes = minutes))
            assertEquals(minutes, store.load().backgroundMinutes)
        }
        store.save(Library())
    }

    @Test fun customGesturesAndDisabledActionsSurviveReload() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        val gestures = mapOf(
            TerminalGesture.OneHorizontal to GestureAction.Agent,
            TerminalGesture.TwoHorizontal to GestureAction.Host,
            TerminalGesture.TwoVertical to GestureAction.Off,
            TerminalGesture.DoubleTap to GestureAction.Tab,
            TerminalGesture.TwoTap to GestureAction.Off,
        )
        val wheel = defaultWheel.reversed().toMutableList().apply {
            set(2, WheelAction.Snippets)
            set(3, WheelAction(key = ToolbarKey(KeyAction.Literal("hello"), label = "Say hello")))
            set(4, WheelAction(key = ToolbarKey(KeyAction.Shortcut(listOf(KeyStep("a", modifierBits.getValue("ctrl")))))))
        }
        store.save(Library(gestures = gestures, wheel = wheel))
        assertEquals(wheel, store.load().wheel)
        assertEquals(gestures, store.load().gestures)
        for (count in 7..12) {
            val expanded = wheel + List(count - wheel.size) { WheelAction.Keyboard }
            store.save(Library(wheel = expanded))
            assertEquals(expanded, store.load().wheel)
        }
        store.save(Library())
        assertEquals(defaultGestures, store.load().gestures)
        assertEquals(defaultWheel, store.load().wheel)
    }

    @Test fun hostDisplayOverridesKeepGlobalBehaviorAfterReload() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        val global = Appearance(scrollPercent = 175, history = 4321, followOutput = true, bell = Bell.Flash,
            copyOnSelect = true, confirmAll = true, colors = List(18) { it * 1234 })
        val custom = Appearance(systemFont = true, size = 17, light = true, cursor = 0, lineHeightPercent = 120,
            blink = true, blinkMs = 350, spacing = 2, padding = 12, colors = List(18) { if (it == 17) 0xfedcba else -1 })
        val saved = Library(hosts = listOf(host), appearance = global, hostStyles = mapOf(host.id to custom))
        store.save(saved)
        val loaded = store.load()
        assertEquals(saved, loaded)
        assertEquals(global, loaded.styleFor("other"))
        assertEquals(custom.copy(scrollPercent = 175, history = 4321, followOutput = true, bell = Bell.Flash,
            copyOnSelect = true, confirmAll = true), loaded.styleFor(host.id))
        assertEquals(global, loaded.copy(hostStyles = emptyMap()).styleFor(host.id))
    }

    @Test fun customTerminalMeasurementsSurviveReload() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        for (style in listOf(Appearance(size = 7, history = 375, lineHeightPercent = 115),
                Appearance(size = 28, history = 75432, lineHeightPercent = 160))) {
            store.save(Library(appearance = style))
            assertEquals(style, store.load().appearance)
        }
    }

    @Test fun agentShortcutOverridesSurviveReloadAndDefaultsAreOmitted() = runBlocking {
        val store = Hosts(RuntimeEnvironment.getApplication())
        val changed = AgentMark.Codex.defaultShortcuts().copy(
            commands = listOf(AgentShortcutCommand("/model"), AgentShortcutCommand("/commit", true),
                AgentShortcutCommand("/review uncommitted")),
            snippets = listOf(AgentShortcutSnippet("review"), AgentShortcutSnippet("always", true),
                AgentShortcutSnippet("never", false)),
            keys = listOf(AgentShortcutKey("Submit", listOf("ctrl+enter", "arrow_down"))),
        )
        val saved = Library(agentShortcuts = mapOf(AgentMark.Codex to changed))
        store.save(saved)
        assertEquals(saved, store.load())
        assertEquals(AgentMark.Claude.defaultShortcuts(), store.load().agentShortcutsFor(AgentMark.Claude))
        store.save(Library(agentShortcuts = mapOf(AgentMark.Codex to AgentMark.Codex.defaultShortcuts())))
        assertTrue(store.load().agentShortcuts.isEmpty())
        store.save(Library())
    }

    @Test fun agentCommandsNormalizeAndRejectUnsafeValues() {
        assertEquals("/commit", validAgentCommand("  commit  "))
        assertEquals("/usage", validAgentCommand("/usage"))
        assertEquals("/review uncommitted", validAgentCommand("review uncommitted"))
        assertEquals("/review uncommitted", validAgentCommand("/review uncommitted"))
        assertNull(validAgentCommand("/ review"))
        assertNull(validAgentCommand("/bad\u0000command"))
        assertNull(validAgentCommand("/trailing newline\n"))
        assertNull(validAgentCommand("/"))
    }

    @Test fun legacyAndInvalidAgentShortcutDataFallBackPerAgent() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Hosts(app)
        val key = stringPreferencesKey("library")
        store.save(Library())
        val legacy = JSONObject(app.settings.data.first()[key]!!).apply { remove("agentShortcuts") }
        app.settings.edit { it[key] = legacy.toString() }
        assertTrue(store.load().agentShortcuts.isEmpty())

        val valid = JSONObject().put("commands", JSONArray()).put("snippets", JSONArray()).put("keys", JSONArray())
        val badSnippets = JSONObject().put("commands", JSONArray()).put("snippets", "bad").put("keys", JSONArray())
        val duplicateCommands = JSONObject().put("commands", JSONArray(listOf(
            JSONObject().put("command", "/usage"), JSONObject().put("command", "/usage"))))
            .put("snippets", JSONArray()).put("keys", JSONArray())
        val raw = legacy.put("agentShortcuts", JSONObject().put(AgentMark.Codex.name, valid)
            .put(AgentMark.Claude.name, badSnippets).put(AgentMark.Pi.name, duplicateCommands)).toString()
        app.settings.edit { it[key] = raw }
        val loaded = store.load()
        assertEquals(AgentShortcutConfig(emptyList(), emptyList(), emptyList()), loaded.agentShortcutsFor(AgentMark.Codex))
        assertEquals(AgentMark.Claude.defaultShortcuts(), loaded.agentShortcutsFor(AgentMark.Claude))
        assertEquals(AgentMark.Pi.defaultShortcuts(), loaded.agentShortcutsFor(AgentMark.Pi))
        store.save(Library())
    }

    @Test fun savedHostsPinsAndSettingsSurviveReload() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val second = host.copy(id = "second", user = "other", encrypted = "other fixture", backend = Backend.Herdr,
            focus = CoreFocus("work", "build", "logs", "t3", 3).encode())
        val saved = Library(listOf(host, second), host.id, Appearance(true, 18, true, 2, 50000, KeyboardResize.Always))
        Hosts(app).save(saved)
        assertEquals(saved, Hosts(app).load())
        Hosts(app).save(Library())
        assertEquals(Library(), Hosts(app).load())
    }
}
