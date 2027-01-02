package com.chmouel.chouterm

internal data class DiffLine(val marker: Char, val text: String, val old: Int? = null, val new: Int? = null)
internal data class GitDiff(val lines: List<DiffLine>, val hunks: List<Int>, val truncated: Boolean)

private val hunkHeader = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")

internal fun parseGitDiff(text: String, clipped: Boolean = false): GitDiff {
    val lines = mutableListOf<DiffLine>()
    val hunks = mutableListOf<Int>()
    var old = 0
    var new = 0
    var inHunk = false
    var truncated = clipped
    for (raw in text.lineSequence()) {
        if (lines.size == 6000) {
            truncated = true
            break
        }
        if (raw.length > 1024) truncated = true
        val line = raw.take(1024)
        val header = hunkHeader.find(line)
        when {
            header != null -> {
                old = header.groupValues[1].toIntOrNull() ?: 0
                new = header.groupValues[2].toIntOrNull() ?: 0
                inHunk = true
                hunks += lines.size
                lines += DiffLine('@', line)
            }
            line.startsWith("diff --git ") -> inHunk = false
            inHunk && line.startsWith('+') -> lines += DiffLine('+', line.drop(1), new = new++)
            inHunk && line.startsWith('-') -> lines += DiffLine('-', line.drop(1), old = old++)
            inHunk && line.startsWith(' ') -> lines += DiffLine(' ', line.drop(1), old++, new++)
            line.startsWith("Binary files ") -> lines += DiffLine('!', "Binary file · no text preview")
            line.isEmpty() || line.startsWith("index ") || line.startsWith("--- ") || line.startsWith("+++ ") -> continue
            else -> lines += DiffLine('!', line)
        }
    }
    return GitDiff(lines, hunks, truncated)
}
