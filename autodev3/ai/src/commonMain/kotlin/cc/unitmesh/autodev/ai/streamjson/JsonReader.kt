package cc.unitmesh.autodev.ai.streamjson

import kotlinx.serialization.json.JsonPrimitive

private const val MAX_PATH = 32
private const val MAX_PREVIEW_TOKEN = 64
private const val SPACE = " \t\r\n"
private const val DELIMITERS = SPACE + ",:{}[]\""
private val number = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

// A non-null value sets the path. Otherwise the suffix extends its string.
internal typealias Report<V> = (path: JsonPath, value: V?, suffix: String?) -> Unit

private enum class Phase { FIRST, KEY, COLON, VALUE, COMMA }

// Only finished values enter these collections. The open child is implicit:
// the next array index or the key waiting for a value.
private class Frame<V : Any>(val array: Boolean) {
    val items = if (array) mutableListOf<V>() else null
    val fields = if (array) null else mutableMapOf<String, V>()
    val size get() = items?.size ?: fields!!.size
    var key: String? = null
    var phase = Phase.FIRST

    fun accepts(c: Char): Boolean = when (phase) {
        Phase.FIRST -> array || c == '"'
        Phase.KEY -> c == '"'
        Phase.VALUE -> true
        Phase.COLON, Phase.COMMA -> false
    }

    fun canClose(c: Char) = array == (c == ']') && (phase == Phase.FIRST || phase == Phase.COMMA)

    fun project(values: Values<V>, child: V?): V =
        if (items != null) values.array(items, child) else values.obj(fields!!, key, child)
}

/** An iterative reader. Strict mode checks syntax at the same token boundaries as preview mode. */
internal class JsonReader<V : Any>(private val values: Values<V>, private val strict: Boolean = false) {
    private val stack = mutableListOf<Frame<V>>()
    private var root: V? = null
    private var token = StringBuilder()
    private var quoted = false
    private var escape = ""

    private var members = 0
    private var credit = 0.0
    private var dirty = false
    private var last: V? = null

    fun document(text: String): V {
        read(text)
        if (!quoted && token.isNotEmpty()) endScalar(null, text.length)
        return requireNotNull(root) { "Incomplete JSON at offset " + text.length }
    }

    fun read(text: String, report: Report<V>? = null) {
        if (text.isEmpty()) return
        credit += 256 + 8.0 * text.length
        var i = 0
        while (i < text.length) {
            if (quoted) {
                i = readString(text, i, false, report)
                continue
            }
            val c = text[i]
            if (token.isNotEmpty() && c in DELIMITERS) endScalar(report, i)
            if (root != null) {
                if (!strict) break
                require(c in SPACE) { "Unexpected text after JSON at offset $i" }
                i++
                continue
            }

            val frame = stack.lastOrNull()
            when (c) {
                in SPACE -> i++
                ',' -> {
                    if (strict) require(frame?.phase == Phase.COMMA) { "Unexpected comma at offset $i" }
                    if (frame != null) {
                        frame.key = null
                        frame.phase = if (frame.array) Phase.VALUE else Phase.KEY
                    }
                    i++
                }
                ':' -> {
                    if (strict) require(frame?.phase == Phase.COLON) { "Unexpected colon at offset $i" }
                    if (frame?.phase == Phase.COLON) frame.phase = Phase.VALUE
                    i++
                }
                '}', ']' -> {
                    if (strict) require(frame?.canClose(c) == true) { "Unexpected $c at offset $i" }
                    if (frame != null) {
                        stack.removeAt(stack.lastIndex)
                        members -= frame.size
                        val value = frame.project(values, null)
                        if (stack.size == MAX_PATH) emit(report, value)
                        commit(value)
                        dirty = true
                    }
                    i++
                }
                else -> {
                    if (strict) require(frame == null || frame.accepts(c)) { "Unexpected token at offset $i" }
                    when (c) {
                        '"' -> i = readString(text, i + 1, true, report)
                        '[', '{' -> {
                            val array = c == '['
                            if (report != null && stack.size <= MAX_PATH) {
                                emit(report, if (array) values.array(emptyList()) else values.obj())
                            }
                            stack.add(Frame(array))
                            dirty = true
                            i++
                        }
                        else -> {
                            val start = i
                            while (i < text.length && text[i] !in DELIMITERS) i++
                            token.appendRange(text, start, i)
                            dirty = true
                        }
                    }
                }
            }
        }
    }

    fun snapshot(singlePass: Boolean = false): V? {
        if (!dirty) return last
        val frame = stack.lastOrNull()
        val showToken = frame == null || frame.array || frame.key != null
        // Charge for containers and their entries, and for flattening a growing
        // string on platforms where StringBuilder.toString() copies its buffer.
        val stringCost = if (quoted && showToken && !values.sharedStrings) token.length else 0
        val cost = members + 4.0 * stack.size + stringCost
        if (!singlePass && cost > credit) return last
        credit -= cost

        var child = when {
            root != null -> root
            !showToken -> null
            quoted -> values.string(token.toString())
            token.isNotEmpty() && (singlePass || token.length <= MAX_PREVIEW_TOKEN) ->
                scalar(token.toString(), pending = true)
            else -> null
        }
        for (i in stack.indices.reversed()) child = stack[i].project(values, child)
        last = child
        dirty = false
        return child
    }

    private fun commit(value: V?) {
        val frame = stack.lastOrNull()
        if (frame == null) {
            root = value
        } else {
            val key = frame.key
            if (value != null) {
                if (frame.items != null) {
                    frame.items.add(value)
                    members++
                } else if (key != null && frame.fields!!.put(key, value) == null) {
                    members++
                }
            }
            frame.phase = Phase.COMMA
            frame.key = null
        }
    }

    private fun emit(report: Report<V>?, value: V?, suffix: String? = null) {
        if (report == null || stack.size > MAX_PATH) return
        val path = buildList {
            for (frame in stack) {
                add(if (frame.array) JsonPrimitive(frame.size) else JsonPrimitive(frame.key ?: return))
            }
        }
        report(path, value, suffix)
    }

    private fun endScalar(report: Report<V>?, offset: Int) {
        val value = scalar(token.toString(), pending = false)
        if (strict) require(value != null) { "Invalid JSON value at offset " + (offset - token.length) }
        token = StringBuilder()
        if (value != null) emit(report, value)
        commit(value)
        dirty = true
    }

    private fun scalar(text: String, pending: Boolean): V? {
        when (text.first()) {
            't' -> if (text == "true" || pending && "true".startsWith(text)) return values.scalar("true")
            'f' -> if (text == "false" || pending && "false".startsWith(text)) return values.scalar("false")
            'n' -> if (text == "null" || pending && "null".startsWith(text)) return values.scalar("null")
        }
        var end = text.length
        if (pending) {
            val e = end - if (text.last() in "+-") 2 else 1
            if (e >= 0 && text[e] in "eE") end = e
        }
        val digits = text.substring(0, end)
        return if (number.matches(digits)) values.scalar(digits) else null
    }

    // Decode only this piece. Taking a substring of the accumulated string
    // for each append would repeatedly flatten JS strings.
    private fun readString(text: String, start: Int, opening: Boolean, report: Report<V>?): Int {
        val frame = stack.lastOrNull()
        val key = frame != null && !frame.array && frame.key == null
        val fragment = if (report != null && !key && !opening) StringBuilder() else token
        quoted = true
        var i = start
        while (i < text.length) {
            val c = text[i++]
            if (escape.isNotEmpty() && consumeEscape(c, fragment)) continue
            when (c) {
                '"' -> {
                    quoted = false
                    break
                }
                '\\' -> escape = "\\"
                else -> {
                    val run = i - 1
                    while (i < text.length && text[i] != '"' && text[i] != '\\') i++
                    fragment.appendRange(text, run, i)
                }
            }
        }
        if (!key && (opening || fragment.isNotEmpty())) {
            dirty = true
            if (fragment !== token) {
                val suffix = fragment.toString()
                token.append(suffix)
                emit(report, null, suffix)
            } else if (report != null) {
                emit(report, values.string(token.toString()))
            }
        }
        if (!quoted) {
            val content = token.toString()
            token = StringBuilder()
            if (key) {
                frame.key = content
                frame.phase = Phase.COLON
            } else commit(values.string(content))
        }
        return i
    }

    // On a malformed escape, keep the prefix literally and reconsider c as
    // ordinary input. It may itself close the string or begin another escape.
    private fun consumeEscape(c: Char, out: StringBuilder): Boolean {
        if (escape == "\\") {
            when (c) {
                'u' -> {
                    escape = "\\u"
                    return true
                }
                '"', '\\', '/' -> out.append(c)
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'r' -> out.append('\r')
                'b' -> out.append('\b')
                'f' -> out.append('\u000c')
                else -> {
                    out.append('\\')
                    escape = ""
                    return false
                }
            }
        } else if (c in "0123456789abcdefABCDEF") {
            escape += c
            if (escape.length < 6) return true
            out.append(escape.substring(2).toInt(16).toChar())
        } else {
            out.append(escape)
            escape = ""
            return false
        }
        escape = ""
        return true
    }
}
