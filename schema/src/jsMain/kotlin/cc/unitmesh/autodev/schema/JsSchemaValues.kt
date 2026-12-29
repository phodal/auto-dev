@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.schema

private val standardFormats = arrayOf(
    "date", "date-time", "duration", "email", "hostname", "idn-email", "idn-hostname",
    "ipv4", "ipv6", "iri", "iri-reference", "json-pointer", "json-pointer-uri-fragment",
    "regex", "relative-json-pointer", "time", "uri", "uri-reference", "uri-template",
    "url", "uuid",
)

private fun isStandardFormat(name: String): Boolean {
    for (item in standardFormats) if (item == name) return true
    return false
}

private fun isEcmaRegex(value: String): Boolean = try {
    js("RegExp")(value, "u")
    true
} catch (_: dynamic) {
    false
}

/** JS format selection: regex uses ECMAScript; other names use KMP matchesFormat. */
internal fun jsFormatMatches(name: String, value: String): Boolean =
    if (name == "regex") isEcmaRegex(value) else matchesFormat(name, value)

/**
 * Format selection for compile(): disabled or unknown names stay annotations.
 * Known names run jsFormatMatches.
 */
internal fun jsSelectFormat(enabled: Boolean, name: String, value: String): Boolean {
    if (!enabled || !isStandardFormat(name)) return true
    return jsFormatMatches(name, value)
}

private fun checkFormatValue(name: String, value: dynamic): Boolean {
    if (jsTypeOf(value) != "string") return false
    return jsFormatMatches(name, value.unsafeCast<String>())
}

private fun buildFormats(): dynamic {
    val table = js("({})")
    for (name in standardFormats) {
        val key = name
        table[key] = { value: dynamic -> checkFormatValue(key, value) }
    }
    js("Object.freeze(table)")
    return table
}

private val frozenFormats: dynamic = buildFormats()

private fun sameValue(a: dynamic, b: dynamic): Boolean = js("a === b") as Boolean

private fun isArray(value: dynamic): Boolean = js("Array.isArray(value)") as Boolean

private fun hasOwn(value: dynamic, key: dynamic): Boolean =
    js("Object.hasOwn(value, key)") as Boolean

/**
 * JSON equality on JS values, matching Pi deepEqual: identity first, then arrays
 * by index, objects by own enumerable keys. Prototype keys, Date slots and
 * non-enumerable fields are ignored. NaN is not equal to NaN.
 */
private fun deepEqual(a: dynamic, b: dynamic): Boolean {
    if (sameValue(a, b)) return true
    if (js("typeof a !== 'object' || typeof b !== 'object' || a === null || b === null") as Boolean) {
        return false
    }
    val array = isArray(a)
    if (array != isArray(b)) return false
    if (array) {
        val n = a.length as Int
        if (n != b.length as Int) return false
        for (i in 0 until n) if (!deepEqual(a[i], b[i])) return false
        return true
    }
    val keys: dynamic = js("Object.keys(a)")
    val n = keys.length as Int
    if (n != js("Object.keys(b).length") as Int) return false
    for (i in 0 until n) {
        val key = keys[i]
        if (!hasOwn(b, key) || !deepEqual(a[key], b[key])) return false
    }
    return true
}

@JsExport
fun jsEqual(left: dynamic, right: dynamic): Boolean = deepEqual(left, right)

@JsExport
fun jsSchemaFormats(): dynamic = frozenFormats
