package cc.unitmesh.autodev.coding.shell

private const val ESC = '\u001b'
private const val CSI = '\u009b'
private const val MAX_PENDING = 256

/** ProcessOperations supplies complete Unicode characters, but terminal codes can span writes. */
internal class BashAnsi {
    private var pending = ""

    fun decode(chunk: String, flush: Boolean = false): String {
        val text = pending + chunk
        pending = ""
        return buildString {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c == ESC || c == CSI) {
                    val end = sequenceEnd(text, i)
                    if (end > i) {
                        i = end
                        continue
                    }
                    if (end < 0 && !flush && text.length - i <= MAX_PENDING) {
                        pending = text.substring(i)
                        break
                    }
                } else if (c == '\n' || c == '\t' || (c >= ' ' && c !in '\ufff9'..'\ufffb')) {
                    append(c)
                }
                i++
            }
        }
    }

    // Return the exclusive end, start for malformed escapes, or -1 for an unfinished suffix.
    private fun sequenceEnd(text: String, start: Int): Int {
        var i = start + 1
        if (text[start] == ESC) {
            when (text.getOrNull(i++)) {
                null -> return -1
                ']' -> {
                    while (i < text.length) {
                        when (text[i++]) {
                            '\u0007', '\u009c' -> return i
                            ESC -> {
                                if (text.getOrNull(i) == '\\') return i + 1
                                // Restart at a nested escape instead of rescanning a long malformed title.
                                if (i < text.length) return start
                            }
                        }
                    }
                    return -1
                }
                '[', '(', ')', '#' -> Unit
                else -> return if (text[i - 1] in '0'..'~') i else start
            }
        }
        while (i < text.length && text[i] in ' '..'?') i++
        if (i == text.length) return -1
        return if (text[i] in '@'..'~') i + 1 else start
    }
}
