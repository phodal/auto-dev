package cc.unitmesh.autodev.coding.resources

// npm semver 7 defaults used by Pi: strict parse, includePrerelease=false.
private const val MAX_SEMVER_LENGTH = 256
private const val MAX_INPUT_SCAN = 4096
private const val MAX_SAFE_INTEGER = 9007199254740991L
private const val MAX_RANGE_SETS = 32
private const val MAX_COMPARATORS = 32

private class Version(
    val major: Long,
    val minor: Long,
    val patch: Long,
    val pre: List<PreId>,
) {
    fun canonical(): String = buildString {
        append(major).append('.').append(minor).append('.').append(patch)
        if (pre.isNotEmpty()) {
            append('-')
            pre.forEachIndexed { index, id ->
                if (index > 0) append('.')
                append(id.text)
            }
        }
    }
}

private class PreId(val text: String, val number: Double?)

private class Comp(val op: String, val version: Version?)

private class XVer(
    val major: Long?,
    val minor: Long?,
    val patch: Long?,
    val pre: List<PreId>,
)

fun satisfiesPackageVersion(version: String, range: String): Boolean {
    val parsed = parseValidVersion(version) ?: return false
    val sets = parseRange(range) ?: return false
    return sets.any { testSet(it, parsed) }
}

fun canonicalPackageRange(range: String): String? {
    val sets = parseRange(range) ?: return null
    val formatted = sets.joinToString("||") { set ->
        set.joinToString(" ") { formatComp(it) }.trim()
    }.trim()
    return formatted.ifEmpty { "*" }
}

fun canonicalPackageVersion(version: String): String? =
    parseValidVersion(version)?.canonical()

fun comparePackageVersions(left: String, right: String): Int? {
    if (left.length > MAX_INPUT_SCAN || right.length > MAX_INPUT_SCAN) return null
    val a = parseValidVersion(left.trim()) ?: return null
    val b = parseValidVersion(right.trim()) ?: return null
    return compareVersions(a, b)
}

private fun parseValidVersion(input: String): Version? {
    if (input.length > MAX_SEMVER_LENGTH) return null
    return parseFullVersion(input.trim(), allowV = true)
}

private fun parseRange(input: String): List<List<Comp>>? {
    if (input.length > MAX_SEMVER_LENGTH) return null
    val raw = collapseSpaces(input.trim())
    val parts = splitOr(raw) ?: return null
    if (parts.size > MAX_RANGE_SETS) return null
    val sets = ArrayList<List<Comp>>(parts.size)
    for (part in parts) {
        val set = parseRangeSet(part) ?: return null
        if (set.isNotEmpty()) sets.add(set)
    }
    return sets.ifEmpty { null }
}

private fun parseRangeSet(part: String): List<Comp>? {
    val hyphen = splitHyphen(part)
    val source = if (hyphen != null) {
        replaceHyphen(hyphen.first, hyphen.second) ?: return null
    } else {
        part
    }
    val tokens = tokenizeRange(source) ?: return null
    if (tokens.size > MAX_COMPARATORS) return null
    val expanded = ArrayList<String>()
    for (token in tokens) {
        val desugared = desugarToken(token) ?: return null
        if (desugared.isEmpty()) {
            expanded.add("")
        } else {
            for (piece in desugared.split(' ')) {
                if (piece.isNotEmpty()) expanded.add(piece)
            }
        }
    }
    if (expanded.size > MAX_COMPARATORS) return null
    val comps = ArrayList<Comp>(expanded.size)
    for (piece in expanded) {
        val comp = parseComparator(piece) ?: return null
        comps.add(normalizeGte0(comp))
    }
    return comps
}

private fun parseComparator(piece: String): Comp? {
    if (piece.isEmpty() || piece == "*") return Comp("", null)
    var i = 0
    val op = readOp(piece, i)
    i += op.length
    val version = parseFullVersion(piece.substring(i), allowV = true) ?: return null
    val normalized = if (op == "=") "" else op
    return Comp(normalized, version)
}

private fun desugarToken(token: String): String? {
    if (token.isEmpty() || token == "*" || token.equals("x", ignoreCase = true)) return ""
    val op = readOp(token, 0)
    val rest = token.substring(op.length)
    if (rest.isEmpty()) return null
    return when (op) {
        "~" -> replaceTilde(rest)
        "^" -> replaceCaret(rest)
        else -> replaceXRange(op, rest)
    }
}

private fun replaceTilde(raw: String): String? {
    val x = parseXVersion(raw) ?: return null
    val major = x.major ?: return ""
    val minor = x.minor
    val patch = x.patch
    return when {
        minor == null -> rangePair(">=$major.0.0", "<${inc(major) ?: return null}.0.0-0")
        patch == null -> rangePair(">=$major.$minor.0", "<$major.${inc(minor) ?: return null}.0-0")
        x.pre.isNotEmpty() -> rangePair(
            ">=$major.$minor.$patch-${formatPre(x.pre)}",
            "<$major.${inc(minor) ?: return null}.0-0",
        )
        else -> rangePair(">=$major.$minor.$patch", "<$major.${inc(minor) ?: return null}.0-0")
    }
}

private fun replaceCaret(raw: String): String? {
    val x = parseXVersion(raw) ?: return null
    val major = x.major ?: return ""
    val minor = x.minor
    val patch = x.patch
    val pre = if (x.pre.isEmpty()) "" else "-${formatPre(x.pre)}"
    return when {
        minor == null -> rangePair(">=$major.0.0", "<${inc(major) ?: return null}.0.0-0")
        patch == null && major == 0L -> rangePair(">=$major.$minor.0", "<$major.${inc(minor) ?: return null}.0-0")
        patch == null -> rangePair(">=$major.$minor.0", "<${inc(major) ?: return null}.0.0-0")
        major == 0L && minor == 0L -> rangePair(
            ">=$major.$minor.$patch$pre",
            "<$major.$minor.${inc(patch) ?: return null}-0",
        )
        major == 0L -> rangePair(
            ">=$major.$minor.$patch$pre",
            "<$major.${inc(minor) ?: return null}.0-0",
        )
        else -> rangePair(">=$major.$minor.$patch$pre", "<${inc(major) ?: return null}.0.0-0")
    }
}

private fun replaceXRange(op: String, raw: String): String? {
    val x = parseXVersion(raw) ?: return null
    val anyX = x.major == null || x.minor == null || x.patch == null
    var gtlt = if (op == "=" && anyX) "" else op
    val major = x.major ?: return if (gtlt == ">" || gtlt == "<") "<0.0.0-0" else ""
    if (gtlt.isNotEmpty() && anyX) {
        var m = x.minor ?: 0L
        var p = x.patch ?: 0L
        var maj = major
        if (gtlt == ">") {
            gtlt = ">="
            if (x.minor == null) {
                maj = inc(major) ?: return null
                m = 0
                p = 0
            } else if (x.patch == null) {
                m = inc(m) ?: return null
                p = 0
            }
        } else if (gtlt == "<=") {
            gtlt = "<"
            if (x.minor == null) {
                maj = inc(major) ?: return null
                m = 0
                p = 0
            } else if (x.patch == null) {
                m = inc(m) ?: return null
                p = 0
            }
        }
        val pre = if (gtlt == "<") "-0" else ""
        return "$gtlt$maj.$m.$p$pre"
    }
    if (x.minor == null) return rangePair(">=$major.0.0", "<${inc(major) ?: return null}.0.0-0")
    if (x.patch == null) return rangePair(">=$major.${x.minor}.0", "<$major.${inc(x.minor) ?: return null}.0-0")
    val version = buildString {
        append(major).append('.').append(x.minor).append('.').append(x.patch)
        if (x.pre.isNotEmpty()) append('-').append(formatPre(x.pre))
    }
    return if (gtlt.isEmpty() || gtlt == "=") version else "$gtlt$version"
}

private fun replaceHyphen(fromRaw: String, toRaw: String): String? {
    val from = parseXVersion(fromRaw) ?: return null
    val to = parseXVersion(toRaw) ?: return null
    val lower = when {
        from.major == null -> ""
        from.minor == null -> ">=${from.major}.0.0"
        from.patch == null -> ">=${from.major}.${from.minor}.0"
        from.pre.isNotEmpty() -> ">=${from.major}.${from.minor}.${from.patch}-${formatPre(from.pre)}"
        else -> ">=${from.major}.${from.minor}.${from.patch}"
    }
    val upper = when {
        to.major == null -> ""
        to.minor == null -> "<${inc(to.major) ?: return null}.0.0-0"
        to.patch == null -> "<${to.major}.${inc(to.minor) ?: return null}.0-0"
        to.pre.isNotEmpty() -> "<=${to.major}.${to.minor}.${to.patch}-${formatPre(to.pre)}"
        else -> "<=${to.major}.${to.minor}.${to.patch}"
    }
    return listOf(lower, upper).filter { it.isNotEmpty() }.joinToString(" ")
}

private fun parseXVersion(raw: String): XVer? {
    var i = 0
    while (i < raw.length && (raw[i] == 'v' || raw[i] == '=' || raw[i] == ' ' || raw[i] == '\t')) i += 1
    if (i >= raw.length) return null
    val major = readXIdent(raw, i) ?: return null
    i = major.second
    if (i == raw.length) return XVer(major.first, null, null, emptyList())
    if (raw[i] != '.') return null
    i += 1
    val minor = readXIdent(raw, i) ?: return null
    i = minor.second
    if (i == raw.length) return XVer(major.first, minor.first, null, emptyList())
    if (raw[i] != '.') return null
    i += 1
    val patch = readXIdent(raw, i) ?: return null
    i = patch.second
    var pre = emptyList<PreId>()
    if (i < raw.length && raw[i] == '-') {
        if (major.first == null || minor.first == null || patch.first == null) return null
        val parsed = readPre(raw, i + 1) ?: return null
        pre = parsed.first
        i = parsed.second
    }
    if (i < raw.length && raw[i] == '+') {
        val next = readBuild(raw, i + 1) ?: return null
        i = next
    }
    if (i != raw.length) return null
    return XVer(major.first, minor.first, patch.first, pre)
}

private fun parseFullVersion(raw: String, allowV: Boolean): Version? {
    if (raw.isEmpty() || raw.length > MAX_SEMVER_LENGTH) return null
    var i = 0
    if (allowV && raw[0] == 'v') i = 1
    val major = readNumber(raw, i) ?: return null
    i = major.second
    if (i >= raw.length || raw[i] != '.') return null
    val minor = readNumber(raw, i + 1) ?: return null
    i = minor.second
    if (i >= raw.length || raw[i] != '.') return null
    val patch = readNumber(raw, i + 1) ?: return null
    i = patch.second
    var pre = emptyList<PreId>()
    if (i < raw.length && raw[i] == '-') {
        val parsed = readPre(raw, i + 1) ?: return null
        pre = parsed.first
        i = parsed.second
    }
    if (i < raw.length && raw[i] == '+') {
        i = readBuild(raw, i + 1) ?: return null
    }
    if (i != raw.length) return null
    return Version(major.first, minor.first, patch.first, pre)
}

private fun readXIdent(s: String, start: Int): Pair<Long?, Int>? {
    if (start >= s.length) return null
    val c = s[start]
    if (c == '*' || c == 'x' || c == 'X') return null to (start + 1)
    val number = readNumber(s, start) ?: return null
    return number.first to number.second
}

private fun readNumber(s: String, start: Int): Pair<Long, Int>? {
    if (start >= s.length || s[start] !in '0'..'9') return null
    if (s[start] == '0') {
        if (start + 1 < s.length && s[start + 1] in '0'..'9') return null
        return 0L to (start + 1)
    }
    var n = 0L
    var i = start
    while (i < s.length && s[i] in '0'..'9') {
        val d = (s[i] - '0').toLong()
        if (n > (MAX_SAFE_INTEGER - d) / 10) return null
        n = n * 10 + d
        i += 1
    }
    return n to i
}

private fun readPre(s: String, start: Int): Pair<List<PreId>, Int>? {
    if (start >= s.length) return null
    val ids = ArrayList<PreId>()
    var i = start
    while (true) {
        val ident = readPreIdent(s, i) ?: return null
        ids.add(ident.first)
        i = ident.second
        if (i >= s.length || s[i] != '.') break
        i += 1
        if (i >= s.length) return null
    }
    return ids to i
}

private fun readPreIdent(s: String, start: Int): Pair<PreId, Int>? {
    if (start >= s.length) return null
    var i = start
    while (i < s.length && isIdentChar(s[i])) i++
    if (i == start) return null
    val text = s.substring(start, i)
    if (text.any { it !in '0'..'9' }) return PreId(text, null) to i
    if (text.length > 1 && text[0] == '0') return null
    // npm compares numeric prerelease identifiers as numbers, without the core version's safe integer cap.
    return PreId(text, text.toDouble()) to i
}

private fun readBuild(s: String, start: Int): Int? {
    if (start >= s.length) return null
    var i = start
    while (true) {
        val begin = i
        while (i < s.length && isIdentChar(s[i])) i += 1
        if (i == begin) return null
        if (i >= s.length || s[i] != '.') break
        i += 1
        if (i >= s.length) return null
    }
    return i
}

private fun testSet(set: List<Comp>, version: Version): Boolean {
    for (comp in set) {
        if (!testComp(comp, version)) return false
    }
    if (version.pre.isEmpty()) return true
    for (comp in set) {
        val allowed = comp.version ?: continue
        if (allowed.pre.isNotEmpty() &&
            allowed.major == version.major &&
            allowed.minor == version.minor &&
            allowed.patch == version.patch
        ) {
            return true
        }
    }
    return false
}

private fun testComp(comp: Comp, version: Version): Boolean {
    val target = comp.version ?: return true
    val cmp = compareVersions(version, target)
    return when (comp.op) {
        "" -> cmp == 0
        ">" -> cmp > 0
        ">=" -> cmp >= 0
        "<" -> cmp < 0
        "<=" -> cmp <= 0
        else -> false
    }
}

private fun compareVersions(left: Version, right: Version): Int {
    compareNumbers(left.major, right.major).let { if (it != 0) return it }
    compareNumbers(left.minor, right.minor).let { if (it != 0) return it }
    compareNumbers(left.patch, right.patch).let { if (it != 0) return it }
    if (left.pre.isEmpty() && right.pre.isEmpty()) return 0
    if (left.pre.isEmpty()) return 1
    if (right.pre.isEmpty()) return -1
    val limit = maxOf(left.pre.size, right.pre.size)
    for (i in 0 until limit) {
        val a = left.pre.getOrNull(i) ?: return -1
        val b = right.pre.getOrNull(i) ?: return 1
        val cmp = comparePre(a, b)
        if (cmp != 0) return cmp
    }
    return 0
}

private fun comparePre(left: PreId, right: PreId): Int {
    val a = left.number
    val b = right.number
    return when {
        a != null && b != null -> a.compareTo(b)
        a != null -> -1
        b != null -> 1
        else -> left.text.compareTo(right.text)
    }
}

private fun compareNumbers(left: Long, right: Long): Int = when {
    left < right -> -1
    left > right -> 1
    else -> 0
}

private fun normalizeGte0(comp: Comp): Comp {
    val version = comp.version ?: return comp
    return if (comp.op == ">=" && version.major == 0L && version.minor == 0L &&
        version.patch == 0L && version.pre.isEmpty()
    ) {
        Comp("", null)
    } else {
        comp
    }
}

private fun formatComp(comp: Comp): String {
    val version = comp.version ?: return ""
    val canonical = version.canonical()
    return if (comp.op.isEmpty()) canonical else comp.op + canonical
}

private fun formatPre(pre: List<PreId>): String = pre.joinToString(".") { it.text }

private fun rangePair(lower: String, upper: String): String = "$lower $upper"

private fun inc(value: Long): Long? = if (value >= MAX_SAFE_INTEGER) null else value + 1

private fun readOp(s: String, start: Int): String {
    if (start >= s.length) return ""
    val a = s[start]
    val b = if (start + 1 < s.length) s[start + 1] else 0.toChar()
    return when {
        a == '>' && b == '=' -> ">="
        a == '<' && b == '=' -> "<="
        a == '>' || a == '<' || a == '=' || a == '^' || a == '~' -> a.toString()
        else -> ""
    }
}

private fun tokenizeRange(source: String): List<String>? {
    if (source.isEmpty()) return listOf("")
    val tokens = ArrayList<String>()
    var i = 0
    while (i < source.length) {
        while (i < source.length && source[i] == ' ') i += 1
        if (i >= source.length) break
        val start = i
        val op = readOp(source, i)
        i += op.length
        while (i < source.length && source[i] == ' ') i += 1
        val bodyStart = i
        while (i < source.length && source[i] != ' ') i += 1
        if (bodyStart == i && op.isEmpty()) return null
        if (bodyStart == i) return null
        tokens.add(op + source.substring(bodyStart, i))
        if (tokens.size > MAX_COMPARATORS) return null
        if (start == i) return null
    }
    return tokens.ifEmpty { listOf("") }
}

private fun splitHyphen(part: String): Pair<String, String>? {
    val idx = part.indexOf(" - ")
    if (idx < 0) return null
    if (part.indexOf(" - ", idx + 3) >= 0) return null
    val left = part.substring(0, idx).trim()
    val right = part.substring(idx + 3).trim()
    if (left.isEmpty() || right.isEmpty()) return null
    return left to right
}

private fun splitOr(raw: String): List<String>? {
    if (raw.isEmpty()) return listOf("")
    val parts = ArrayList<String>()
    var start = 0
    var i = 0
    while (i < raw.length) {
        if (raw[i] == '|') {
            if (i + 1 >= raw.length || raw[i + 1] != '|') return null
            parts.add(raw.substring(start, i).trim())
            i += 2
            start = i
            if (parts.size > MAX_RANGE_SETS) return null
        } else {
            i += 1
        }
    }
    parts.add(raw.substring(start).trim())
    return parts
}

private fun collapseSpaces(value: String): String {
    val out = StringBuilder(value.length)
    var space = false
    for (c in value) {
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
            space = out.isNotEmpty()
        } else {
            if (space) out.append(' ')
            out.append(c)
            space = false
        }
    }
    return out.toString()
}

private fun isIdentChar(c: Char): Boolean =
    c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '-'
