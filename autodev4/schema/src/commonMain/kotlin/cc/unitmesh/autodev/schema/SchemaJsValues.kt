@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs

// JS-only values travel as JsonElement: undefined, bigint with an n suffix,
// NaN/Infinity names, and bytes as an object tagged with NUL keys.
internal const val SCHEMA_BYTES_TAG = "\u0000t"
internal const val SCHEMA_BYTES_DATA = "\u0000d"

private val INTEGER_TEXT = Regex("-?(?:0|[1-9][0-9]*)")
private const val SAFE_INTEGER = 9007199254740991.0

/** Represents an omitted argument in memory, distinct from explicit JSON null. */
fun undefinedValue(): JsonElement = JsonUnquotedLiteral("undefined")

fun JsonElement.isUndefinedValue(): Boolean =
    this is JsonPrimitive && !isString && content == "undefined"

internal fun JsonElement.bigIntText(): String? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val text = primitive.content
    if (!text.endsWith("n")) return null
    val digits = text.dropLast(1)
    return digits.takeIf { INTEGER_TEXT.matches(it) }
}

internal fun JsonElement.nonFiniteName(): String? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.takeIf { it == "NaN" || it == "Infinity" || it == "-Infinity" }
}

internal fun JsonElement.isBytesValue(): Boolean {
    val obj = this as? JsonObject ?: return false
    if (obj.size != 2) return false
    val tag = obj[SCHEMA_BYTES_TAG] as? JsonPrimitive ?: return false
    if (!tag.isString || tag.content != "bytes") return false
    val data = obj[SCHEMA_BYTES_DATA] as? JsonArray ?: return false
    return data.all { item ->
        val octet = (item as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        octet != null && octet in 0..255
    }
}

internal fun JsonObject.bytesLength(): Int = (this[SCHEMA_BYTES_DATA] as? JsonArray)?.size ?: 0

internal fun codePointLength(text: String): Int {
    var count = 0
    var index = 0
    while (index < text.length) {
        count++
        val current = text[index]
        if (current.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
            index++
        }
        index++
    }
    return count
}

internal fun integerText(element: JsonElement): String? {
    element.bigIntText()?.let { return it }
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val text = primitive.content
    if (INTEGER_TEXT.matches(text)) return text
    val number = primitive.doubleOrNull ?: return null
    if (!number.isFinite() || number % 1.0 != 0.0 || abs(number) > SAFE_INTEGER) return null
    return number.toLong().toString()
}

internal fun compareIntegerText(left: String, right: String): Int {
    val leftNorm = normalizeInteger(left)
    val rightNorm = normalizeInteger(right)
    if (leftNorm.first != rightNorm.first) return leftNorm.first.compareTo(rightNorm.first)
    val magnitude = compareDigits(leftNorm.second, rightNorm.second)
    return if (leftNorm.first < 0) -magnitude else magnitude
}

internal fun compareIntegerToBound(value: String, bound: JsonElement): Int? {
    integerText(bound)?.let { return compareIntegerText(value, it) }
    val number = (bound as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: return null
    if (!number.isFinite()) return if (number > 0) -1 else 1
    val asDouble = value.toDouble()
    if (asDouble.isFinite()) return asDouble.compareTo(number)
    return if (value.startsWith("-")) -1 else 1
}

internal fun bigintMultipleOf(value: String, divisor: JsonElement): Boolean {
    val divisorText = integerText(divisor) ?: return false
    val divisorNorm = normalizeInteger(divisorText)
    if (divisorNorm.second == "0") return false
    val valueNorm = normalizeInteger(value)
    return remainderDigits(valueNorm.second, divisorNorm.second) == "0"
}

private fun normalizeInteger(text: String): Pair<Int, String> {
    val negative = text.startsWith("-")
    val digits = (if (negative || text.startsWith("+")) text.drop(1) else text).trimStart('0').ifEmpty { "0" }
    val sign = when {
        digits == "0" -> 0
        negative -> -1
        else -> 1
    }
    return sign to digits
}

private fun compareDigits(left: String, right: String): Int {
    if (left.length != right.length) return left.length.compareTo(right.length)
    return left.compareTo(right)
}

private fun remainderDigits(value: String, divisor: String): String {
    var remainder = "0"
    for (digit in value) {
        remainder = stripZeros(remainder + digit)
        remainder = modDigits(remainder, divisor)
    }
    return remainder
}

private fun modDigits(value: String, divisor: String): String {
    var current = value
    while (compareDigits(current, divisor) >= 0) {
        current = subtractDigits(current, divisor)
    }
    return current
}

private fun subtractDigits(left: String, right: String): String {
    val out = CharArray(left.length)
    var borrow = 0
    var rightIndex = right.lastIndex
    for (index in left.lastIndex downTo 0) {
        var digit = left[index] - '0' - borrow
        if (rightIndex >= 0) digit -= right[rightIndex] - '0'
        if (digit < 0) {
            digit += 10
            borrow = 1
        } else {
            borrow = 0
        }
        out[index] = '0' + digit
        rightIndex--
    }
    return stripZeros(out.concatToString())
}

private fun stripZeros(text: String): String = text.trimStart('0').ifEmpty { "0" }
