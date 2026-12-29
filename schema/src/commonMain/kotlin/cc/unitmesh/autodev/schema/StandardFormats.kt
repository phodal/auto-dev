package cc.unitmesh.autodev.schema

// RFC 3339 / RFC 6901 / RFC 4122 / ECMA-262 format checks used by JSON Schema.
// Parsers walk ASCII code units so JVM, JS, Wasm, Android, and iOS agree.

private val monthDays = intArrayOf(0, 31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)

private fun Char.asciiDigit(): Boolean = this in '0'..'9'

private fun Char.asciiHex(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun Char.fragmentChar(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' ||
        this == '_' || this == '-' || this == '.' || this == '!' || this == '$' ||
        this == '&' || this == '\'' || this == '(' || this == ')' || this == '*' ||
        this == '+' || this == ',' || this == ';' || this == ':' || this == '=' || this == '@'

private fun String.asciiInt(start: Int, len: Int): Int {
    var n = 0
    for (i in start until start + len) {
        val c = this[i]
        if (!c.asciiDigit()) return -1
        n = n * 10 + (c - '0')
    }
    return n
}

private fun leapYear(year: Int): Boolean =
    year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

private fun isDate(value: String): Boolean {
    if (value.length != 10 || value[4] != '-' || value[7] != '-') return false
    val year = value.asciiInt(0, 4)
    val month = value.asciiInt(5, 2)
    val day = value.asciiInt(8, 2)
    if (year < 0 || month !in 1..12 || day < 1) return false
    val max = if (month == 2 && leapYear(year)) 29 else monthDays[month]
    return day <= max
}

private fun isTime(value: String): Boolean {
    if (value.length < 9 || value[2] != ':' || value[5] != ':') return false
    val hour = value.asciiInt(0, 2)
    val minute = value.asciiInt(3, 2)
    val second = value.asciiInt(6, 2)
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) return false
    var i = 8
    if (i < value.length && value[i] == '.') {
        i++
        val start = i
        while (i < value.length && value[i].asciiDigit()) i++
        if (i == start) return false
    }
    if (i >= value.length) return false
    var sign = 1
    var tzHour = 0
    var tzMinute = 0
    when (value[i]) {
        'Z', 'z' -> if (i != value.lastIndex) return false
        '+', '-' -> {
            sign = if (value[i] == '-') -1 else 1
            if (i + 6 != value.length || value[i + 3] != ':') return false
            tzHour = value.asciiInt(i + 1, 2)
            tzMinute = value.asciiInt(i + 4, 2)
            if (tzHour !in 0..23 || tzMinute !in 0..59) return false
        }
        else -> return false
    }
    if (second < 60) return true
    // Leap second is valid only when the instant is 23:59:60 UTC.
    val utcMinute = hour * 60 + minute - sign * (tzHour * 60 + tzMinute)
    return ((utcMinute % 1440) + 1440) % 1440 == 1439
}

private fun isDateTime(value: String): Boolean {
    var split = -1
    for (i in value.indices) {
        val c = value[i]
        if (c == 'T' || c == 't') {
            if (split >= 0) return false
            split = i
        }
    }
    return split >= 0 && isDate(value.substring(0, split)) && isTime(value.substring(split + 1))
}

private class Cursor(val text: String) {
    var i = 0
    fun done(): Boolean = i == text.length
    fun peek(): Char? = if (i < text.length) text[i] else null
    fun digits(): Boolean {
        val start = i
        while (i < text.length && text[i].asciiDigit()) i++
        return i > start
    }
    fun unit(mark: Char): Boolean {
        val save = i
        if (digits() && peek() == mark) {
            i++
            return true
        }
        i = save
        return false
    }
}

private fun durationTime(cur: Cursor): Boolean {
    val hours = cur.unit('H')
    val minutes = cur.unit('M')
    val seconds = cur.unit('S')
    if (hours) return minutes || !seconds
    if (minutes) return true
    return seconds && cur.done()
}

private fun isDuration(value: String): Boolean {
    if (value.isEmpty() || value[0] != 'P') return false
    val cur = Cursor(value)
    cur.i = 1
    if (cur.unit('W')) return cur.done()
    val years = cur.unit('Y')
    val months = cur.unit('M')
    val days = cur.unit('D')
    val date = when {
        years -> !days || months
        months || days -> true
        else -> false
    }
    if (date) {
        if (cur.done()) return true
        if (cur.peek() != 'T') return false
        cur.i++
        return durationTime(cur) && cur.done()
    }
    if (years || months || days) return false
    if (cur.peek() != 'T') return false
    cur.i++
    return durationTime(cur) && cur.done()
}

private fun isUuid(value: String): Boolean {
    if (value.length != 36) return false
    for (i in 0 until 36) {
        val dash = i == 8 || i == 13 || i == 18 || i == 23
        if (dash) {
            if (value[i] != '-') return false
        } else if (!value[i].asciiHex()) return false
    }
    return true
}

private fun jsonPointerTokens(value: String, start: Int, fragment: Boolean): Boolean {
    var i = start
    if (i == value.length) return start == 0
    if (value[i] != '/') return false
    while (i < value.length) {
        if (value[i] != '/') return false
        i++
        while (i < value.length && value[i] != '/') {
            val c = value[i]
            when {
                c == '~' -> {
                    if (i + 1 >= value.length || (value[i + 1] != '0' && value[i + 1] != '1')) return false
                    i += 2
                }
                fragment && c == '%' -> {
                    if (i + 2 >= value.length || !value[i + 1].asciiHex() || !value[i + 2].asciiHex()) return false
                    i += 3
                }
                fragment && !c.fragmentChar() -> return false
                else -> i++
            }
        }
    }
    return true
}

private fun isJsonPointer(value: String): Boolean =
    value.isEmpty() || jsonPointerTokens(value, 0, fragment = false)

private fun isRelativeJsonPointer(value: String): Boolean {
    if (value.isEmpty() || !value[0].asciiDigit()) return false
    var i = 1
    if (value[0] == '0') {
        if (i < value.length && value[i].asciiDigit()) return false
    } else {
        while (i < value.length && value[i].asciiDigit()) i++
    }
    if (i == value.length) return true
    if (value[i] == '#') return i == value.lastIndex
    return jsonPointerTokens(value, i, fragment = false)
}

private fun isJsonPointerUriFragment(value: String): Boolean =
    value.isNotEmpty() && value[0] == '#' &&
        (value.length == 1 || jsonPointerTokens(value, 1, fragment = true))

// Host Regex is not ECMA-262 unicode mode. JS should inject RegExp(pattern, "u").
private fun isRegex(value: String): Boolean = runCatching { Regex(value) }.isSuccess

internal fun matchesStandardFormat(name: String, value: String): Boolean = when (name) {
    "date" -> isDate(value)
    "date-time" -> isDateTime(value)
    "time" -> isTime(value)
    "duration" -> isDuration(value)
    "uuid" -> isUuid(value)
    "json-pointer" -> isJsonPointer(value)
    "json-pointer-uri-fragment" -> isJsonPointerUriFragment(value)
    "relative-json-pointer" -> isRelativeJsonPointer(value)
    "regex" -> isRegex(value)
    else -> false
}
