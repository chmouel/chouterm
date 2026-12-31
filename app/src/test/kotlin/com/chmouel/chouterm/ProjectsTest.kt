package com.chmouel.chouterm

import org.junit.Assert.*
import org.junit.Test

class ProjectsTest {
    private fun scan(vararg fields: String) = decodeProjects(fields.joinToString("\u0000").toByteArray())

    @Test fun projectsUseRemoteNamesButAlwaysOpenTheLocalPath() {
        val projects = scan("/home/u/src", "./tools/my fork", "group/team/app", "123", "./local", "", "", "", "")!!
        assertEquals(listOf("app", "local"), projects.map { it.name })
        assertEquals(Project("/home/u/src/tools/my fork", "tools/my fork", "group/team/app", 123), projects.first())
        assertEquals("/code", scan("/code", ".", "me/code", "", "", "")!!.single().path)
    }

    @Test fun invalidPathsAreSkippedAndIncompleteScansAreNotEmptyResults() {
        assertTrue(scan("/src", "", "")!!.isEmpty())
        assertNull(scan("/src", "./one", "user/one", ""))
        assertNull(scan("relative", "", ""))
        val projects = scan("/src", "./../outside", "", "", "./bad\nname", "", "",
            "./ok", "user:secret@host/owner/repo", "invalid", "", "")
        assertEquals(listOf(Project("/src/ok", "ok", "")), projects)
        assertTrue(validProjectsDirectory("~/code with spaces"))
        assertFalse(validProjectsDirectory("~other/code"))
        assertFalse(validProjectsDirectory("/code\nhidden"))
    }

    @Test fun sortingUsesCheckoutPathsAndBreaksTiesAlphabetically() {
        val a = Project("/src/a", "a", "org/same")
        val b = Project("/src/B", "B", "org/same", 10)
        val c = Project("/src/c", "c", "", 20)
        val d = Project("/src/d", "d", "", 10)
        val projects = listOf(d, c, b, a)
        val recent = listOf(b.path, "/missing", a.path)
        assertEquals(listOf(b, a, c, d), ProjectSort.Recent.order(projects, recent))
        assertEquals(listOf(a, b, c, d), ProjectSort.Alphabetical.order(projects, recent))
        assertEquals(listOf(c, b, d, a), ProjectSort.Git.order(projects, recent))
    }

    @Test fun savedFoldersWinOverActivePathsAndNames() {
        val project = Project("/src/app", "app", "me/app")
        val pane = CorePane("p", "Shell", "t", 1, null, "unknown", "/src/app")
        val byName = CoreSpace("a", "App", true, listOf(CoreTab("tab", "Shell", listOf(pane.copy(cwd = null)))))
        val byPane = CoreSpace("b", "Build", true, listOf(CoreTab("tab", "Shell", listOf(pane))))
        val byFolder = byName.copy(id = "c", title = "Personal", folder = "/src/app")
        val layout = CoreLayout("a", 1, listOf(byName, byPane, byFolder), null, 0, null)
        assertEquals(byFolder, project.existing(layout))
        assertEquals(byPane, project.existing(layout.copy(spaces = listOf(byName, byPane))))
        assertEquals(byName, project.existing(layout.copy(spaces = listOf(byName))))
        assertNull(project.existing(layout.copy(spaces = listOf(byName.copy(folder = "/other/app")))))
    }

    @Test fun suggestionsSkipTakenSuffixesIncludingEmptyWorkspaces() {
        val empty = CoreSpace("empty", "App-2", true, emptyList())
        val layout = CoreLayout("", 1, emptyList(), null, 0, null, emptySpaces = listOf(empty))
        val names = layout.workspaceNames()
        assertEquals("app", names.availableName("app", 160))
        assertEquals("app-3", names.availableName("app", 160, alreadyOpen = true))
        assertEquals("App-3", (names + "app").availableName("App", 160))
        assertEquals("a".repeat(126) + "-2", names.availableName("a".repeat(128), 128, alreadyOpen = true))
    }
}
