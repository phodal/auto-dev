package cc.unitmesh.autodev.platform

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()

fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

fun hashPassword(password: String, salt: ByteArray = ByteArray(16).also(random::nextBytes)): String {
    val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
    val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(hash)
}

fun verifyPassword(password: String, stored: String): Boolean {
    val parts = stored.split(':')
    if (parts.size != 2) return false
    val salt = Base64.getDecoder().decode(parts[0])
    return hashPassword(password, salt) == stored
}

class SecretBox(keyMaterial: ByteArray) {
    private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(keyMaterial), "AES")

    fun encrypt(plain: String): String {
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val packed = iv + cipher.doFinal(plain.toByteArray())
        return Base64.getEncoder().encodeToString(packed)
    }

    fun decrypt(token: String): String {
        val packed = Base64.getDecoder().decode(token)
        require(packed.size > 12) { "Invalid secret payload" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, packed.copyOfRange(0, 12)))
        return cipher.doFinal(packed.copyOfRange(12, packed.size)).decodeToString()
    }
}

fun hmacSha256Hex(secret: String, body: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
    return mac.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
}

fun newToken(prefix: String): String {
    val bytes = ByteArray(24).also(random::nextBytes)
    return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
