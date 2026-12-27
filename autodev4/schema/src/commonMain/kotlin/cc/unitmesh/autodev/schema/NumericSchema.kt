package cc.unitmesh.autodev.schema

import kotlin.math.abs
import kotlin.math.truncate

// Float multipleOf: integer quotient, IEEE remainder on overflow, else decimal digits.
internal fun isMultipleOf(value: Double, divisor: Double): Boolean {
    if (!value.isFinite() || !divisor.isFinite() || divisor == 0.0) return false
    val quotient = value / divisor
    if (quotient.isFinite() && truncate(quotient) == quotient) return true
    if (!quotient.isFinite()) return value % divisor == 0.0
    val (valueCoeff, valueExp) = decimal(value)
    val (divisorCoeff, divisorExp) = decimal(divisor)
    if (divisorCoeff == "0") return false
    return if (valueExp >= divisorExp) {
        var rem = digitMod(valueCoeff, divisorCoeff)
        repeat(valueExp - divisorExp) { rem = digitMod(rem + "0", divisorCoeff) }
        rem == "0"
    } else {
        val scale = divisorExp - valueExp
        valueCoeff == "0" || scale < valueCoeff.length &&
            digitMod(valueCoeff, divisorCoeff + "0".repeat(scale)) == "0"
    }
}

// Shortest decimal of the IEEE value: coefficient digits and power of ten.
private fun decimal(value: Double): Pair<String, Int> {
    val text = abs(value).toString()
    var eAt = -1
    for (i in text.indices) {
        val c = text[i]
        if (c == 'e' || c == 'E') {
            eAt = i
            break
        }
    }
    val mantissa = if (eAt < 0) text else text.substring(0, eAt)
    val exp = if (eAt < 0) 0 else text.substring(eAt + 1).toInt()
    var fraction = 0
    var seenDot = false
    val digits = StringBuilder()
    for (c in mantissa) {
        if (c == '.') {
            seenDot = true
            continue
        }
        digits.append(c)
        if (seenDot) fraction++
    }
    return trimDigits(digits.toString()) to (exp - fraction)
}

private fun digitMod(numerator: String, divisor: String): String {
    var rem = "0"
    for (ch in numerator) {
        rem = trimDigits(if (rem == "0") ch.toString() else rem + ch)
        while (cmpDigits(rem, divisor) >= 0) rem = minus(rem, divisor)
    }
    return rem
}

private fun cmpDigits(left: String, right: String): Int {
    val a = trimDigits(left)
    val b = trimDigits(right)
    if (a.length != b.length) return a.length - b.length
    return a.compareTo(b)
}

private fun minus(left: String, right: String): String {
    val out = CharArray(left.length)
    var borrow = 0
    var j = right.lastIndex
    for (i in left.lastIndex downTo 0) {
        var digit = left[i] - '0' - borrow
        if (j >= 0) digit -= right[j--] - '0'
        if (digit < 0) {
            digit += 10
            borrow = 1
        } else {
            borrow = 0
        }
        out[i] = '0' + digit
    }
    return trimDigits(out.concatToString())
}

private fun trimDigits(text: String): String {
    var i = 0
    while (i < text.length - 1 && text[i] == '0') i++
    return if (i == 0) text else text.substring(i)
}
