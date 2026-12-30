package com.chmouel.chouterm

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import java.util.Locale
import kotlin.math.ceil

internal enum class HintCategory(val label: String) {
    All("All"),
    Paths("Paths"),
    Links("Links"),
    Commits("Commits"),
    Ips("IPs"),
    Words("Words"),
}

internal enum class HintKind { Link, Path, Commit, Ip, Word }

internal data class HintCellSpan(val row: Int, val startCol: Int, val endCol: Int)

internal data class HintMatch(
    val id: Int,
    val kind: HintKind,
    val text: String,
    val target: String,
    val pathOnly: String? = null,
    val spans: List<HintCellSpan>,
    val label: String = "",
)

internal data class OscLinkSpan(val start: Int, val end: Int, val uri: String)

internal data class HintLine(
    val text: String,
    val charRows: IntArray,
    val charCols: IntArray,
    val charEndCols: IntArray,
    val oscLinks: List<OscLinkSpan> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is HintLine &&
            text == other.text &&
            charRows.contentEquals(other.charRows) &&
            charCols.contentEquals(other.charCols) &&
            charEndCols.contentEquals(other.charEndCols) &&
            oscLinks == other.oscLinks)

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + charRows.contentHashCode()
        result = 31 * result + charCols.contentHashCode()
        result = 31 * result + charEndCols.contentHashCode()
        result = 31 * result + oscLinks.hashCode()
        return result
    }
}

private const val HINT_ALPHABET = "ASDFGHJKLQWERTYUIOPZXCVBNM"

internal fun assignHintLabels(count: Int): List<String> {
    if (count <= 0) return emptyList()
    val base = HINT_ALPHABET.length
    if (count <= base) return List(count) { HINT_ALPHABET[it].toString() }
    if (count <= base * base) {
        val prefixes = ((count - base + (base - 2)) / (base - 1)).coerceIn(1, base)
        val singles = base - prefixes
        return buildList(count) {
            for (i in 0 until singles) add(HINT_ALPHABET[i].toString())
            for (p in singles until base) {
                val first = HINT_ALPHABET[p]
                for (s in 0 until base) {
                    if (size >= count) return@buildList
                    add("$first${HINT_ALPHABET[s]}")
                }
            }
        }
    }
    val twoChar = base * base
    val prefixes = ((count - twoChar + (base - 2)) / (base - 1)).coerceIn(1, twoChar)
    val pairs = twoChar - prefixes
    return buildList(count) {
        for (i in 0 until pairs) {
            add("${HINT_ALPHABET[i / base]}${HINT_ALPHABET[i % base]}")
        }
        for (p in pairs until twoChar) {
            val p1 = HINT_ALPHABET[p / base]
            val p2 = HINT_ALPHABET[p % base]
            for (s in 0 until base) {
                if (size >= count) return@buildList
                add("$p1$p2${HINT_ALPHABET[s]}")
            }
        }
    }
}

internal fun resolveHintText(match: HintMatch, pathOnly: Boolean): String = when {
    match.kind == HintKind.Link -> match.target
    pathOnly && match.pathOnly != null -> match.pathOnly
    else -> match.text
}

private fun Char.isSafeShellChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' ||
        this == '_' || this == '.' || this == '/' || this == ':' ||
        this == '@' || this == '%' || this == '+' || this == ',' || this == '-'

internal fun shellQuoteArg(value: String): String {
    if (value.isEmpty()) return "''"
    if (value == "~/") return value
    val body = if (value.startsWith("~/")) value.drop(2) else value
    if (body.isNotEmpty() && body.all(Char::isSafeShellChar)) return value
    return "'" + value.replace("'", "'\\''") + "'"
}

private fun sanitizeHintInsertText(value: String): String =
    if (value.any(Char::isISOControl)) value.filterNot(Char::isISOControl) else value

internal fun formatHintInsert(matches: List<HintMatch>, pathOnlyIds: Set<Int>): String =
    matches.mapNotNull { match ->
        sanitizeHintInsertText(resolveHintText(match, match.id in pathOnlyIds)).takeIf { it.isNotEmpty() }
    }.joinToString(" ") { shellQuoteArg(it) }

internal fun formatHintCopy(matches: List<HintMatch>, pathOnlyIds: Set<Int>): String = when (matches.size) {
    0 -> ""
    1 -> resolveHintText(matches[0], matches[0].id in pathOnlyIds)
    else -> matches.joinToString(" ") { match ->
        val text = resolveHintText(match, match.id in pathOnlyIds)
        if (text.any(Char::isWhitespace)) shellQuoteArg(text) else text
    }
}

private data class RawCandidate(
    val priority: Int,
    val start: Int,
    val end: Int,
    val kind: HintKind,
    val text: String,
    val target: String = text,
    val pathOnly: String? = null,
)

private val urlRegex = Regex("""https?://[^\s<>"'`\u0000-\u001f\u007f-\u009f]+""", RegexOption.IGNORE_CASE)
private val bracketedIpv6Regex = Regex("""\[([0-9a-fA-F:.]+)\]:(\d{1,5})(?![A-Za-z0-9_])""")
private val ipv6CandidateRegex = Regex("""(?<![A-Za-z0-9_:])([0-9a-fA-F:]+(?:\.\d{1,3}){0,3})(?:/(\d{1,3})(?![0-9/]))?(?![A-Za-z0-9_])""")
private val ipv4Regex = Regex("""(?<![A-Za-z0-9_$/-])(?<!\w\.)(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5})|/(\d{1,2})(?![0-9/]))?(?![A-Za-z0-9_])(?!\.\w)""")
private val commitRegex = Regex("""(?<![0-9A-Za-z_])([0-9a-fA-F]{7,40})(?![0-9A-Za-z_])""")
private val uuidRegex = Regex("""(?<![0-9A-Za-z_])[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![0-9A-Za-z_])""")
private val wordRegex = Regex("""[^\s\u0000-\u001f\u007f-\u009f]+""")

private val gitLongStatusRegex = Regex(
    """^\s+(?:modified|new file|deleted|renamed|copied|both modified|both added|both deleted|added by us|added by them|deleted by us|deleted by them):\s+(.+?)\s*$""",
)
private val gitShortStatusRegex = Regex("""^(\?\?|!!| [MDRC]|[MADRC][ MADRCU]|U[ADU]) (\S.*?)\s*$""")
private val lsLongLineRegex = Regex(
    """^\s*([bcdlsp.\-][rwxSsTt\-]{9}[+@.]?)\s+.+?\s+(?:(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\s+\d{1,2}|\d{1,2}\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)|\d{4}-\d{2}-\d{2})\s+(?:\d{1,2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:\s+[+-]\d{4})?|\d{4}) (.+?)\s*$""",
)
private val quotedSpanRegex = Regex("""(?<![A-Za-z0-9])(["'])([^"'\r\n]{2,256})\1""")
private val unquotedSpacedPathRegex = Regex(
    """(?:^|(?<=  |\t))([A-Za-z0-9_.~/-][A-Za-z0-9_.\-+()\[\]/]*(?: [A-Za-z0-9_.\-+()\[\]/]+){1,4}\.(?:[A-Za-z][A-Za-z0-9]{0,9}|7z|3gp))(?=$|  |\t)""",
)
private val singleTokenPathRegex = Regex("""[A-Za-z0-9_./~+\-@%()\[\]:]+""")
private val locationSuffixRegex = Regex("""^(.+?):([1-9]\d{0,7})(?::([1-9]\d{0,5}))?$""")
private val versionLikeRegex = Regex("""^[vV]?\d+(?:\.\d+)+(?:[-+][A-Za-z0-9._-]+)?$""")
private val fileExtRegex = Regex("""^(?:[A-Za-z][A-Za-z0-9]{0,9}|7z|3gp)$""")
private val dotfileRegex = Regex("""^\.[A-Za-z][A-Za-z0-9_.-]*$""")

private val proseStopWords = setOf(
    "in", "at", "on", "to", "from", "for", "of", "by", "with", "into", "onto", "via", "as",
    "is", "are", "was", "were", "be", "or", "and", "not", "no", "the", "a", "an",
    "see", "use", "using", "open", "opened", "opening", "read", "reading", "write", "wrote", "writing",
    "edit", "editing", "load", "loaded", "loading", "save", "saved", "saving",
    "create", "created", "creating", "update", "updated", "updating",
    "delete", "deleted", "deleting", "remove", "removed", "removing",
    "copy", "copied", "move", "moved", "find", "found", "missing",
    "cannot", "could", "unable", "fail", "failed", "failure",
    "error", "err", "warn", "warning", "info", "debug", "note", "fatal", "panic",
    "check", "checking", "compile", "compiling", "compiled", "build", "building", "built",
    "run", "running", "line", "import", "export", "return", "throw",
)

private val nonPathSlashWords = setOf("n/a", "and/or")
private val nonPathAbbreviations = setOf("e.g", "i.e")

internal fun extractHints(lines: List<HintLine>, category: HintCategory = HintCategory.All): List<HintMatch> {
    val raw = ArrayList<HintMatch>()
    for (line in lines) {
        if (line.text.isEmpty()) continue
        val candidates = extractLineCandidates(line, category)
        for (candidate in candidates) {
            val spans = buildCellSpans(line, candidate.start, candidate.end)
            if (spans.isNotEmpty()) {
                raw.add(
                    HintMatch(
                        id = raw.size,
                        kind = candidate.kind,
                        text = candidate.text,
                        target = candidate.target,
                        pathOnly = candidate.pathOnly,
                        spans = spans,
                    ),
                )
            }
        }
    }
    val labels = assignHintLabels(raw.size)
    return raw.take(labels.size).mapIndexed { index, match -> match.copy(id = index, label = labels[index]) }
}

private fun buildCellSpans(line: HintLine, start: Int, end: Int): List<HintCellSpan> {
    if (start >= end || start < 0 || end > line.text.length) return emptyList()
    return buildList {
        var curRow = line.charRows[start]
        var minCol = line.charCols[start]
        var maxCol = line.charEndCols[start]
        for (i in start + 1 until end) {
            val row = line.charRows[i]
            val cStart = line.charCols[i]
            val cEnd = line.charEndCols[i]
            if (row == curRow) {
                if (cStart < minCol) minCol = cStart
                if (cEnd > maxCol) maxCol = cEnd
            } else {
                add(HintCellSpan(curRow, minCol, maxCol))
                curRow = row
                minCol = cStart
                maxCol = cEnd
            }
        }
        add(HintCellSpan(curRow, minCol, maxCol))
    }
}

private fun extractLineCandidates(line: HintLine, category: HintCategory): List<RawCandidate> {
    val text = line.text
    if (category == HintCategory.Words) return extractWords(text)

    val candidates = ArrayList<RawCandidate>()
    val urlRanges = extractUrls(text)

    if (category == HintCategory.All || category == HintCategory.Links) {
        for (osc in line.oscLinks) {
            val s = osc.start.coerceAtLeast(0)
            val e = osc.end.coerceAtMost(text.length)
            val uri = osc.uri
            if (s < e && uri.isNotBlank() &&
                !uri.startsWith("file://", ignoreCase = true) &&
                uri.none(Char::isISOControl)
            ) {
                val display = text.substring(s, e)
                if (display.isNotBlank()) {
                    candidates.add(RawCandidate(0, s, e, HintKind.Link, display, uri))
                }
            }
        }
        candidates.addAll(urlRanges)
    }

    if (category == HintCategory.All || category == HintCategory.Ips) {
        candidates.addAll(extractIps(text))
    }

    if (category == HintCategory.All || category == HintCategory.Paths) {
        val blockedByUrls = BooleanArray(text.length)
        for (url in urlRanges) {
            for (i in url.start until url.end) blockedByUrls[i] = true
        }
        for (path in extractPaths(text)) {
            if ((path.start until path.end).none { blockedByUrls[it] }) {
                candidates.add(path)
            }
        }
    }

    if (category == HintCategory.All || category == HintCategory.Commits) {
        candidates.addAll(extractCommits(text))
    }

    if (candidates.isEmpty()) return emptyList()
    candidates.sortWith(compareBy<RawCandidate> { it.priority }.thenBy { it.start }.thenByDescending { it.end - it.start })
    val occupied = BooleanArray(text.length)
    val accepted = ArrayList<RawCandidate>()
    for (candidate in candidates) {
        if (candidate.start >= candidate.end) continue
        var free = true
        for (i in candidate.start until candidate.end) {
            if (occupied[i]) {
                free = false
                break
            }
        }
        if (free) {
            for (i in candidate.start until candidate.end) occupied[i] = true
            accepted.add(candidate)
        }
    }
    accepted.sortWith(compareBy<RawCandidate> { it.start }.thenBy { it.end })
    return accepted
}

private fun trimUrlCandidate(raw: String): String {
    var end = raw.length
    while (end > 0) {
        val c = raw[end - 1]
        val drop = when (c) {
            '.', ',', ';', '!', '?', ':' -> true
            ')' -> countChar(raw, end, ')') > countChar(raw, end, '(')
            ']' -> countChar(raw, end, ']') > countChar(raw, end, '[')
            '}' -> countChar(raw, end, '}') > countChar(raw, end, '{')
            else -> false
        }
        if (drop) end-- else break
    }
    return raw.substring(0, end)
}

private fun countChar(s: String, limit: Int, ch: Char): Int {
    var n = 0
    for (i in 0 until limit) if (s[i] == ch) n++
    return n
}

private fun extractUrls(text: String): List<RawCandidate> = buildList {
    for (match in urlRegex.findAll(text)) {
        val trimmed = trimUrlCandidate(match.value)
        if (trimmed.isNotEmpty() && webLink(trimmed) != null) {
            val start = match.range.first
            add(RawCandidate(1, start, start + trimmed.length, HintKind.Link, trimmed, trimmed))
        }
    }
}

private fun isValidIpv4(address: String): Boolean {
    val parts = address.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && (part.length == 1 || !part.startsWith('0')) &&
            (part.toIntOrNull() ?: -1) in 0..255
    }
}

private fun isValidIpv6(address: String): Boolean {
    if (address.count { it == ':' } < 2) return false
    if (":::" in address) return false
    val halves = address.split("::", limit = 3)
    if (halves.size > 2) return false
    val compressed = halves.size == 2
    val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
    val right = if (!compressed || halves[1].isEmpty()) emptyList() else halves[1].split(':')
    val groups = left + right
    if (groups.isEmpty() && !compressed) return false
    if (address == "::") return false

    var count = 0
    for ((index, group) in groups.withIndex()) {
        val isLast = index == groups.lastIndex && (right.isNotEmpty() || !compressed)
        if (isLast && '.' in group) {
            if (!isValidIpv4(group)) return false
            count += 2
        } else {
            if (group.isEmpty() || group.length > 4 || !group.all { it.isHexDigit() }) return false
            count += 1
        }
    }
    return if (compressed) count in 1..7 else count == 8
}

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun extractIps(text: String): List<RawCandidate> = buildList {
    for (match in bracketedIpv6Regex.findAll(text)) {
        val addr = match.groupValues[1]
        val port = match.groupValues[2].toIntOrNull() ?: continue
        if (port in 1..65535 && isValidIpv6(addr)) {
            add(RawCandidate(2, match.range.first, match.range.last + 1, HintKind.Ip, match.value))
        }
    }
    for (match in ipv6CandidateRegex.findAll(text)) {
        var addr = match.groupValues[1]
        val cidrRaw = match.groupValues[2]
        var end = match.range.last + 1
        if (cidrRaw.isEmpty() && addr.endsWith(':') && !addr.endsWith("::")) {
            addr = addr.dropLast(1)
            end -= 1
        }
        if (':' !in addr || !isValidIpv6(addr)) continue
        if (cidrRaw.isNotEmpty()) {
            val cidr = cidrRaw.toIntOrNull() ?: continue
            if (cidr !in 0..128) continue
        }
        val start = match.range.first
        add(RawCandidate(2, start, end, HintKind.Ip, text.substring(start, end)))
    }
    for (match in ipv4Regex.findAll(text)) {
        val ip = match.groupValues[1]
        if (!isValidIpv4(ip)) continue
        val portRaw = match.groupValues[2]
        val cidrRaw = match.groupValues[3]
        if (portRaw.isNotEmpty() && (portRaw.toIntOrNull() ?: 0) !in 1..65535) continue
        if (cidrRaw.isNotEmpty() && (cidrRaw.toIntOrNull() ?: -1) !in 0..32) continue
        add(RawCandidate(2, match.range.first, match.range.last + 1, HintKind.Ip, match.value))
    }
}

private fun splitPathLocation(raw: String): Pair<String, String?> {
    val loc = locationSuffixRegex.matchEntire(raw) ?: return raw to null
    val base = loc.groupValues[1]
    return base to base
}

private fun hasInvalidDotRun(path: String): Boolean {
    if ("..." in path) return true
    var idx = path.indexOf("..")
    while (idx >= 0) {
        val validLeft = idx == 0 || path[idx - 1] == '/'
        val validRight = idx + 2 == path.length || path[idx + 2] == '/'
        if (!validLeft || !validRight) return true
        idx = path.indexOf("..", idx + 2)
    }
    return false
}

private fun hasValidFileExtension(name: String): Boolean {
    if (dotfileRegex.matches(name)) return true
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return false
    val stem = name.substring(0, dot)
    val ext = name.substring(dot + 1)
    if (!fileExtRegex.matches(ext)) return false
    if (versionLikeRegex.matches(name)) return false
    if (name.lowercase(Locale.ROOT) in nonPathAbbreviations) return false
    return stem.first().let { it.isLetterOrDigit() || it == '_' }
}

private fun isValidSinglePathBase(base: String): Boolean {
    if (base.length < 2 || "://" in base || hasInvalidDotRun(base)) return false
    if (base.any { it.isWhitespace() || it.isISOControl() }) return false
    if ('/' in base) {
        if (base.all { it == '/' }) return false
        if (base.lowercase(Locale.ROOT) in nonPathSlashWords) return false
        val startsLikePath = base.startsWith('/') || base.startsWith("./") || base.startsWith("../") || base.startsWith("~/")
        val hasLetter = base.any { it.isLetter() || it == '_' }
        return startsLikePath || hasLetter
    }
    return hasValidFileExtension(base)
}

private fun isValidSpacedPathBase(base: String, allowBareFileInGit: Boolean = false): Boolean {
    if (base.length < 2 || "://" in base || hasInvalidDotRun(base)) return false
    if (base.startsWith(' ') || base.endsWith(' ') || "  " in base) return false
    if (base.any { it.isISOControl() || it in "<>|?*;\"" }) return false
    if (allowBareFileInGit) {
        if (' ' !in base) return base.any { it.isLetterOrDigit() }
        return '/' in base || hasValidFileExtension(base.substringAfterLast('/'))
    }
    val leaf = base.substringAfterLast('/')
    if ('/' in base) {
        val segments = base.split('/')
        if (segments.any { seg -> seg.split(' ').size > 5 || seg.length > 80 }) return false
        return base.startsWith('/') || base.startsWith("./") || base.startsWith("../") || base.startsWith("~/") ||
            hasValidFileExtension(leaf) || segments.all { it.isNotEmpty() && it.none { c -> c in ",:!?" } }
    }
    return base.length <= 96 && base.split(' ').size <= 6 &&
        base.none { it in ",:!?" } && hasValidFileExtension(leaf)
}

private fun addGitStatusEntry(out: MutableList<RawCandidate>, lineText: String, sliceStart: Int, sliceEnd: Int) {
    var s = sliceStart
    var e = sliceEnd
    while (s < e && lineText[s].isWhitespace()) s++
    while (e > s && lineText[e - 1].isWhitespace()) e--
    if (e - s >= 2 && ((lineText[s] == '"' && lineText[e - 1] == '"') || (lineText[s] == '\'' && lineText[e - 1] == '\''))) {
        s++
        e--
    }
    if (s >= e) return
    val raw = lineText.substring(s, e)
    val (base, pathOnly) = splitPathLocation(raw)
    if (isValidSpacedPathBase(base, allowBareFileInGit = true)) {
        out.add(RawCandidate(3, s, e, HintKind.Path, raw, raw, pathOnly))
    }
}

private fun addLsSpacedEntry(out: MutableList<RawCandidate>, lineText: String, sliceStart: Int, sliceEnd: Int) {
    var s = sliceStart
    var e = sliceEnd
    while (s < e && lineText[s].isWhitespace()) s++
    while (e > s && lineText[e - 1].isWhitespace()) e--
    if (e - s >= 2 && ((lineText[s] == '"' && lineText[e - 1] == '"') || (lineText[s] == '\'' && lineText[e - 1] == '\''))) {
        s++
        e--
    }
    if (s >= e) return
    val raw = lineText.substring(s, e)
    if (' ' in raw && isValidSpacedPathBase(raw)) {
        out.add(RawCandidate(3, s, e, HintKind.Path, raw, raw))
    }
}

private fun extractPaths(text: String): List<RawCandidate> {
    val found = ArrayList<RawCandidate>()
    var searchStart = 0

    gitLongStatusRegex.matchEntire(text)?.let { match ->
        val group = match.groups[1]!!
        val body = group.value
        val baseOffset = group.range.first
        val arrow = body.indexOf(" -> ")
        if (arrow > 0 && (text.contains("renamed:") || text.contains("copied:"))) {
            addGitStatusEntry(found, text, baseOffset, baseOffset + arrow)
            addGitStatusEntry(found, text, baseOffset + arrow + 4, group.range.last + 1)
        } else {
            addGitStatusEntry(found, text, baseOffset, group.range.last + 1)
        }
    }

    if (found.isEmpty()) {
        gitShortStatusRegex.matchEntire(text)?.let { match ->
            val xy = match.groupValues[1]
            if (xy.trim().isNotEmpty()) {
                val group = match.groups[2]!!
                val body = group.value
                val baseOffset = group.range.first
                val arrow = body.indexOf(" -> ")
                if (arrow > 0 && ('R' in xy || 'C' in xy)) {
                    addGitStatusEntry(found, text, baseOffset, baseOffset + arrow)
                    addGitStatusEntry(found, text, baseOffset + arrow + 4, group.range.last + 1)
                } else {
                    addGitStatusEntry(found, text, baseOffset, group.range.last + 1)
                }
            }
        }
    }

    if (found.isEmpty()) {
        lsLongLineRegex.matchEntire(text)?.let { match ->
            val perms = match.groupValues[1]
            val group = match.groups[2]!!
            val body = group.value
            val baseOffset = group.range.first
            searchStart = baseOffset
            val arrow = if (perms.startsWith('l')) body.indexOf(" -> ") else -1
            if (arrow > 0) {
                addLsSpacedEntry(found, text, baseOffset, baseOffset + arrow)
                addLsSpacedEntry(found, text, baseOffset + arrow + 4, group.range.last + 1)
            } else {
                addLsSpacedEntry(found, text, baseOffset, group.range.last + 1)
            }
        }
    }

    for (match in quotedSpanRegex.findAll(text, searchStart)) {
        val innerGroup = match.groups[2] ?: continue
        val raw = innerGroup.value
        val (base, pathOnly) = splitPathLocation(raw)
        if (' ' in base && isValidSpacedPathBase(base)) {
            found.add(RawCandidate(3, innerGroup.range.first, innerGroup.range.last + 1, HintKind.Path, raw, raw, pathOnly))
        }
    }

    for (match in unquotedSpacedPathRegex.findAll(text, searchStart)) {
        val group = match.groups[1] ?: continue
        if (group.range.first < searchStart) continue
        val candidate = group.value
        val words = candidate.split(' ')
        if (words.size >= 2 &&
            words.dropLast(1).none {
                it.lowercase(Locale.ROOT).trimStart('(', '[') in proseStopWords ||
                    hasValidFileExtension(it.substringAfterLast('/'))
            } &&
            isValidSpacedPathBase(candidate)
        ) {
            found.add(RawCandidate(3, group.range.first, group.range.last + 1, HintKind.Path, candidate))
        }
    }

    for (match in singleTokenPathRegex.findAll(text, searchStart)) {
        extractSingleTokenPaths(text, match.range.first, match.range.last + 1, found)
    }

    found.sortWith(compareByDescending<RawCandidate> { it.end - it.start }.thenBy { it.start })
    val used = BooleanArray(text.length)
    return buildList {
        for (item in found) {
            if ((item.start until item.end).none { used[it] }) {
                for (i in item.start until item.end) used[i] = true
                add(item)
            }
        }
    }
}

private fun extractSingleTokenPaths(text: String, rawStart: Int, rawEnd: Int, out: MutableList<RawCandidate>) {
    var start = rawStart
    var end = rawEnd
    while (start < end && (text[start] == '(' || text[start] == '[' || text[start] == ':')) start++
    while (end > start) {
        val c = text[end - 1]
        val drop = when (c) {
            '.', ',', ';', '!', '?', ':' -> true
            ')' -> countRangeChar(text, start, end, ')') > countRangeChar(text, start, end, '(')
            ']' -> countRangeChar(text, start, end, ']') > countRangeChar(text, start, end, '[')
            else -> false
        }
        if (drop) end-- else break
    }
    if (end - start < 2) return
    val token = text.substring(start, end)
    val (wholeBase, wholePathOnly) = splitPathLocation(token)
    if (':' !in wholeBase) {
        if (isValidSinglePathBase(wholeBase)) {
            out.add(RawCandidate(3, start, end, HintKind.Path, token, token, wholePathOnly))
        }
        return
    }
    var cursor = start
    while (cursor < end) {
        val nextColon = text.indexOf(':', cursor).let { if (it < 0 || it >= end) end else it }
        if (nextColon > cursor) {
            var segEnd = nextColon
            val lineEnd = consumeNumericColon(text, segEnd, end)
            if (lineEnd > segEnd) {
                segEnd = lineEnd
                val colEnd = consumeNumericColon(text, segEnd, end)
                if (colEnd > segEnd) segEnd = colEnd
            }
            extractSingleTokenPaths(text, cursor, segEnd, out)
            cursor = segEnd + 1
        } else {
            cursor++
        }
    }
}

private fun consumeNumericColon(text: String, colonIndex: Int, limit: Int): Int {
    if (colonIndex >= limit || text[colonIndex] != ':') return colonIndex
    val numStart = colonIndex + 1
    if (numStart >= limit || text[numStart] !in '1'..'9') return colonIndex
    var i = numStart + 1
    while (i < limit && text[i].isDigit() && i - numStart < 8) i++
    return if (i == limit || text[i] == ':') i else colonIndex
}

private fun countRangeChar(s: String, start: Int, end: Int, ch: Char): Int {
    var n = 0
    for (i in start until end) if (s[i] == ch) n++
    return n
}

private fun extractCommits(text: String): List<RawCandidate> {
    val blocked = BooleanArray(text.length)
    for (uuid in uuidRegex.findAll(text)) {
        for (i in uuid.range) blocked[i] = true
    }
    return buildList {
        for (match in commitRegex.findAll(text)) {
            if ((match.range.first..match.range.last).any { blocked[it] }) continue
            val sha = match.groupValues[1]
            if (sha.length == 40 || sha.any { it in 'a'..'f' || it in 'A'..'F' }) {
                add(RawCandidate(4, match.range.first, match.range.last + 1, HintKind.Commit, sha))
            }
        }
    }
}

private fun extractWords(text: String): List<RawCandidate> = buildList {
    for (match in wordRegex.findAll(text)) {
        var s = match.range.first
        var e = match.range.last + 1
        while (s < e && text[s] in "\"'`([{<") s++
        while (e > s) {
            val c = text[e - 1]
            val drop = when (c) {
                '"', '\'', '`', ',', ';' -> true
                ')' -> countRangeChar(text, s, e, ')') > countRangeChar(text, s, e, '(')
                ']' -> countRangeChar(text, s, e, ']') > countRangeChar(text, s, e, '[')
                '}' -> countRangeChar(text, s, e, '}') > countRangeChar(text, s, e, '{')
                '>' -> countRangeChar(text, s, e, '>') > countRangeChar(text, s, e, '<')
                else -> false
            }
            if (drop) e-- else break
        }
        if (s < e) {
            val word = text.substring(s, e)
            if (word.none(Char::isISOControl)) {
                add(RawCandidate(0, s, e, HintKind.Word, word))
            }
        }
    }
}

internal class HintsSession(
    val target: InputTarget,
    val accent: Int,
    initialLines: List<HintLine>,
) {
    var initialLayout = true
    private var byCategory by mutableStateOf(computeAllCategories(initialLines))

    var category by mutableStateOf(HintCategory.All)
        private set

    var selectedIds by mutableStateOf<List<Int>>(emptyList())
        private set

    var usePathOnly by mutableStateOf(false)
    var typedPrefix by mutableStateOf("")
        private set

    val matches: List<HintMatch>
        get() = byCategory[category].orEmpty()

    val selectedMatches: List<HintMatch>
        get() {
            if (selectedIds.isEmpty()) return emptyList()
            val byId = matches.associateBy { it.id }
            return selectedIds.mapNotNull { byId[it] }
        }

    val pathOnlyIds: Set<Int>
        get() = if (!usePathOnly) emptySet()
        else selectedMatches.mapNotNullTo(mutableSetOf()) { match -> match.id.takeIf { match.pathOnly != null } }

    fun countFor(cat: HintCategory): Int = byCategory[cat]?.size ?: 0

    fun selectCategory(next: HintCategory) {
        if (category == next) return
        category = next
        selectedIds = emptyList()
        typedPrefix = ""
        usePathOnly = false
        cachedBadges = null
    }

    fun applyOscLinks(updatedLines: List<HintLine>) {
        val previousSelected = selectedMatches.map { Triple(it.kind, it.spans, it.text) }
        val nextMap = computeAllCategories(updatedLines)
        byCategory = nextMap
        cachedBadges = null
        if (previousSelected.isNotEmpty()) {
            val currentMatches = nextMap[category].orEmpty()
            selectedIds = previousSelected.mapNotNull { (kind, spans, text) ->
                (currentMatches.firstOrNull { it.kind == kind && it.spans == spans && it.text == text }
                    ?: currentMatches.firstOrNull { it.spans == spans })?.id
            }.distinct()
        }
        if (typedPrefix.isNotEmpty() && matches.none { it.label.startsWith(typedPrefix) }) {
            typedPrefix = ""
        }
    }

    fun toggle(id: Int) {
        typedPrefix = ""
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun typeChar(raw: Char): Boolean {
        val ch = raw.uppercaseChar()
        if (ch !in 'A'..'Z') return false
        val candidate = typedPrefix + ch
        val exact = matches.firstOrNull { it.label == candidate }
        if (exact != null) {
            toggle(exact.id)
            return true
        }
        if (matches.any { it.label.startsWith(candidate) }) {
            typedPrefix = candidate
            return true
        }
        typedPrefix = ""
        return false
    }

    fun backspace(): Boolean = when {
        typedPrefix.isNotEmpty() -> {
            typedPrefix = typedPrefix.dropLast(1)
            true
        }
        selectedIds.isNotEmpty() -> {
            selectedIds = selectedIds.dropLast(1)
            true
        }
        else -> false
    }

    private data class BadgeKey(
        val matches: List<HintMatch>,
        val cols: Int,
        val cellWidth: Int,
        val cellHeight: Int,
        val textSize: Float,
    )

    private var cachedKey: BadgeKey? = null
    private var cachedBadges: Map<Int, RectF>? = null

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val checkPath = Path()
    private val scratchRect = RectF()

    internal fun badgeRect(
        first: HintCellSpan,
        label: String,
        cols: Int,
        cellWidth: Int,
        cellHeight: Int,
        density: Float,
        badgeHeight: Float,
        hPad: Float,
        occupied: Array<BooleanArray>,
        isBlankCell: (row: Int, col: Int) -> Boolean,
    ): RectF {
        val textWidth = badgeTextPaint.measureText(label)
        val width = maxOf(cellWidth.toFloat(), textWidth + 2f * hPad)
        val cellsNeeded = ceil((width + 2f * density) / cellWidth).toInt().coerceAtLeast(1)
        val leftStartCol = first.startCol - cellsNeeded
        val canPlaceLeft = first.row in occupied.indices &&
            leftStartCol >= 0 &&
            (leftStartCol until first.startCol).all { col ->
                col < occupied[first.row].size && !occupied[first.row][col] && isBlankCell(first.row, col)
            }
        val rawLeft = if (canPlaceLeft) {
            val rowOcc = occupied[first.row]
            for (c in leftStartCol until first.startCol) rowOcc[c] = true
            first.startCol * cellWidth - width - 2f * density
        } else {
            (first.startCol * cellWidth).toFloat()
        }
        val maxLeft = (cols * cellWidth - width).coerceAtLeast(0f)
        val left = rawLeft.coerceIn(0f, maxLeft)
        val top = first.row * cellHeight + (cellHeight - badgeHeight) / 2f
        return RectF(left, top, left + width, top + badgeHeight)
    }

    internal fun badges(
        cols: Int,
        rowCount: Int,
        cellWidth: Int,
        cellHeight: Int,
        density: Float,
        boldTypeface: Typeface,
        baseTextSize: Float,
        isBlankCell: (row: Int, col: Int) -> Boolean,
    ): Map<Int, RectF> {
        val current = matches
        val badgeTextSize = baseTextSize * 0.85f
        val key = BadgeKey(current, cols, cellWidth, cellHeight, badgeTextSize)
        cachedBadges?.takeIf { cachedKey == key }?.let { return it }

        badgeTextPaint.typeface = boldTypeface
        badgeTextPaint.textSize = badgeTextSize

        val occupied = Array(rowCount.coerceAtLeast(1)) { BooleanArray(cols.coerceAtLeast(1)) }
        for (match in current) {
            for (span in match.spans) {
                if (span.row in occupied.indices) {
                    val rowOcc = occupied[span.row]
                    for (c in span.startCol.coerceAtLeast(0)..span.endCol.coerceAtMost(rowOcc.lastIndex)) {
                        rowOcc[c] = true
                    }
                }
            }
        }

        val hPad = 4f * density
        val badgeHeight = (cellHeight - 2f * density).coerceAtLeast(badgeTextSize + 2f * density)
        val map = HashMap<Int, RectF>(current.size)
        for (match in current) {
            val first = match.spans.firstOrNull() ?: continue
            map[match.id] = badgeRect(
                first, match.label, cols, cellWidth, cellHeight, density, badgeHeight, hPad, occupied, isBlankCell,
            )
        }
        cachedKey = key
        cachedBadges = map
        return map
    }

    fun draw(
        canvas: Canvas,
        cols: Int,
        rowCount: Int,
        cellWidth: Int,
        cellHeight: Int,
        density: Float,
        boldTypeface: Typeface,
        baseTextSize: Float,
        terminalBg: Int = 0xFF101318.toInt(),
        isBlankCell: (row: Int, col: Int) -> Boolean,
    ) {
        val current = matches
        if (current.isEmpty() || cols <= 0) return
        val badgeMap = badges(cols, rowCount, cellWidth, cellHeight, density, boldTypeface, baseTextSize, isBlankCell)
        val selectedSet = selectedIds.toHashSet()
        val prefix = typedPrefix
        val corner = 4f * density
        val lightBg = Color(terminalBg or 0xFF000000.toInt()).luminance() >= 0.5f
        val accentRgb = accent and 0x00FFFFFF
        val accentInkRgb = if (lightBg) {
            Color.Black.copy(alpha = 0.45f)
                .compositeOver(Color(accent or 0xFF000000.toInt()))
                .toArgb() and 0x00FFFFFF
        } else {
            accentRgb
        }

        badgeTextPaint.typeface = boldTypeface
        badgeTextPaint.textSize = baseTextSize * 0.85f
        strokePaint.strokeWidth = 1f * density
        checkPaint.strokeWidth = 2f * density

        for (match in current) {
            val isSelected = match.id in selectedSet
            val dimmed = prefix.isNotEmpty() && !match.label.startsWith(prefix)
            val fillAlpha = when {
                isSelected && dimmed -> 0x1E
                isSelected -> 0x42
                dimmed -> 0x0A
                else -> 0x1C
            }
            boxPaint.color = (fillAlpha shl 24) or (if (lightBg) accentInkRgb else accentRgb)
            strokePaint.color = ((if (dimmed) 0x38 else 0xB3) shl 24) or accentInkRgb

            for (span in match.spans) {
                scratchRect.set(
                    (span.startCol * cellWidth).toFloat(),
                    (span.row * cellHeight).toFloat(),
                    ((span.endCol + 1) * cellWidth).toFloat(),
                    ((span.row + 1) * cellHeight).toFloat(),
                )
                canvas.drawRoundRect(scratchRect, corner, corner, boxPaint)
                if (isSelected) {
                    canvas.drawRoundRect(scratchRect, corner, corner, strokePaint)
                }
            }

            if (isSelected) {
                val last = match.spans.last()
                val checkSize = (10f * density).coerceAtMost(cellHeight * 0.65f)
                val maxRight = cols * cellWidth.toFloat()
                val rawLeft = (last.endCol + 1) * cellWidth + 3f * density
                val cx = if (rawLeft + checkSize <= maxRight) rawLeft else (maxRight - checkSize - 2f * density)
                val cy = last.row * cellHeight + cellHeight / 2f
                if (rawLeft + checkSize > maxRight) {
                    boxPaint.color = (0xCC shl 24) or (terminalBg and 0x00FFFFFF)
                    scratchRect.set(
                        cx - 2f * density,
                        cy - checkSize * 0.65f,
                        cx + checkSize + 2f * density,
                        cy + checkSize * 0.65f,
                    )
                    canvas.drawRoundRect(scratchRect, corner * 0.75f, corner * 0.75f, boxPaint)
                }
                checkPaint.color = ((if (dimmed) 0x66 else 0xFF) shl 24) or accentInkRgb
                checkPath.reset()
                checkPath.moveTo(cx, cy + checkSize * 0.04f)
                checkPath.lineTo(cx + checkSize * 0.36f, cy + checkSize * 0.38f)
                checkPath.lineTo(cx + checkSize, cy - checkSize * 0.34f)
                canvas.drawPath(checkPath, checkPaint)
            }
        }

        val textMetrics = badgeTextPaint.fontMetrics
        for (match in current) {
            val rect = badgeMap[match.id] ?: continue
            val isSelected = match.id in selectedSet
            val dimmed = prefix.isNotEmpty() && !match.label.startsWith(prefix)
            val badgeAlpha = if (dimmed) 0x45 else 0xFF
            val badgeRgb = if (isSelected) accentRgb else 0xF3E28A
            boxPaint.color = (badgeAlpha shl 24) or badgeRgb
            canvas.drawRoundRect(rect, corner, corner, boxPaint)
            if (lightBg) {
                val borderRgb = if (isSelected) accentInkRgb else 0x1A1A1F
                val borderAlpha = when {
                    dimmed -> 0x20
                    isSelected -> 0x88
                    else -> 0x3D
                }
                strokePaint.color = (borderAlpha shl 24) or borderRgb
                canvas.drawRoundRect(rect, corner, corner, strokePaint)
            }

            val label = match.label
            val totalTextWidth = badgeTextPaint.measureText(label)
            val textX = rect.centerX() - totalTextWidth / 2f
            val textY = rect.centerY() - (textMetrics.ascent + textMetrics.descent) / 2f
            if (prefix.isNotEmpty() && !dimmed && label.length > prefix.length) {
                val prefixText = label.substring(0, prefix.length)
                val restText = label.substring(prefix.length)
                badgeTextPaint.color = 0x7A1A1A1F
                canvas.drawText(prefixText, textX, textY, badgeTextPaint)
                val prefixWidth = badgeTextPaint.measureText(prefixText)
                badgeTextPaint.color = 0xFF1A1A1F.toInt()
                canvas.drawText(restText, textX + prefixWidth, textY, badgeTextPaint)
            } else {
                badgeTextPaint.color = ((if (dimmed) 0x55 else 0xFF) shl 24) or 0x1A1A1F
                canvas.drawText(label, textX, textY, badgeTextPaint)
            }
        }
    }

    fun hitTest(
        gx: Float,
        gy: Float,
        cols: Int,
        rowCount: Int,
        cellWidth: Int,
        cellHeight: Int,
        density: Float,
        boldTypeface: Typeface,
        baseTextSize: Float,
        isBlankCell: (row: Int, col: Int) -> Boolean,
    ): HintMatch? {
        val current = matches
        if (current.isEmpty() || cols <= 0) return null
        val badgeMap = badges(cols, rowCount, cellWidth, cellHeight, density, boldTypeface, baseTextSize, isBlankCell)
        val reversed = current.asReversed()

        for (match in reversed) {
            val rect = badgeMap[match.id] ?: continue
            if (gx >= rect.left && gx <= rect.right && gy >= rect.top && gy <= rect.bottom) return match
        }
        for (match in reversed) {
            for (span in match.spans) {
                val l = (span.startCol * cellWidth).toFloat()
                val r = ((span.endCol + 1) * cellWidth).toFloat()
                val t = (span.row * cellHeight).toFloat()
                val b = ((span.row + 1) * cellHeight).toFloat()
                if (gx >= l && gx <= r && gy >= t && gy <= b) return match
            }
        }

        val padX = 12f * density
        val padY = maxOf(10f * density, (48f * density - cellHeight) / 2f)
        var best: HintMatch? = null
        var bestDistSq = Float.POSITIVE_INFINITY

        fun checkRect(match: HintMatch, l: Float, t: Float, r: Float, b: Float) {
            val dx = maxOf(0f, l - gx, gx - r)
            val dy = maxOf(0f, t - gy, gy - b)
            if (dx <= padX && dy <= padY) {
                val distSq = dx * dx + dy * dy
                if (distSq < bestDistSq) {
                    bestDistSq = distSq
                    best = match
                }
            }
        }

        for (match in reversed) {
            badgeMap[match.id]?.let { rect -> checkRect(match, rect.left, rect.top, rect.right, rect.bottom) }
            for (span in match.spans) {
                checkRect(
                    match,
                    (span.startCol * cellWidth).toFloat(),
                    (span.row * cellHeight).toFloat(),
                    ((span.endCol + 1) * cellWidth).toFloat(),
                    ((span.row + 1) * cellHeight).toFloat(),
                )
            }
        }
        return best
    }

    private companion object {
        fun computeAllCategories(lines: List<HintLine>): Map<HintCategory, List<HintMatch>> =
            HintCategory.entries.associateWith { cat -> extractHints(lines, cat) }
    }
}
