package cc.unitmesh.autodev.agent

// Completed containers are projected once, so a platform can share them across
// previews without walking the whole document or serializing the growing text.
internal class ProxyArguments(
    private val sharedStrings: Boolean = false,
    private val objectValue: (Map<String, Any?>) -> Any = { it },
    private val arrayValue: (List<Any?>) -> Any = { it },
) {
    private object Missing

    private class Frame(array: Boolean) {
        val items = if (array) mutableListOf<Any?>() else null
        val fields = if (array) null else mutableMapOf<String, Any?>()
        var key: String? = null
        val needsKey get() = fields != null && key == null
        val size get() = items?.size ?: fields!!.size
    }

    private val stack = mutableListOf<Frame>()
    private var preview = objectValue(emptyMap())
    private var done = false
    private var openCost = 0
    private var credit = 0.0
    private var quoted = false
    private var escape = ""
    private var token = StringBuilder()

    fun append(delta: String): Any {
        if (done || delta.isEmpty()) return preview
        credit += 256 + 8.0 * delta.length
        var i = 0
        while (i < delta.length && !done) {
            val c = delta[i++]
            if (quoted) {
                if (escape.isNotEmpty() && consumeEscape(c)) continue
                when (c) {
                    '\\' -> escape = "\\"
                    '"' -> {
                        quoted = false
                        val frame = stack.lastOrNull()
                        if (frame != null && frame.needsKey) frame.key = takeToken()
                        else finishValue(takeToken())
                    }
                    else -> {
                        val start = i - 1
                        while (i < delta.length && delta[i] != '"' && delta[i] != '\\') i++
                        token.appendRange(delta, start, i)
                    }
                }
                continue
            }
            if (c !in " \t\r\n,:{}[]\"") {
                token.append(c)
                continue
            }
            if (token.isNotEmpty()) {
                finishValue(scalar(takeToken(), pending = false))
                if (done) break
            }
            when (c) {
                '"' -> quoted = true
                '{', '[' -> {
                    stack.add(Frame(c == '['))
                    openCost++
                }
                '}', ']' -> if (stack.isNotEmpty()) {
                    val frame = stack.removeAt(stack.lastIndex)
                    openCost -= frame.size + 1
                    if (stack.isEmpty()) {
                        if (frame.fields != null) preview = objectValue(frame.fields)
                        done = true
                    } else {
                        finishValue(frame.items?.let(arrayValue) ?: objectValue(frame.fields!!))
                    }
                }
                ',' -> stack.lastOrNull()?.key = null
            }
        }
        if (stack.firstOrNull()?.fields == null) return preview

        // Limit cumulative copying for wide arrays and deep nesting. Closing
        // the root always publishes its final value, regardless of credit.
        val stringValue = quoted && !stack.last().needsKey
        val cost = openCost + stack.size + if (stringValue && !sharedStrings) token.length else 0
        if (credit < cost) return preview
        credit -= cost
        var child: Any? = when {
            stringValue -> token.toString()
            !quoted && token.length in 1..64 -> scalar(token.toString(), pending = true)
            else -> Missing
        }
        for (index in stack.indices.reversed()) {
            val frame = stack[index]
            val key = frame.key
            child = if (frame.items != null) {
                val items = frame.items.toMutableList()
                if (child !== Missing) items.add(child)
                arrayValue(items)
            } else {
                val fields = frame.fields!!.toMutableMap()
                if (key != null && child !== Missing) fields[key] = child
                objectValue(fields)
            }
        }
        preview = child!!
        return preview
    }

    private fun finishValue(value: Any?) {
        val frame = stack.lastOrNull()
        if (frame == null) {
            done = value !== Missing
            return
        }
        val before = frame.size
        if (value !== Missing) {
            if (frame.items != null) frame.items.add(value)
            else frame.key?.let { frame.fields!![it] = value }
        }
        frame.key = null
        openCost += frame.size - before
    }

    private fun takeToken(): String {
        val result = token.toString()
        token = StringBuilder()
        return result
    }

    // Hold incomplete escapes across chunks. Invalid ones remain literal.
    private fun consumeEscape(c: Char): Boolean {
        if (escape == "\\") {
            when (c) {
                'u' -> {
                    escape = "\\u"
                    return true
                }
                '"', '\\', '/' -> token.append(c)
                'b' -> token.append('\b')
                'f' -> token.append('\u000c')
                'n' -> token.append('\n')
                'r' -> token.append('\r')
                't' -> token.append('\t')
                else -> {
                    token.append('\\')
                    escape = ""
                    return false
                }
            }
        } else if (c in "0123456789abcdefABCDEF") {
            escape += c
            if (escape.length < 6) return true
            token.append(escape.substring(2).toInt(16).toChar())
        } else {
            token.append(escape)
            escape = ""
            return false
        }
        escape = ""
        return true
    }

    private fun scalar(text: String, pending: Boolean): Any? {
        if (text == "true" || pending && "true".startsWith(text)) return true
        if (text == "false" || pending && "false".startsWith(text)) return false
        if (text == "null" || pending && "null".startsWith(text)) return null
        var end = text.length
        if (pending) {
            val exponent = if (text.last() in "+-") end - 2 else end - 1
            if (exponent >= 0 && text[exponent] in "eE") end = exponent
        }
        val number = text.substring(0, end)
        return if (NUMBER.matches(number)) number.toDoubleOrNull() ?: Missing else Missing
    }

    private companion object {
        val NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")
    }
}
