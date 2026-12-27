@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.ai

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.uuid.Uuid

/** Generates a time-ordered UUIDv7, or preserves an explicit follower timestamp. */
fun uuidv7(timestampMs: Long? = null): String =
    uuidV7Generator.generate(timestampMs, timestampMs ?: nowMs(), Uuid.random().toByteArray())

internal const val MAX_UUID_V7_TIMESTAMP = 0xffffffffffffL
private const val MAX_SEQUENCE = (1L shl 41) - 1
internal val uuidV7Generator = UuidV7Generator()

@OptIn(ExperimentalAtomicApi::class)
internal class UuidV7Generator {
    private class State(val ordinaryTimestamp: Long, val sequence: Long)
    private val state = AtomicReference(State(-1, -1))

    fun generate(timestampMs: Long?, nowMs: Long, bytes: ByteArray): String {
        val requested = timestampMs ?: nowMs
        require(requested in 0..MAX_UUID_V7_TIMESTAMP) {
            "UUIDv7 timestamp must be an integer between 0 and $MAX_UUID_V7_TIMESTAMP"
        }

        while (true) {
            val previous = state.load()
            check(previous.sequence < MAX_SEQUENCE) { "UUIDv7 generator sequence exhausted" }
            val sequence = if (previous.sequence < 0) {
                (1..5).fold(0L) { seed, index -> (seed shl 8) or (bytes[index].toLong() and 255) }
            } else {
                previous.sequence + 1
            }
            val timestamp = timestampMs ?: maxOf(requested, previous.ordinaryTimestamp)
            val next = State(if (timestampMs == null) timestamp else previous.ordinaryTimestamp, sequence)
            if (state.compareAndSet(previous, next)) return encode(timestamp, sequence, bytes)
        }
    }

    private fun encode(timestamp: Long, sequence: Long, bytes: ByteArray): String {
        for (index in 0..5) bytes[index] = (timestamp ushr ((5 - index) * 8)).toByte()
        bytes[6] = (0x70 or (sequence ushr 37).toInt()).toByte()
        bytes[7] = (sequence ushr 29).toByte()
        bytes[8] = (0x80 or ((sequence ushr 23).toInt() and 0x3f)).toByte()
        bytes[9] = (sequence ushr 15).toByte()
        bytes[10] = (sequence ushr 7).toByte()
        bytes[11] = ((sequence.toInt() shl 1) or (bytes[11].toInt() and 1)).toByte()
        return Uuid.fromByteArray(bytes).toString()
    }
}
