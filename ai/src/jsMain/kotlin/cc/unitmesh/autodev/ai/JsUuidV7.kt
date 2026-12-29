@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

@JsExport
class JsUuidV7 {
    fun generate(timestampMs: Double?): String {
        val requested = timestampMs ?: js("Date.now()").unsafeCast<Double>()
        if (!requested.isFinite() || requested % 1.0 != 0.0 ||
            requested < 0 || requested > MAX_UUID_V7_TIMESTAMP.toDouble()
        ) {
            val message = "UUIDv7 timestamp must be an integer between 0 and $MAX_UUID_V7_TIMESTAMP"
            js("throw new RangeError(message)")
        }

        val random = js("new Uint8Array(16)")
        js("globalThis.crypto.getRandomValues(random)")
        val bytes = ByteArray(16) { index -> random[index].unsafeCast<Int>().toByte() }
        return try {
            uuidV7Generator.generate(timestampMs?.toLong(), requested.toLong(), bytes)
        } catch (error: IllegalStateException) {
            val message = error.message
            js("throw new RangeError(message)").unsafeCast<String>()
        }
    }
}
