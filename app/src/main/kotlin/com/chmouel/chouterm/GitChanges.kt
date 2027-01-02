package com.chmouel.chouterm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal enum class GitGroup { Conflicts, Staged, Unstaged, Untracked }

internal data class GitCounts(val added: Long, val removed: Long, val binary: Boolean = false)

// Latin-1 maps each byte to one character. Decode only for display, never for a path argument.
private val pathEncoding = Charsets.ISO_8859_1
private fun String.display() = toByteArray(pathEncoding).decodeToString().map {
    if (it.isISOControl() || it.category == CharCategory.FORMAT) '�' else it
}.joinToString("")

internal data class GitFile(val group: GitGroup, val status: String, val path: String,
    val original: String? = null, val counts: GitCounts? = null) {
    val name = path.substringAfterLast('/').display()
    val folder = path.substringBeforeLast('/', "").display()
    val from = original?.display()
    val operation get() = when (group) {
        GitGroup.Staged -> "staged"
        GitGroup.Unstaged -> "unstaged"
        GitGroup.Untracked -> "untracked"
        GitGroup.Conflicts -> when (status) {
            "DD" -> "base"
            "DU", "UA" -> "theirs"
            else -> "ours"
        }
    }
}

internal data class GitChanges(val root: String, val branch: String, val files: List<GitFile>) {
    val name = root.substringAfterLast('/').display().ifEmpty { "/" }
    val count = files.mapTo(mutableSetOf()) { it.path }.size
    val totals = GitCounts(files.sumOf { it.counts?.added ?: 0L }, files.sumOf { it.counts?.removed ?: 0L })
    val partial = files.any { it.counts == null }
}

internal class GitFailure(message: String) : Exception(message)

private fun invalid(): Nothing = throw GitFailure("Incomplete Git output. Refresh to try again.")

private class Records(private val text: String) {
    private var start = 0

    fun next(): String {
        val end = text.indexOf('\u0000', start)
        if (end < 0) invalid()
        return text.substring(start, end).also { start = end + 1 }
    }

    fun counts(): Map<String, GitCounts> = buildMap {
        while (true) {
            val row = next()
            if (row.isEmpty()) break
            val parts = row.split('\t', limit = 3)
            if (parts.size != 3) invalid()
            // A rename (also --no-index) has an empty third field and two more NUL records.
            val path = parts[2].ifEmpty {
                next()
                next()
            }.removePrefix("./").also(::validatePath)
            put(path, if (parts[0] == "-" && parts[1] == "-") GitCounts(0, 0, true)
                else GitCounts(parts[0].toLongOrNull() ?: invalid(), parts[1].toLongOrNull() ?: invalid()))
        }
    }
}

private fun validatePath(path: String) {
    if (path.isEmpty() || path.startsWith('/') || path.split('/').any { it == ".." || it == "." }) invalid()
}

internal fun parseGitStatus(data: ByteArray): GitChanges {
    val records = Records(data.toString(pathEncoding))
    if (records.next() != "status") invalid()
    val root = records.next().takeIf { it.startsWith('/') } ?: invalid()
    val files = mutableListOf<GitFile>()
    var branch = ""
    var oid = ""
    while (true) {
        val row = records.next()
        if (row.isEmpty()) break
        when {
            row.startsWith("# branch.head ") -> branch = row.substring(14).display()
            row.startsWith("# branch.oid ") -> oid = row.substring(13).take(8)
            row.startsWith("# ") -> continue
            row.startsWith("? ") -> files += GitFile(GitGroup.Untracked, "?", row.drop(2).also(::validatePath))
            else -> {
                val fields = when (row.first()) { '1' -> 9; '2' -> 10; 'u' -> 11; else -> invalid() }
                val record = row.split(' ', limit = fields)
                if (record.size != fields || record[1].length != 2) invalid()
                val path = record.last().also(::validatePath)
                val old = if (fields == 10) records.next().also(::validatePath) else null
                val xy = record[1]
                if (fields == 11) files += GitFile(GitGroup.Conflicts, xy, path)
                else xy.forEachIndexed { index, code ->
                    if (code != '.') files += GitFile(if (index == 0) GitGroup.Staged else GitGroup.Unstaged,
                        code.toString(), path, old?.takeIf { code == 'R' || code == 'C' })
                }
            }
        }
        if (files.size > 5000) throw GitFailure("Too many changes to display.")
    }
    if (branch.isEmpty() || files.distinctBy { it.group to it.path }.size != files.size) invalid()
    val staged = records.counts()
    val unstaged = records.counts()
    return GitChanges(root, if (branch == "(detached)") "HEAD · $oid" else branch,
        files.sortedBy { it.group }.map {
            val counts = when (it.group) {
                GitGroup.Staged -> staged[it.path]
                GitGroup.Unstaged, GitGroup.Conflicts -> unstaged[it.path]
                GitGroup.Untracked -> null
            }
            it.copy(counts = counts)
        })
}

internal class GitReader(private val directory: String, private val target: InputTarget) {
    private suspend fun read(op: String, root: String? = null, paths: List<String> = emptyList()): ByteArray {
        val context = currentCoroutineContext()
        context.ensureActive()
        val args = listOfNotNull(directory.toByteArray().toString(pathEncoding), op, root) + paths
        val data = SshNative.git(target.session.id, args.joinToString("\u0000").toByteArray(pathEncoding)) {
            context.isActive && target.current()
        } ?: throw GitFailure("Couldn’t read changes from this host.")
        context.ensureActive()
        when (data.decodeToString(0, minOf(12, data.size)).substringBefore('\u0000')) {
            "missing" -> throw GitFailure("Git isn’t installed on this host.")
            "outside" -> throw GitFailure("No Git repository in this directory.")
            "changed" -> throw GitFailure("Repository changed. Return to the file list to refresh.")
            "directory" -> throw GitFailure("Can’t open the working directory.")
            "timeout" -> throw GitFailure("Git timed out. Try again.")
        }
        return data
    }

    suspend fun changes(): GitChanges = withContext(Dispatchers.IO) {
        val data = read("status")
        if (data.size > 512 * 1024) throw GitFailure("Too many changes to display.")
        val changes = parseGitStatus(data)
        // Avoid launching a Git process for every file in a large untracked tree.
        var budget = 32 * 1024
        val paths = changes.files.filter { it.group == GitGroup.Untracked }.take(64)
            .map { it.path }.takeWhile { budget -= it.length; budget >= 0 }
        if (paths.isEmpty()) return@withContext changes
        val records = Records(read("counts", changes.root, paths).toString(pathEncoding))
        if (records.next() != "counts") invalid()
        val counts = records.counts()
        changes.copy(files = changes.files.map {
            if (it.group == GitGroup.Untracked) it.copy(counts = counts[it.path]) else it
        })
    }

    suspend fun diff(root: String, file: GitFile): GitDiff = withContext(Dispatchers.IO) {
        val data = read(file.operation, root, listOfNotNull(file.original, file.path))
        if (data.size < 6 || data.decodeToString(0, 5) != "diff\u0000") invalid()
        val truncated = data.size > 512 * 1024
        if (!truncated && data.last() != 0.toByte()) invalid()
        parseGitDiff(data.decodeToString(5, data.size - 1), truncated)
    }
}
