package cc.unitmesh.autodev.platform

import java.security.SecureRandom

private val random = SecureRandom()
private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

fun newId(prefix: String): String {
    val body = CharArray(20) { ALPHABET[random.nextInt(ALPHABET.length)] }
    return prefix + String(body)
}

fun requireId(id: String, prefix: String) {
    require(id.startsWith(prefix) && id.length > prefix.length) { "Invalid $prefix id" }
}
