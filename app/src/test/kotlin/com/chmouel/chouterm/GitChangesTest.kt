package com.chmouel.chouterm

import org.junit.Assert.*
import org.junit.Test

class GitChangesTest {
    private fun status(vararg fields: String) = parseGitStatus(
        (listOf("status", "/work/example", "# branch.head feature/names") + fields)
            .joinToString("\u0000", postfix = "\u0000").toByteArray()
    )

    @Test fun renameWithAdditionalEditsUsesTheRightSideOfTheIndex() {
        val path = "source/étude\titem\n.kt"
        val changes = status("2 RM N... 100644 100644 100644 aa bb R100 $path", "old name",
            "1 .D N... 100644 100644 000000 aa aa -gone", "? :glob*.txt", "",
            "0\t0\t", "old name", path, "", "3\t1\t$path", "0\t7\t-gone", "")
        assertEquals("feature/names", changes.branch)
        assertEquals(3, changes.count)
        assertEquals(GitCounts(3, 8), changes.totals)
        assertTrue(changes.partial)
        val (staged, unstaged, deletion, untracked) = changes.files
        assertEquals("old name", staged.original)
        assertEquals(path, staged.path.toByteArray(Charsets.ISO_8859_1).decodeToString())
        assertEquals("étude�item�.kt", staged.name)
        assertNull(unstaged.original)
        assertEquals(GitCounts(3, 1), unstaged.counts)
        assertEquals("D", deletion.status)
        assertEquals(GitGroup.Untracked, untracked.group)
    }

    @Test fun conflictsAreListedOnceAndBinaryChangesHaveNoLineTotals() {
        val changes = status("1 M. N... 100644 100644 100644 aa bb image",
            "u UU N... 100644 100644 100644 100644 aa bb cc file", "",
            "-\t-\timage", "0\t0\tfile", "", "0\t0\tfile", "5\t2\tfile", "")
        assertEquals(listOf(GitGroup.Conflicts, GitGroup.Staged), changes.files.map { it.group })
        assertEquals(GitCounts(5, 2), changes.totals)
        assertTrue(changes.files.last().counts!!.binary)
    }

    @Test fun cleanDetachedHeadAndIncompleteResponsesAreDistinct() {
        val changes = status("# branch.oid 123456789abc", "# branch.head (detached)", "", "", "")
        assertEquals("HEAD · 12345678", changes.branch)
        assertEquals(0, changes.count)
        assertThrows(GitFailure::class.java) { status("", "") }
        assertThrows(GitFailure::class.java) { status("? ../outside", "", "", "") }
    }

    @Test fun unifiedHunksResetNumbersAndKeepHeaderLikeContent() {
        val diff = parseGitDiff("--- a/demo\n+++ b/demo\n@@ -3 +3,2 @@\n--- example\n+++ example\n+more\n" +
            "\\ No newline at end of file\n@@ -40,2 +41 @@ fn\n same\n-removed\n")
        assertEquals(listOf(0, 5), diff.hunks)
        assertEquals(DiffLine('-', "-- example", old = 3), diff.lines[1])
        assertEquals(DiffLine('+', "++ example", new = 3), diff.lines[2])
        assertEquals(DiffLine(' ', "same", 40, 41), diff.lines[6])
        assertEquals(41, diff.lines.last().old)
        assertTrue(parseGitDiff("@@ -0,0 +1 @@\n+" + "a".repeat(4096)).truncated)
    }
}
