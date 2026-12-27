package cc.unitmesh.autodev.schema

// URI, URI-reference, IRI, IRI-reference, URI-template and URL format checks.
internal fun matchesUriFormat(name: String, value: String): Boolean = when (name) {
    "uri" -> parseUri(value)
    "uri-reference" -> parseUriReference(value)
    "iri" -> !hasInvalidIriChars(value) && !badPercent(value) && canParseWhatwg(narrowIpvFuture(value), null)
    "iri-reference" ->
        !hasInvalidIriRefChars(value) && !badPercent(value) && !malformedScheme(value) &&
            canParseWhatwg(value, "http://example.com")
    "uri-template" -> isUriTemplate(value)
    "url" -> canParseWhatwg(value, null)
    else -> false
}

private class Scan(val s: String) {
    var i = 0
    fun eof() = i >= s.length
    fun peek(): Char? = if (eof()) null else s[i]
    fun starts(text: String) = s.startsWith(text, i)
    fun eat(ch: Char): Boolean {
        if (peek() != ch) return false
        i++
        return true
    }
}

private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
private fun isAlpha(c: Char) = c in 'A'..'Z' || c in 'a'..'z'
private fun isDigit(c: Char) = c in '0'..'9'
private fun isUnreserved(c: Char) = isAlpha(c) || isDigit(c) || c == '-' || c == '.' || c == '_' || c == '~'
private fun isSubDelim(c: Char) = c == '!' || c == '$' || c == '&' || c == '\'' || c == '(' || c == ')' ||
    c == '*' || c == '+' || c == ',' || c == ';' || c == '='

private fun pct(sc: Scan): Boolean {
    if (sc.peek() != '%' || sc.i + 2 >= sc.s.length) return false
    if (!isHex(sc.s[sc.i + 1]) || !isHex(sc.s[sc.i + 2])) return false
    sc.i += 3
    return true
}

private fun pchar(sc: Scan): Boolean {
    if (pct(sc)) return true
    val c = sc.peek() ?: return false
    if (isUnreserved(c) || isSubDelim(c) || c == ':' || c == '@') {
        sc.i++
        return true
    }
    return false
}

private fun queryChar(sc: Scan) = pchar(sc) || sc.eat('/') || sc.eat('?')

private fun parseQueryFragment(sc: Scan): Boolean {
    if (sc.eat('?')) while (queryChar(sc)) {
    }
    if (sc.eat('#')) while (queryChar(sc)) {
    }
    return sc.eof()
}

private fun parseScheme(sc: Scan): Boolean {
    val first = sc.peek() ?: return false
    if (!isAlpha(first)) return false
    sc.i++
    while (!sc.eof()) {
        val c = sc.peek()!!
        if (isAlpha(c) || isDigit(c) || c == '+' || c == '-' || c == '.') sc.i++ else break
    }
    return sc.eat(':')
}

private fun looksLikeScheme(value: String): Boolean {
    if (value.isEmpty() || !isAlpha(value[0])) return false
    var i = 1
    while (i < value.length) {
        val c = value[i]
        if (c == ':') return true
        if (!(isAlpha(c) || isDigit(c) || c == '+' || c == '-' || c == '.')) return false
        i++
    }
    return false
}

private fun strictIpv4(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.length in 1..3 && (part.length == 1 || part[0] != '0') &&
            part.all { isDigit(it) } && part.toInt() <= 255
    }
}

private fun hexGroup(value: String) = value.length in 1..4 && value.all { isHex(it) }

private fun parseIpv6(value: String): Boolean {
    if (value.isEmpty() || '%' in value) return false
    var head = value
    var ipv4 = false
    if ('.' in value) {
        val cut = value.lastIndexOf(':')
        if (cut < 0 || !strictIpv4(value.substring(cut + 1))) return false
        head = value.substring(0, cut)
        ipv4 = true
    }
    val need = if (ipv4) 6 else 8
    if ("::" in head) {
        if (head.indexOf("::") != head.lastIndexOf("::")) return false
        val parts = head.split("::")
        val left = if (parts[0].isEmpty()) emptyList() else parts[0].split(':')
        val right = if (parts[1].isEmpty()) emptyList() else parts[1].split(':')
        if (left.any { !hexGroup(it) } || right.any { !hexGroup(it) }) return false
        return left.size + right.size < need
    }
    if (head.startsWith(':') || head.endsWith(':')) return false
    val groups = if (head.isEmpty()) emptyList() else head.split(':')
    return groups.size == need && groups.all { hexGroup(it) }
}

private fun parseIpvFuture(sc: Scan): Boolean {
    val c = sc.peek() ?: return false
    if (c != 'v' && c != 'V') return false
    sc.i++
    var n = 0
    while (sc.peek()?.let { isHex(it) } == true) {
        sc.i++
        n++
    }
    if (n == 0 || !sc.eat('.')) return false
    var m = 0
    while (!sc.eof()) {
        val ch = sc.peek()!!
        if (isUnreserved(ch) || isSubDelim(ch) || ch == ':') {
            sc.i++
            m++
        } else break
    }
    return m > 0
}

private fun parseHost(sc: Scan): Boolean {
    if (sc.eat('[')) {
        val start = sc.i
        if (sc.peek() == 'v' || sc.peek() == 'V') return parseIpvFuture(sc) && sc.eat(']')
        while (!sc.eof() && sc.peek() != ']') sc.i++
        return parseIpv6(sc.s.substring(start, sc.i)) && sc.eat(']')
    }
    while (!sc.eof()) {
        val c = sc.peek()!!
        if (c == ':' || c == '/' || c == '?' || c == '#') break
        if (pct(sc)) continue
        if (isUnreserved(c) || isSubDelim(c)) {
            sc.i++
            continue
        }
        return false
    }
    return true
}

private fun parsePort(sc: Scan): Boolean {
    if (!sc.eat(':')) return true
    while (sc.peek()?.let { isDigit(it) } == true) sc.i++
    return true
}

private fun parseAuthority(sc: Scan): Boolean {
    val mark = sc.i
    var user = true
    while (!sc.eof()) {
        val c = sc.peek()!!
        if (c == '@') break
        if (c == '/' || c == '?' || c == '#') {
            user = false
            break
        }
        if (pct(sc)) continue
        if (isUnreserved(c) || isSubDelim(c) || c == ':') {
            sc.i++
            continue
        }
        user = false
        break
    }
    if (user && sc.peek() == '@') sc.i++ else sc.i = mark
    return parseHost(sc) && parsePort(sc)
}

private fun parseSegment(sc: Scan, nz: Boolean, nc: Boolean): Boolean {
    val start = sc.i
    while (!sc.eof()) {
        if (pct(sc)) continue
        val c = sc.peek()!!
        if (isUnreserved(c) || isSubDelim(c) || c == '@' || (!nc && c == ':')) {
            sc.i++
            continue
        }
        break
    }
    return !nz || sc.i > start
}

private fun parsePathAbempty(sc: Scan): Boolean {
    while (sc.eat('/')) parseSegment(sc, nz = false, nc = false)
    return true
}

private fun parsePathAbsolute(sc: Scan): Boolean {
    if (!sc.eat('/')) return false
    if (parseSegment(sc, nz = true, nc = false)) while (sc.eat('/')) parseSegment(sc, nz = false, nc = false)
    return true
}

private fun parsePathRootless(sc: Scan): Boolean {
    if (!parseSegment(sc, nz = true, nc = false)) return false
    while (sc.eat('/')) parseSegment(sc, nz = false, nc = false)
    return true
}

private fun parsePathNoscheme(sc: Scan): Boolean {
    if (!parseSegment(sc, nz = true, nc = true)) return false
    while (sc.eat('/')) parseSegment(sc, nz = false, nc = false)
    return true
}

private fun parseHier(sc: Scan): Boolean {
    if (sc.starts("//")) {
        sc.i += 2
        return parseAuthority(sc) && parsePathAbempty(sc)
    }
    if (sc.peek() == '/') return parsePathAbsolute(sc)
    if (!sc.eof() && sc.peek() != '?' && sc.peek() != '#') return parsePathRootless(sc)
    return true
}

private fun parseUri(value: String): Boolean {
    val sc = Scan(value)
    return parseScheme(sc) && parseHier(sc) && parseQueryFragment(sc)
}

private fun parseUriReference(value: String): Boolean {
    if (looksLikeScheme(value)) return parseUri(value)
    val sc = Scan(value)
    if (sc.starts("//")) {
        sc.i += 2
        if (!parseAuthority(sc) || !parsePathAbempty(sc)) return false
    } else if (sc.peek() == '/') {
        if (!parsePathAbsolute(sc)) return false
    } else if (!sc.eof() && sc.peek() != '?' && sc.peek() != '#') {
        if (!parsePathNoscheme(sc)) return false
    }
    return parseQueryFragment(sc)
}

private fun isUriTemplate(value: String): Boolean {
    val sc = Scan(value)
    while (!sc.eof()) {
        if (sc.eat('{')) {
            val op = sc.peek()
            if (op != null && op in "+#./;?&=,!@|") sc.i++
            if (!parseVarSpec(sc)) return false
            while (sc.eat(',')) if (!parseVarSpec(sc)) return false
            if (!sc.eat('}')) return false
            continue
        }
        if (pct(sc)) continue
        val cp = codePointAt(value, sc.i) ?: return false
        if (cp <= 0x20 || cp == 0x7f || cp == '"'.code || cp == '<'.code || cp == '>'.code ||
            cp == '%'.code || cp == '\\'.code || cp == '^'.code || cp == '`'.code ||
            cp == '{'.code || cp == '|'.code || cp == '}'.code
        ) return false
        sc.i += if (cp > 0xffff) 2 else 1
    }
    return true
}

private fun parseVarSpec(sc: Scan): Boolean {
    if (!parseVarName(sc)) return false
    if (sc.eat('*')) return true
    if (sc.eat(':')) {
        val c = sc.peek() ?: return false
        if (c !in '1'..'9') return false
        sc.i++
        var n = 1
        while (sc.peek()?.let { isDigit(it) } == true && n < 4) {
            sc.i++
            n++
        }
        if (sc.peek()?.let { isDigit(it) } == true) return false
    }
    return true
}

private fun parseVarName(sc: Scan): Boolean {
    if (!parseVarChar(sc)) return false
    while (sc.eat('.')) if (!parseVarChar(sc)) return false
    return true
}

private fun parseVarChar(sc: Scan): Boolean {
    val start = sc.i
    while (!sc.eof()) {
        if (pct(sc)) continue
        val c = sc.peek()!!
        if (isAlpha(c) || isDigit(c) || c == '_') {
            sc.i++
            continue
        }
        break
    }
    return sc.i > start
}

private fun isSpecial(scheme: String) =
    scheme == "ftp" || scheme == "file" || scheme == "http" || scheme == "https" || scheme == "ws" || scheme == "wss"

private fun isSlash(c: Char?, special: Boolean) = c == '/' || (special && c == '\\')

private data class ParsedUrl(val scheme: String, val host: String?)

private fun preprocessUrl(input: String): String {
    var a = 0
    var b = input.length
    while (a < b && input[a].code <= 0x20) a++
    while (b > a && input[b - 1].code <= 0x20) b--
    val out = StringBuilder(b - a)
    for (i in a until b) {
        val c = input[i]
        if (c != '\t' && c != '\n' && c != '\r') out.append(c)
    }
    return out.toString()
}

private fun codePointAt(text: String, i: Int): Int? {
    val c = text[i]
    if (c.isHighSurrogate()) {
        if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return null
        return 0x10000 + ((c.code - 0xd800) shl 10) + (text[i + 1].code - 0xdc00)
    }
    if (c.isLowSurrogate()) return null
    return c.code
}

private fun hasUnpairedSurrogate(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        if (codePointAt(text, i) == null) return true
        i += if (text[i].isHighSurrogate()) 2 else 1
    }
    return false
}

private fun appendUtf8(out: MutableList<Byte>, cp: Int) {
    when {
        cp <= 0x7f -> out += cp.toByte()
        cp <= 0x7ff -> {
            out += (0xc0 or (cp shr 6)).toByte()
            out += (0x80 or (cp and 0x3f)).toByte()
        }
        cp <= 0xffff -> {
            out += (0xe0 or (cp shr 12)).toByte()
            out += (0x80 or ((cp shr 6) and 0x3f)).toByte()
            out += (0x80 or (cp and 0x3f)).toByte()
        }
        else -> {
            out += (0xf0 or (cp shr 18)).toByte()
            out += (0x80 or ((cp shr 12) and 0x3f)).toByte()
            out += (0x80 or ((cp shr 6) and 0x3f)).toByte()
            out += (0x80 or (cp and 0x3f)).toByte()
        }
    }
}

private fun percentDecodeUtf8(text: String): String? {
    val bytes = ArrayList<Byte>()
    var i = 0
    while (i < text.length) {
        if (text[i] == '%' && i + 2 < text.length && isHex(text[i + 1]) && isHex(text[i + 2])) {
            bytes += text.substring(i + 1, i + 3).toInt(16).toByte()
            i += 3
        } else {
            val cp = codePointAt(text, i) ?: return null
            appendUtf8(bytes, cp)
            i += if (cp > 0xffff) 2 else 1
        }
    }
    return runCatching { bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
}

private fun forbiddenDomain(cp: Int) =
    cp <= 0x20 || cp in 0x7f..0xa0 || cp == 0x23 || cp == 0x25 || cp == 0x2f || cp == 0x3a ||
        cp == 0x3c || cp == 0x3e || cp == 0x3f || cp == 0x40 || cp == 0x5b || cp == 0x5c ||
        cp == 0x5d || cp == 0x5e || cp == 0x7c

private fun forbiddenOpaqueHost(cp: Int) =
    cp == 0x00 || cp == 0x09 || cp == 0x0a || cp == 0x0d || cp == 0x20 || cp == 0x23 ||
        cp == 0x2f || cp == 0x3a || cp == 0x3c || cp == 0x3e || cp == 0x3f || cp == 0x40 ||
        cp == 0x5b || cp == 0x5c || cp == 0x5d || cp == 0x5e || cp == 0x7c

private fun parseIpv4Number(part: String): Long? {
    if (part.isEmpty()) return null
    val n = when {
        part.length >= 2 && part[0] == '0' && (part[1] == 'x' || part[1] == 'X') -> {
            val hex = part.substring(2)
            if (hex.isNotEmpty() && hex.any { !isHex(it) }) return null
            if (hex.isEmpty()) 0L else hex.toLongOrNull(16) ?: return null
        }
        part.length >= 2 && part[0] == '0' -> {
            if (part.any { it !in '0'..'7' }) return null
            part.toLongOrNull(8) ?: return null
        }
        else -> {
            if (part.any { !isDigit(it) }) return null
            part.toLongOrNull() ?: return null
        }
    }
    return if (n > 0xffffffffL) null else n
}

private fun parseWhatwgIpv4(host: String): Boolean {
    var parts = host.split('.')
    if (parts.size > 1 && parts.last().isEmpty()) parts = parts.dropLast(1)
    if (parts.isEmpty() || parts.size > 4) return false
    val nums = parts.map { parseIpv4Number(it) ?: return false }
    if (nums.dropLast(1).any { it > 255 }) return false
    var lastMax = 1L
    repeat(5 - parts.size) { lastMax *= 256 }
    return nums.last() <= lastMax - 1
}

private fun endsInNumber(host: String): Boolean {
    val parts = host.split('.')
    var last = parts.last()
    if (last.isEmpty() && parts.size > 1) last = parts[parts.size - 2]
    if (last.isEmpty()) return false
    if (last.all { isDigit(it) }) return true
    return last.length >= 2 && last[0] == '0' && (last[1] == 'x' || last[1] == 'X') && last.drop(2).all { isHex(it) }
}

private fun parsePortNumber(text: String): Int? {
    if (text.isEmpty()) return 0
    if (text.any { !isDigit(it) }) return null
    val n = text.toLongOrNull() ?: return null
    return if (n > 65535) null else n.toInt()
}

private fun parseUrl(input: String, base: ParsedUrl?): ParsedUrl? {
    val s = preprocessUrl(input)
    var i = 0
    var scheme: String? = null
    if (s.isNotEmpty() && isAlpha(s[0])) {
        var j = 1
        while (j < s.length && (isAlpha(s[j]) || isDigit(s[j]) || s[j] == '+' || s[j] == '-' || s[j] == '.')) j++
        if (j < s.length && s[j] == ':') {
            scheme = s.substring(0, j).lowercase()
            i = j + 1
        }
    }
    if (scheme == null) {
        if (base == null) return null
        return parseRelative(s, base)
    }
    val special = isSpecial(scheme)
    if (special) {
        val two = isSlash(s.getOrNull(i), true) && isSlash(s.getOrNull(i + 1), true)
        if (base != null && base.scheme == scheme && !two) return parseRelative(s.substring(i), base.copy(scheme = scheme))
        if (scheme == "file") {
            if (!two) return ParsedUrl(scheme, "")
            return parseAuthorityAndPath(s, i + 2, scheme, special = true, file = true)
        }
        while (isSlash(s.getOrNull(i), true)) i++
        return parseAuthorityAndPath(s, i, scheme, special = true, file = false)
    }
    if (s.startsWith("//", i)) return parseAuthorityAndPath(s, i + 2, scheme, special = false, file = false)
    return ParsedUrl(scheme, null)
}

private fun parseRelative(s: String, base: ParsedUrl): ParsedUrl? {
    val special = isSpecial(base.scheme)
    if (s.isEmpty() || s[0] == '?' || s[0] == '#') return base
    if (isSlash(s.getOrNull(0), special) && isSlash(s.getOrNull(1), special)) {
        var i = 2
        if (special && base.scheme != "file") while (isSlash(s.getOrNull(i), true)) i++
        return parseAuthorityAndPath(s, i, base.scheme, special, base.scheme == "file")
    }
    return base
}

private fun parseAuthorityAndPath(s: String, start: Int, scheme: String, special: Boolean, file: Boolean): ParsedUrl? {
    var i = start
    while (i < s.length && s[i] != '/' && s[i] != '?' && s[i] != '#' && !(special && s[i] == '\\')) i++
    val authority = s.substring(start, i)
    val at = authority.lastIndexOf('@')
    if (file && at >= 0) return null
    val hostport = if (at >= 0) authority.substring(at + 1) else authority
    var host = hostport
    var port = ""
    var hadPort = false
    if (hostport.startsWith("[")) {
        val end = hostport.indexOf(']')
        if (end < 0) return null
        host = hostport.substring(0, end + 1)
        val rest = hostport.substring(end + 1)
        if (rest.isNotEmpty()) {
            if (!rest.startsWith(":")) return null
            hadPort = true
            port = rest.substring(1)
        }
    } else {
        val colon = hostport.lastIndexOf(':')
        if (colon >= 0) {
            hadPort = true
            host = hostport.substring(0, colon)
            port = hostport.substring(colon + 1)
        }
    }
    if (file && hadPort) return null
    if (hadPort && parsePortNumber(port) == null) return null
    if (!special && host.isEmpty() && (at >= 0 || hadPort)) return null
    if (host.startsWith("[")) {
        if (!host.endsWith("]")) return null
        if (!parseIpv6(host.substring(1, host.length - 1))) return null
    } else if (special) {
        if (!file && host.isEmpty()) return null
        if (hasUnpairedSurrogate(host)) return null
        val decoded = percentDecodeUtf8(host) ?: return null
        if (hasUnpairedSurrogate(decoded)) return null
        var p = 0
        while (p < decoded.length) {
            val cp = codePointAt(decoded, p) ?: return null
            if (forbiddenDomain(cp)) return null
            p += if (cp > 0xffff) 2 else 1
        }
        if (!file && decoded.isEmpty()) return null
        if (endsInNumber(decoded) && !parseWhatwgIpv4(decoded)) return null
    } else if (host.isNotEmpty()) {
        for (ch in host) if (forbiddenOpaqueHost(ch.code)) return null
    }
    return ParsedUrl(scheme, host)
}

private fun canParseWhatwg(value: String, base: String?): Boolean {
    val parsedBase = if (base == null) null else parseUrl(base, null) ?: return false
    return parseUrl(value, parsedBase) != null
}

private fun hasInvalidIriChars(value: String): Boolean {
    for (ch in value) {
        if (ch.code <= 0x20 || ch == '<' || ch == '>' || ch == '^' || ch == '`' ||
            ch == '{' || ch == '|' || ch == '}' || ch == '\\'
        ) return true
    }
    return false
}

private fun hasInvalidIriRefChars(value: String): Boolean {
    for (ch in value) if (ch.code <= 0x20 || ch.code == 0x7f || ch == '\\') return true
    return false
}

private fun badPercent(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        if (value[i] == '%') {
            if (i + 2 >= value.length || !isHex(value[i + 1]) || !isHex(value[i + 2])) return true
        }
        i++
    }
    return false
}

private fun narrowIpvFuture(value: String): String {
    if (value.length >= 2048) return value
    val out = StringBuilder()
    var i = 0
    while (i < value.length) {
        if (value[i] == '[') {
            val end = value.indexOf(']', i + 1)
            if (end > i + 3 && (value[i + 1] == 'v' || value[i + 1] == 'V')) {
                var j = i + 2
                var hex = 0
                while (j < end && isHex(value[j])) {
                    j++
                    hex++
                }
                if (hex > 0 && j + 1 < end && value[j] == '.') {
                    out.append("[::1]")
                    i = end + 1
                    continue
                }
            }
        }
        out.append(value[i])
        i++
    }
    return out.toString()
}

private fun malformedScheme(value: String): Boolean {
    if (value.isEmpty() || !isAlpha(value[0])) return false
    var i = 1
    while (i < value.length) {
        val c = value[i]
        if (c == '/') return i + 1 < value.length && value[i + 1] == '/'
        if (!(isAlpha(c) || isDigit(c) || c == '+' || c == '-' || c == '.')) return false
        i++
    }
    return false
}
