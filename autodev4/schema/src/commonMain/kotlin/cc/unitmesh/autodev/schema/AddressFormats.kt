package cc.unitmesh.autodev.schema

// Address and name formats used by JSON Schema. Parsing is local and bounded.

internal fun matchesAddressFormat(name: String, value: String): Boolean = when (name) {
    "email" -> isMailbox(value, idn = false)
    "idn-email" -> isMailbox(value, idn = true)
    "hostname" -> isHostname(value)
    "idn-hostname" -> isIdnHostname(value)
    "ipv4" -> isIpv4(value)
    "ipv6" -> isIpv6(value)
    else -> false
}

private fun isIpv4(value: String): Boolean {
    var start = 0
    var parts = 0
    var i = 0
    while (i <= value.length) {
        if (i == value.length || value[i] == '.') {
            if (!isDecByte(value, start, i)) return false
            parts++
            start = i + 1
        } else if (value[i] !in '0'..'9') {
            return false
        }
        i++
    }
    return parts == 4
}

private fun isDecByte(value: String, start: Int, end: Int): Boolean {
    val len = end - start
    if (len !in 1..3) return false
    if (len > 1 && value[start] == '0') return false
    var n = 0
    var i = start
    while (i < end) {
        n = n * 10 + (value[i] - '0')
        i++
    }
    return n <= 255
}

internal fun isIpv6(value: String): Boolean {
    // Six hextets plus a dotted IPv4 tail take at most 45 characters.
    if (value.isEmpty() || value.length > 45 || ':' !in value) return false
    val compress = value.indexOf("::")
    if (compress != value.lastIndexOf("::")) return false
    if (value.startsWith(':') && compress != 0) return false
    if (value.endsWith(':') && compress != value.length - 2) return false
    val left = if (compress < 0) value else value.substring(0, compress)
    val right = if (compress < 0) "" else value.substring(compress + 2)
    val leftCount = countIpv6Side(left, allowIpv4 = compress < 0) ?: return false
    val rightCount = countIpv6Side(right, allowIpv4 = true) ?: return false
    val total = leftCount + rightCount
    return if (compress < 0) total == 8 else total < 8
}

private fun countIpv6Side(side: String, allowIpv4: Boolean): Int? {
    if (side.isEmpty()) return 0
    var count = 0
    var start = 0
    var i = 0
    var dotted = false
    while (i <= side.length) {
        if (i < side.length && side[i] == '.') dotted = true
        if (i == side.length || side[i] == ':') {
            if (start == i) return null
            if (dotted) {
                if (i != side.length || !allowIpv4 || !isIpv4(side.substring(start, i))) return null
                count += 2
            } else {
                if (!isHexGroup(side, start, i)) return null
                count++
            }
            if (count > 8) return null
            start = i + 1
            dotted = false
        }
        i++
    }
    return count
}

private fun isHexGroup(value: String, start: Int, end: Int): Boolean {
    val len = end - start
    if (len !in 1..4) return false
    var i = start
    while (i < end) {
        val c = value[i]
        if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return false
        i++
    }
    return true
}

private fun isMailbox(value: String, idn: Boolean): Boolean {
    val text = if (idn) composeNfc(value) else value
    if (text.isEmpty()) return false
    val at = mailboxAt(text) ?: return false
    val local = text.substring(0, at)
    val domain = text.substring(at + 1)
    if (local.isEmpty() || domain.isEmpty()) return false
    if (!isMailboxLocal(local, idn)) return false
    return if (idn) isIdnMailDomain(domain) else isAsciiMailDomain(domain)
}

private fun mailboxAt(value: String): Int? {
    if (value[0] == '"') {
        var i = 1
        while (i < value.length) {
            val c = value[i]
            if (c == '\\') {
                if (i + 1 >= value.length) return null
                i += 2
                continue
            }
            if (c == '"') return if (i + 1 < value.length && value[i + 1] == '@') i + 1 else null
            i++
        }
        return null
    }
    val at = value.indexOf('@')
    return if (at <= 0) null else at
}

private fun isMailboxLocal(local: String, idn: Boolean): Boolean {
    if (local[0] == '"') return isQuotedLocal(local, idn)
    if (!idn) {
        var start = 0
        var i = 0
        while (i <= local.length) {
            if (i == local.length || local[i] == '.') {
                if (start == i) return false
                var j = start
                while (j < i) {
                    if (!isLocalAtomChar(local[j], idn = false)) return false
                    j++
                }
                start = i + 1
            }
            i++
        }
        return true
    }
    val cps = codePoints(local) ?: return false
    var start = 0
    var i = 0
    while (i <= cps.size) {
        if (i == cps.size || cps[i] == 0x2e) {
            if (start == i) return false
            var j = start
            while (j < i) {
                if (!isIdnLocalAtom(cps[j])) return false
                j++
            }
            start = i + 1
        }
        i++
    }
    return true
}

private fun isQuotedLocal(local: String, idn: Boolean): Boolean {
    if (local.length < 2 || local.last() != '"') return false
    var i = 1
    val end = local.length - 1
    while (i < end) {
        val c = local[i]
        if (c == '\\') {
            if (i + 1 >= end) return false
            val escaped = local[i + 1]
            if (!idn && escaped.code !in 0x20..0x7e) return false
            i += 2
            continue
        }
        if (c == '"') return false
        i++
    }
    return true
}

private fun isLocalAtomChar(c: Char, idn: Boolean): Boolean {
    if (idn && c.code >= 0x80) return !c.isSurrogate()
    return c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
        c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\'' ||
        c == '*' || c == '+' || c == '/' || c == '=' || c == '?' || c == '^' ||
        c == '_' || c == '`' || c == '{' || c == '|' || c == '}' || c == '~' || c == '-'
}

private fun isIdnLocalAtom(cp: Int): Boolean =
    cp >= 0x80 || (cp <= 0xffff && isLocalAtomChar(cp.toChar(), idn = false))

private fun isAsciiMailDomain(domain: String): Boolean {
    if (domain[0] == '[') return isMailAddressLiteral(domain)
    return splitLabels(domain) { label -> isAsciiMailLabel(label) }
}

private fun isAsciiMailLabel(label: String): Boolean {
    if (label.length !in 1..63) return false
    if (!isAsciiAlnum(label[0]) || !isAsciiAlnum(label.last())) return false
    var i = 1
    while (i < label.lastIndex) {
        val c = label[i]
        if (!isAsciiAlnum(c) && c != '-') return false
        i++
    }
    return true
}

private fun isMailAddressLiteral(domain: String): Boolean {
    if (domain.length < 3 || domain.last() != ']') return false
    val inner = domain.substring(1, domain.lastIndex)
    if (inner.length >= 5 && inner.substring(0, 5).equals("IPv6:", ignoreCase = true)) {
        val addr = inner.substring(5)
        if (addr.isEmpty()) return false
        return addr.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' }
    }
    return isIpv4(inner)
}

private fun isIdnMailDomain(domain: String): Boolean =
    splitLabels(domain) { label -> isIdnMailLabel(label) }

private fun isIdnMailLabel(label: String): Boolean {
    val cps = codePoints(label) ?: return false
    if (cps.isEmpty() || cps.size > 63) return false
    if (!isLetterOrNumber(cps[0]) || !isLetterOrNumber(cps.last())) return false
    var i = 1
    while (i < cps.lastIndex) {
        val cp = cps[i]
        if (!isLetterOrNumber(cp) && cp != 0x2d) return false
        i++
    }
    return true
}

private fun isHostname(value: String): Boolean {
    if (value.isEmpty() || value.length > 253 || value.last() == '.') return false
    return splitLabels(value) { label -> isHostnameLabel(label) }
}

private fun isHostnameLabel(label: String): Boolean {
    if (label.length !in 1..63) return false
    if (isPunyLabel(label)) return true
    return isAsciiHostLabel(label)
}

private fun isAsciiHostLabel(label: String): Boolean {
    if (label[0] == '-' || label.last() == '-') return false
    if (label.length >= 4 && label[2] == '-' && label[3] == '-') return false
    return label.all { isAsciiAlnum(it) || it == '-' }
}

private fun isIdnHostname(value: String): Boolean {
    if (value.isEmpty() || ' ' in value) return false
    val normalized = normalizeIdn(value) ?: return false
    if (normalized.isEmpty() || normalized.length > 253) return false
    val labels = normalized.split('.')
    if (labels.any { it.isEmpty() }) return false
    val bidi = labels.any { hasBidiChars(it) }
    return labels.all { label ->
        label.length in 1..63 && isIdnLabel(label) && (!bidi || satisfiesBidi(labelForBidi(label) ?: return false))
    }
}

private fun isIdnLabel(label: String): Boolean {
    if (isPunyLabel(label)) return true
    val cps = codePoints(label) ?: return false
    return isUnicodeLabel(cps)
}

private fun isPunyLabel(label: String): Boolean {
    if (label.length < 4) return false
    if (!label.substring(0, 4).equals("xn--", ignoreCase = true)) return false
    val body = asciiLower(label.substring(4))
    if (body.isEmpty() || body.lastIndexOf('-') == 0) return false
    val decoded = punyDecode(body) ?: return false
    val cps = codePoints(decoded) ?: return false
    if (cps.none { it >= 0x80 }) return false
    return isUnicodeLabel(cps)
}

private fun isUnicodeLabel(cps: IntArray): Boolean {
    if (cps.isEmpty()) return false
    if (cps.any { it >= 0x80 }) {
        val encoded = punyEncode(cps) ?: return false
        if (encoded.length + 4 > 63) return false
    }
    if (hasRtl(cps) && !satisfiesBidiCps(cps)) return false
    if (cps[0] == 0x2d || cps.last() == 0x2d) return false
    if (cps.size >= 4 && cps[2] == 0x2d && cps[3] == 0x2d) return false
    if (isCombining(cps[0])) return false
    var japanese = false
    var arabicIndic = false
    var extArabicIndic = false
    var i = 0
    while (i < cps.size) {
        val cp = cps[i]
        if (isDisallowed(cp) || !isPermitted(cp)) return false
        if (isJapanese(cp)) japanese = true
        if (cp in 0x0660..0x0669) arabicIndic = true
        if (cp in 0x06f0..0x06f9) extArabicIndic = true
        val prev = if (i > 0) cps[i - 1] else -1
        val next = if (i + 1 < cps.size) cps[i + 1] else -1
        when (cp) {
            0x00b7 -> if (prev != 0x006c || next != 0x006c) return false
            0x0375 -> if (next < 0 || !isGreek(next)) return false
            0x05f3, 0x05f4 -> if (prev < 0 || !isHebrew(prev)) return false
            0x200c -> if (prev < 0 || (prev < 0x80 && !isVirama(prev))) return false
            0x200d -> if (prev < 0 || !isVirama(prev)) return false
        }
        i++
    }
    if (cps.any { it == 0x30fb } && !japanese) return false
    if (arabicIndic && extArabicIndic) return false
    return true
}

private fun normalizeIdn(value: String): String? {
    val mapped = StringBuilder(value.length)
    val cps = codePoints(value) ?: return null
    for (cp in cps) {
        val mappedCp = if (cp in 0xff01..0xff5e) cp - 0xfee0 else cp
        mapped.appendCodePoint(mappedCp)
    }
    val composed = composeNfc(mapped.toString())
    val stripped = StringBuilder(composed.length)
    val composedCps = codePoints(composed) ?: return null
    for (cp in composedCps) {
        if (isIgnored(cp)) continue
        stripped.appendCodePoint(if (isFullStop(cp)) 0x2e else cp)
    }
    return stripped.toString()
}

private fun composeNfc(value: String): String {
    val cps = codePoints(value) ?: return value
    if (cps.isEmpty()) return value
    val out = ArrayList<Int>(cps.size)
    var i = 0
    while (i < cps.size) {
        var cp = cps[i]
        if (i + 1 < cps.size) {
            val hangul = composeHangul(cp, cps[i + 1])
            if (hangul >= 0) {
                cp = hangul
                i++
                if (i + 1 < cps.size) {
                    val trail = composeHangul(cp, cps[i + 1])
                    if (trail >= 0) {
                        cp = trail
                        i++
                    }
                }
                out.add(cp)
                i++
                continue
            }
            val latin = composeLatin(cp, cps[i + 1])
            if (latin >= 0) {
                out.add(latin)
                i += 2
                continue
            }
        }
        out.add(cp)
        i++
    }
    val sb = StringBuilder()
    for (cp in out) sb.appendCodePoint(cp)
    return sb.toString()
}

private fun composeHangul(first: Int, second: Int): Int {
    val lIndex = first - 0x1100
    if (lIndex in 0..18) {
        val vIndex = second - 0x1161
        if (vIndex in 0..20) return 0xac00 + (lIndex * 21 + vIndex) * 28
    }
    val sIndex = first - 0xac00
    if (sIndex in 0 until 11172 && sIndex % 28 == 0) {
        val tIndex = second - 0x11a7
        if (tIndex in 1..27) return first + tIndex
    }
    return -1
}

private fun composeLatin(base: Int, mark: Int): Int {
    var i = 0
    while (i < LATIN_COMPOSE.size) {
        if (LATIN_COMPOSE[i] == base && LATIN_COMPOSE[i + 1] == mark) return LATIN_COMPOSE[i + 2]
        i += 3
    }
    return -1
}

private fun hasBidiChars(label: String): Boolean {
    val text = labelForBidi(label) ?: return false
    val cps = codePoints(text) ?: return false
    return hasRtl(cps)
}

private fun labelForBidi(label: String): String? {
    if (label.length >= 4 && label.substring(0, 4).equals("xn--", ignoreCase = true)) {
        val body = asciiLower(label.substring(4))
        return punyDecode(body)
    }
    return label
}

private fun satisfiesBidi(label: String): Boolean {
    val cps = codePoints(label) ?: return false
    return satisfiesBidiCps(cps)
}

private fun hasRtl(cps: IntArray): Boolean = cps.any {
    val cls = bidiClass(it)
    cls == 'R' || cls == 'A' || cls == 'N'
}

private fun satisfiesBidiCps(cps: IntArray): Boolean {
    if (cps.isEmpty()) return false
    var rtl = false
    var sawEn = false
    var sawAn = false
    var i = 0
    while (i < cps.size) {
        val cls = bidiClass(cps[i])
        if (i == 0) {
            if (cls != 'L' && cls != 'R' && cls != 'A') return false
            rtl = cls == 'R' || cls == 'A'
        }
        if (rtl) {
            if (cls != 'R' && cls != 'A' && cls != 'N' && cls != 'E' &&
                cls != 'O' && cls != 'M'
            ) return false
        } else if (cls != 'L' && cls != 'E' && cls != 'O' && cls != 'M') {
            return false
        }
        if (cls == 'E') sawEn = true
        if (cls == 'N') sawAn = true
        i++
    }
    return !(rtl && sawEn && sawAn)
}

// Approximate bidi classes used by the reference checker: L, R, A=AL, N=AN, E=EN, M=NSM, O=ON.
private fun bidiClass(cp: Int): Char = when {
    cp in 0x30..0x39 || cp in 0x06f0..0x06f9 -> 'E'
    cp in 0x0660..0x0669 -> 'N'
    isNonspacing(cp) -> 'M'
    isHebrew(cp) -> 'R'
    isArabicLetter(cp) -> 'A'
    isLetterCp(cp) -> 'L'
    else -> 'O'
}

private fun isPermitted(cp: Int): Boolean =
    isLetterCp(cp) || cp == 0x2d || cp == 0x2b || cp == 0x2e || cp == 0x2c ||
        cp == 0x3a || cp == 0x2f || isDecimalDigit(cp) || isNonspacing(cp) ||
        isSpacingMark(cp) || isContexto(cp) || isPvalidException(cp)

private fun isLetterOrNumber(cp: Int): Boolean = isLetterCp(cp) || isNumberCp(cp)

private fun isLetterCp(cp: Int): Boolean = when {
    cp <= 0xffff -> cp.toChar().isLetter()
    else -> inRanges(cp, SUPPLEMENTARY_LETTERS)
}

private fun isNumberCp(cp: Int): Boolean = when {
    cp <= 0xffff -> {
        val cat = cp.toChar().category
        cat == CharCategory.DECIMAL_DIGIT_NUMBER ||
            cat == CharCategory.LETTER_NUMBER ||
            cat == CharCategory.OTHER_NUMBER
    }
    else -> inRanges(cp, SUPPLEMENTARY_NUMBERS)
}

private fun isDecimalDigit(cp: Int): Boolean =
    cp <= 0xffff && cp.toChar().category == CharCategory.DECIMAL_DIGIT_NUMBER

private fun isCombining(cp: Int): Boolean =
    isNonspacing(cp) || isSpacingMark(cp) || isEnclosing(cp)

private fun isNonspacing(cp: Int): Boolean =
    cp <= 0xffff && cp.toChar().category == CharCategory.NON_SPACING_MARK

private fun isSpacingMark(cp: Int): Boolean =
    cp <= 0xffff && cp.toChar().category == CharCategory.COMBINING_SPACING_MARK

private fun isEnclosing(cp: Int): Boolean =
    cp <= 0xffff && cp.toChar().category == CharCategory.ENCLOSING_MARK

private fun isAsciiAlnum(c: Char): Boolean =
    c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9'

private fun isIgnored(cp: Int): Boolean =
    cp == 0x00ad || cp == 0x034f || cp in 0x180b..0x180d || cp == 0x200b ||
        cp in 0xfe00..0xfe0f || cp in 0xe0100..0xe01ef

private fun isFullStop(cp: Int): Boolean =
    cp == 0x2e || cp == 0x3002 || cp == 0xff0e || cp == 0xff61

private fun isDisallowed(cp: Int): Boolean =
    cp == 0x0640 || cp == 0x07fa || cp in 0x302e..0x302f ||
        cp in 0x3031..0x3035 || cp == 0x303b

private fun isContexto(cp: Int): Boolean =
    cp == 0x00b7 || cp == 0x0375 || cp == 0x05f3 || cp == 0x05f4 ||
        cp == 0x200c || cp == 0x200d || cp == 0x30fb

private fun isPvalidException(cp: Int): Boolean =
    cp == 0x00df || cp == 0x03c2 || cp == 0x06fd || cp == 0x06fe ||
        cp == 0x0f0b || cp == 0x3007

private fun isVirama(cp: Int): Boolean = cp in VIRAMA

private fun isGreek(cp: Int): Boolean =
    cp in 0x0370..0x03ff || cp in 0x1f00..0x1fff

private fun isHebrew(cp: Int): Boolean =
    cp in 0x0590..0x05ff || cp in 0xfb1d..0xfb4f

private fun isJapanese(cp: Int): Boolean =
    cp in 0x3041..0x3096 || cp in 0x309d..0x309f ||
        cp in 0x30a1..0x30fa || cp in 0x30fc..0x30ff || cp in 0x31f0..0x31ff ||
        cp in 0xff66..0xff9d || cp in 0x2e80..0x2fdf || cp in 0x3400..0x4dbf ||
        cp in 0x4e00..0x9fff || cp in 0xf900..0xfaff || cp in 0x20000..0x2fa1f

private fun isArabicLetter(cp: Int): Boolean =
    cp in 0x0600..0x06ff || cp in 0x0750..0x077f || cp in 0x0870..0x089f ||
        cp in 0x08a0..0x08ff || cp in 0xfb50..0xfdff || cp in 0xfe70..0xfeff ||
        cp in 0x0700..0x074f || cp in 0x0780..0x07bf || cp in 0x0840..0x085f

private fun splitLabels(value: String, check: (String) -> Boolean): Boolean {
    if (value.isEmpty() || value[0] == '.' || value.last() == '.') return false
    var start = 0
    var i = 0
    while (i <= value.length) {
        if (i == value.length || value[i] == '.') {
            if (!check(value.substring(start, i))) return false
            start = i + 1
        }
        i++
    }
    return true
}

private fun asciiLower(value: String): String {
    val sb = StringBuilder(value.length)
    for (c in value) sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
    return sb.toString()
}

private fun codePoints(value: String): IntArray? {
    val out = IntArray(value.length)
    var n = 0
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c.isHighSurrogate()) {
            if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) return null
            out[n++] = 0x10000 + ((c.code - 0xd800) shl 10) + (value[i + 1].code - 0xdc00)
            i += 2
        } else if (c.isLowSurrogate()) {
            return null
        } else {
            out[n++] = c.code
            i++
        }
    }
    return out.copyOf(n)
}

private fun StringBuilder.appendCodePoint(cp: Int) {
    if (cp <= 0xffff) {
        append(cp.toChar())
    } else {
        val v = cp - 0x10000
        append(((v ushr 10) + 0xd800).toChar())
        append(((v and 0x3ff) + 0xdc00).toChar())
    }
}

private fun punyDecode(input: String): String? {
    if (input.length > 63) return null
    val output = ArrayList<Int>(input.length)
    var n = 128
    var i = 0L
    var bias = 72
    val delim = input.lastIndexOf('-')
    if (delim > 0) {
        var j = 0
        while (j < delim) {
            val cp = input[j].code
            if (cp >= 128) return null
            output.add(cp)
            j++
        }
    }
    var inIdx = if (delim < 0) 0 else delim + 1
    while (inIdx < input.length) {
        val oldi = i
        var w = 1L
        var k = 36
        while (true) {
            if (inIdx >= input.length) return null
            val digit = punyDigit(input[inIdx++]) ?: return null
            i += digit * w
            if (i > Int.MAX_VALUE) return null
            val t = when {
                k <= bias -> 1
                k >= bias + 26 -> 26
                else -> k - bias
            }
            if (digit < t) break
            w *= (36 - t)
            if (w > Int.MAX_VALUE) return null
            k += 36
        }
        val outLen = output.size + 1
        bias = punyAdapt((i - oldi).toInt(), outLen, oldi == 0L)
        n += (i / outLen).toInt()
        i %= outLen
        if (n !in 0..0x10ffff || n in 0xd800..0xdfff) return null
        output.add(i.toInt(), n)
        i++
        if (output.size > 256) return null
    }
    val sb = StringBuilder()
    for (cp in output) sb.appendCodePoint(cp)
    return sb.toString()
}

private fun punyEncode(cps: IntArray): String? {
    val result = StringBuilder()
    var basic = 0
    for (cp in cps) {
        if (cp < 128) {
            result.append(cp.toChar())
            basic++
        }
    }
    if (basic > 0) result.append('-')
    var n = 128
    var delta = 0L
    var bias = 72
    var handled = basic
    while (handled < cps.size) {
        var m = Int.MAX_VALUE
        for (cp in cps) if (cp >= n && cp < m) m = cp
        if (m == Int.MAX_VALUE) return null
        delta += (m - n).toLong() * (handled + 1)
        if (delta > Int.MAX_VALUE) return null
        n = m
        for (cp in cps) {
            if (cp < n) {
                delta++
                if (delta > Int.MAX_VALUE) return null
            }
            if (cp == n) {
                var q = delta
                var k = 36
                while (true) {
                    val t = when {
                        k <= bias -> 1
                        k >= bias + 26 -> 26
                        else -> k - bias
                    }
                    if (q < t) break
                    result.append(punyChar(t + ((q - t) % (36 - t)).toInt()))
                    q = (q - t) / (36 - t)
                    k += 36
                }
                result.append(punyChar(q.toInt()))
                bias = punyAdapt(delta.toInt(), handled + 1, handled == basic)
                delta = 0
                handled++
            }
        }
        delta++
        n++
    }
    return result.toString()
}

private fun punyAdapt(delta: Int, numPoints: Int, firstTime: Boolean): Int {
    var d = if (firstTime) delta / 700 else delta / 2
    d += d / numPoints
    var k = 0
    while (d > ((36 - 1) * 26) / 2) {
        d /= 35
        k += 36
    }
    return k + ((36 - 1 + 1) * d) / (d + 38)
}

private fun punyDigit(c: Char): Int? = when (c) {
    in 'a'..'z' -> c - 'a'
    in '0'..'9' -> c - '0' + 26
    else -> null
}

private fun punyChar(digit: Int): Char =
    if (digit < 26) ('a' + digit) else ('0' + (digit - 26))

private fun inRanges(cp: Int, ranges: IntArray): Boolean {
    var i = 0
    while (i < ranges.size) {
        if (cp in ranges[i]..ranges[i + 1]) return true
        i += 2
    }
    return false
}

private val VIRAMA = intArrayOf(
    0x094d, 0x09cd, 0x0a4d, 0x0acd, 0x0b4d, 0x0bcd, 0x0c4d, 0x0ccd,
    0x0d3b, 0x0d3c, 0x0d4d, 0x0dca, 0x1b44, 0x1baa, 0x1bab, 0xa9c0,
    0x11046, 0x1107f, 0x110b9, 0x11133, 0x11134, 0x111c0, 0x11235, 0x1134d,
    0x11442, 0x114c2, 0x115bf, 0x1163f, 0x116b6, 0x11c3f, 0x11d44, 0x11d45,
)

// Canonical compositions for Latin letters plus common combining marks.
private val LATIN_COMPOSE = intArrayOf(
    0x41, 0x300, 0xc0, 0x41, 0x301, 0xc1, 0x41, 0x302, 0xc2, 0x41, 0x303, 0xc3,
    0x41, 0x308, 0xc4, 0x41, 0x30a, 0xc5, 0x43, 0x327, 0xc7, 0x45, 0x300, 0xc8,
    0x45, 0x301, 0xc9, 0x45, 0x302, 0xca, 0x45, 0x308, 0xcb, 0x49, 0x300, 0xcc,
    0x49, 0x301, 0xcd, 0x49, 0x302, 0xce, 0x49, 0x308, 0xcf, 0x4e, 0x303, 0xd1,
    0x4f, 0x300, 0xd2, 0x4f, 0x301, 0xd3, 0x4f, 0x302, 0xd4, 0x4f, 0x303, 0xd5,
    0x4f, 0x308, 0xd6, 0x55, 0x300, 0xd9, 0x55, 0x301, 0xda, 0x55, 0x302, 0xdb,
    0x55, 0x308, 0xdc, 0x59, 0x301, 0xdd, 0x61, 0x300, 0xe0, 0x61, 0x301, 0xe1,
    0x61, 0x302, 0xe2, 0x61, 0x303, 0xe3, 0x61, 0x308, 0xe4, 0x61, 0x30a, 0xe5,
    0x63, 0x327, 0xe7, 0x65, 0x300, 0xe8, 0x65, 0x301, 0xe9, 0x65, 0x302, 0xea,
    0x65, 0x308, 0xeb, 0x69, 0x300, 0xec, 0x69, 0x301, 0xed, 0x69, 0x302, 0xee,
    0x69, 0x308, 0xef, 0x6e, 0x303, 0xf1, 0x6f, 0x300, 0xf2, 0x6f, 0x301, 0xf3,
    0x6f, 0x302, 0xf4, 0x6f, 0x303, 0xf5, 0x6f, 0x308, 0xf6, 0x75, 0x300, 0xf9,
    0x75, 0x301, 0xfa, 0x75, 0x302, 0xfb, 0x75, 0x308, 0xfc, 0x79, 0x301, 0xfd,
    0x79, 0x308, 0xff,
)

private val SUPPLEMENTARY_LETTERS = intArrayOf(
    0x10000, 0x1000b, 0x1000d, 0x10026, 0x10028, 0x1003a, 0x1003c, 0x1003d,
    0x1003f, 0x1004d, 0x10050, 0x1005d, 0x10080, 0x100fa, 0x10140, 0x10174,
    0x10280, 0x1029c, 0x102a0, 0x102d0, 0x10300, 0x1031f, 0x1032d, 0x1034a,
    0x10350, 0x10375, 0x10380, 0x1039d, 0x103a0, 0x103c3, 0x103c8, 0x103cf,
    0x10400, 0x1049d, 0x104b0, 0x104d3, 0x104d8, 0x104fb, 0x10500, 0x10527,
    0x10530, 0x10563, 0x10570, 0x1057a, 0x1057c, 0x1058a, 0x1058c, 0x10592,
    0x10594, 0x10595, 0x10597, 0x105a1, 0x105a3, 0x105b1, 0x105b3, 0x105b9,
    0x105bb, 0x105bc, 0x10600, 0x10736, 0x10740, 0x10755, 0x10760, 0x10767,
    0x10780, 0x10785, 0x10787, 0x107b0, 0x107b2, 0x107ba, 0x10800, 0x10805,
    0x10808, 0x10808, 0x1080a, 0x10835, 0x10837, 0x10838, 0x1083c, 0x1083c,
    0x1083f, 0x10855, 0x10860, 0x10876, 0x10880, 0x1089e, 0x108e0, 0x108f2,
    0x108f4, 0x108f5, 0x10900, 0x10915, 0x10920, 0x10939, 0x10980, 0x109b7,
    0x109be, 0x109bf, 0x10a00, 0x10a00, 0x10a10, 0x10a13, 0x10a15, 0x10a17,
    0x10a19, 0x10a35, 0x10a60, 0x10a7c, 0x10a80, 0x10a9c, 0x10ac0, 0x10ac7,
    0x10ac9, 0x10ae4, 0x10b00, 0x10b35, 0x10b40, 0x10b55, 0x10b60, 0x10b72,
    0x10b80, 0x10b91, 0x10c00, 0x10c48, 0x10c80, 0x10cb2, 0x10cc0, 0x10cf2,
    0x10d00, 0x10d23, 0x10e80, 0x10ea9, 0x10eb0, 0x10eb1, 0x10f00, 0x10f1c,
    0x10f27, 0x10f27, 0x10f30, 0x10f45, 0x10f70, 0x10f81, 0x10fb0, 0x10fc4,
    0x10fe0, 0x10ff6, 0x11003, 0x11037, 0x11071, 0x11072, 0x11075, 0x11075,
    0x11083, 0x110af, 0x110d0, 0x110e8, 0x11103, 0x11126, 0x11144, 0x11144,
    0x11147, 0x11147, 0x11150, 0x11172, 0x11176, 0x11176, 0x11183, 0x111b2,
    0x111c1, 0x111c4, 0x111da, 0x111da, 0x111dc, 0x111dc, 0x11200, 0x11211,
    0x11213, 0x1122b, 0x11280, 0x11286, 0x11288, 0x11288, 0x1128a, 0x1128d,
    0x1128f, 0x1129d, 0x1129f, 0x112a8, 0x112b0, 0x112de, 0x11305, 0x1130c,
    0x1130f, 0x11310, 0x11313, 0x11328, 0x1132a, 0x11330, 0x11332, 0x11333,
    0x11335, 0x11339, 0x1133d, 0x1133d, 0x11350, 0x11350, 0x1135d, 0x11361,
    0x11400, 0x11434, 0x11447, 0x1144a, 0x1145f, 0x11461, 0x11480, 0x114af,
    0x114c4, 0x114c5, 0x114c7, 0x114c7, 0x11580, 0x115ae, 0x115d8, 0x115db,
    0x11600, 0x1162f, 0x11644, 0x11644, 0x11680, 0x116aa, 0x116b8, 0x116b8,
    0x11700, 0x1171a, 0x11740, 0x11746, 0x11800, 0x1182b, 0x118a0, 0x118df,
    0x118ff, 0x11906, 0x11909, 0x11909, 0x1190c, 0x11913, 0x11915, 0x11916,
    0x11918, 0x1192f, 0x1193f, 0x1193f, 0x11941, 0x11941, 0x119a0, 0x119a7,
    0x119aa, 0x119d0, 0x119e1, 0x119e1, 0x119e3, 0x119e3, 0x11a00, 0x11a00,
    0x11a0b, 0x11a32, 0x11a3a, 0x11a3a, 0x11a50, 0x11a50, 0x11a5c, 0x11a89,
    0x11a9d, 0x11a9d, 0x11ab0, 0x11af8, 0x11c00, 0x11c08, 0x11c0a, 0x11c2e,
    0x11c40, 0x11c40, 0x11c72, 0x11c8f, 0x11d00, 0x11d06, 0x11d08, 0x11d09,
    0x11d0b, 0x11d30, 0x11d46, 0x11d46, 0x11d60, 0x11d65, 0x11d67, 0x11d68,
    0x11d6a, 0x11d89, 0x11d98, 0x11d98, 0x11ee0, 0x11ef2, 0x11fb0, 0x11fb0,
    0x12000, 0x12399, 0x12480, 0x12543, 0x12f90, 0x12ff0, 0x13000, 0x1342e,
    0x14400, 0x14646, 0x16800, 0x16a38, 0x16a40, 0x16a5e, 0x16a70, 0x16abe,
    0x16ad0, 0x16aed, 0x16b00, 0x16b2f, 0x16b40, 0x16b43, 0x16b63, 0x16b77,
    0x16b7d, 0x16b8f, 0x16e40, 0x16e7f, 0x16f00, 0x16f4a, 0x16f50, 0x16f50,
    0x16f93, 0x16f9f, 0x16fe0, 0x16fe1, 0x16fe3, 0x16fe3, 0x17000, 0x187f7,
    0x18800, 0x18cd5, 0x18d00, 0x18d08, 0x1b000, 0x1b122, 0x1b150, 0x1b152,
    0x1b164, 0x1b167, 0x1b170, 0x1b2fb, 0x1bc00, 0x1bc6a, 0x1bc70, 0x1bc7c,
    0x1bc80, 0x1bc88, 0x1bc90, 0x1bc99, 0x1d400, 0x1d454, 0x1d456, 0x1d49c,
    0x1d49e, 0x1d49f, 0x1d4a2, 0x1d4a2, 0x1d4a5, 0x1d4a6, 0x1d4a9, 0x1d4ac,
    0x1d4ae, 0x1d4b9, 0x1d4bb, 0x1d4bb, 0x1d4bd, 0x1d4c3, 0x1d4c5, 0x1d505,
    0x1d507, 0x1d50a, 0x1d50d, 0x1d514, 0x1d516, 0x1d51c, 0x1d51e, 0x1d539,
    0x1d53b, 0x1d53e, 0x1d540, 0x1d544, 0x1d546, 0x1d546, 0x1d54a, 0x1d550,
    0x1d552, 0x1d6a5, 0x1d6a8, 0x1d6c0, 0x1d6c2, 0x1d6da, 0x1d6dc, 0x1d6fa,
    0x1d6fc, 0x1d714, 0x1d716, 0x1d734, 0x1d736, 0x1d74e, 0x1d750, 0x1d76e,
    0x1d770, 0x1d788, 0x1d78a, 0x1d7a8, 0x1d7aa, 0x1d7c2, 0x1d7c4, 0x1d7cb,
    0x1df00, 0x1df1e, 0x1e000, 0x1e006, 0x1e008, 0x1e018, 0x1e01b, 0x1e021,
    0x1e023, 0x1e024, 0x1e026, 0x1e02a, 0x1e100, 0x1e12c, 0x1e137, 0x1e13d,
    0x1e14e, 0x1e14e, 0x1e290, 0x1e2ad, 0x1e2c0, 0x1e2eb, 0x1e7e0, 0x1e7e6,
    0x1e7e8, 0x1e7eb, 0x1e7ed, 0x1e7ee, 0x1e7f0, 0x1e7fe, 0x1e800, 0x1e8c4,
    0x1e900, 0x1e943, 0x1e94b, 0x1e94b, 0x1ee00, 0x1ee03, 0x1ee05, 0x1ee1f,
    0x1ee21, 0x1ee22, 0x1ee24, 0x1ee24, 0x1ee27, 0x1ee27, 0x1ee29, 0x1ee32,
    0x1ee34, 0x1ee37, 0x1ee39, 0x1ee39, 0x1ee3b, 0x1ee3b, 0x1ee42, 0x1ee42,
    0x1ee47, 0x1ee47, 0x1ee49, 0x1ee49, 0x1ee4b, 0x1ee4b, 0x1ee4d, 0x1ee4f,
    0x1ee51, 0x1ee52, 0x1ee54, 0x1ee54, 0x1ee57, 0x1ee57, 0x1ee59, 0x1ee59,
    0x1ee5b, 0x1ee5b, 0x1ee5d, 0x1ee5d, 0x1ee5f, 0x1ee5f, 0x1ee61, 0x1ee62,
    0x1ee64, 0x1ee64, 0x1ee67, 0x1ee6a, 0x1ee6c, 0x1ee72, 0x1ee74, 0x1ee77,
    0x1ee79, 0x1ee7c, 0x1ee7e, 0x1ee7e, 0x1ee80, 0x1ee89, 0x1ee8b, 0x1ee9b,
    0x1eea1, 0x1eea3, 0x1eea5, 0x1eea9, 0x1eeab, 0x1eebb, 0x20000, 0x2a6df,
    0x2a700, 0x2b739, 0x2b740, 0x2b81d, 0x2b820, 0x2cea1, 0x2ceb0, 0x2ebe0,
    0x2f800, 0x2fa1d, 0x30000, 0x3134a,
)

private val SUPPLEMENTARY_NUMBERS = intArrayOf(
    0x10107, 0x10133, 0x10140, 0x10178, 0x1018a, 0x1018b, 0x102e1, 0x102fb,
    0x10320, 0x10323, 0x10341, 0x10341, 0x1034a, 0x1034a, 0x103d1, 0x103d5,
    0x104a0, 0x104a9, 0x10858, 0x1085f, 0x10879, 0x1087f, 0x108a7, 0x108af,
    0x108fb, 0x108ff, 0x10916, 0x1091b, 0x109bc, 0x109bd, 0x109c0, 0x109cf,
    0x109d2, 0x109ff, 0x10a40, 0x10a48, 0x10a7d, 0x10a7e, 0x10a9d, 0x10a9f,
    0x10aeb, 0x10aef, 0x10b58, 0x10b5f, 0x10b78, 0x10b7f, 0x10ba9, 0x10baf,
    0x10cfa, 0x10cff, 0x10d30, 0x10d39, 0x10e60, 0x10e7e, 0x10f1d, 0x10f26,
    0x10f51, 0x10f54, 0x10fc5, 0x10fcb, 0x11052, 0x1106f, 0x110f0, 0x110f9,
    0x11136, 0x1113f, 0x111d0, 0x111d9, 0x111e1, 0x111f4, 0x112f0, 0x112f9,
    0x11450, 0x11459, 0x114d0, 0x114d9, 0x11650, 0x11659, 0x116c0, 0x116c9,
    0x11730, 0x1173b, 0x118e0, 0x118f2, 0x11950, 0x11959, 0x11c50, 0x11c6c,
    0x11d50, 0x11d59, 0x11da0, 0x11da9, 0x11fc0, 0x11fd4, 0x12400, 0x1246e,
    0x16a60, 0x16a69, 0x16ac0, 0x16ac9, 0x16b50, 0x16b59, 0x16b5b, 0x16b61,
    0x16e80, 0x16e96, 0x1d2e0, 0x1d2f3, 0x1d360, 0x1d378, 0x1d7ce, 0x1d7ff,
    0x1e140, 0x1e149, 0x1e2f0, 0x1e2f9, 0x1e8c7, 0x1e8cf, 0x1e950, 0x1e959,
    0x1ec71, 0x1ecab, 0x1ecad, 0x1ecaf, 0x1ecb1, 0x1ecb4, 0x1ed01, 0x1ed2d,
    0x1ed2f, 0x1ed3d, 0x1f100, 0x1f10c,
)
