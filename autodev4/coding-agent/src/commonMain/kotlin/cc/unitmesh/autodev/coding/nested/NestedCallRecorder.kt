package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.usage.combineUsage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import kotlin.math.roundToLong
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

object NESTED_CALL_LIMITS {
    const val maxCalls = 256
    const val maxArgumentBytesPerCall = 8 * 1024
    const val maxArgumentBytesTotal = 32 * 1024
    const val maxErrorChars = 500
}

data class NestedCallSummary(val calls: JsonObject?, val usage: JsonObject?)

class NestedToolCallRecord internal constructor(initial: JsonObject) {
    private val started = TimeSource.Monotonic.markNow()
    private val value = MutableStateFlow(initial)
    val fields: JsonObject get() = value.value

    internal fun finish(isError: Boolean, errorText: String) {
        val elapsed = started.elapsedNow().toDouble(DurationUnit.MILLISECONDS).roundToLong()
        value.value = buildJsonObject {
            fields.forEach { (key, field) -> put(key, field) }
            put("status", if (isError) "error" else "ok")
            put("durationMs", elapsed)
            if (isError && errorText.isNotEmpty()) put("error", errorText.take(NESTED_CALL_LIMITS.maxErrorChars))
        }
    }
}

/** A bounded, start-ordered record shared by all descendants of one model call. */
class NestedCallRecorder {
    private data class Entries(
        val calls: List<NestedToolCallRecord> = emptyList(),
        val bytes: Int = 0,
        val complete: Boolean = true
    )

    private val entries = MutableStateFlow(Entries())
    private val usage = MutableStateFlow<JsonObject?>(null)
    val totalUsage: JsonObject? get() = usage.value

    fun start(toolCall: ToolCall): NestedToolCallRecord? {
        while (true) {
            val old = entries.value
            if (old.calls.size >= NESTED_CALL_LIMITS.maxCalls) {
                entries.update { it.copy(complete = false) }
                return null
            }
            val json = toolCall.fields["arguments"]?.takeUnless { it == JsonNull }?.toString() ?: "{}"
            val size = json.encodeToByteArray().size
            val keep = size <= NESTED_CALL_LIMITS.maxArgumentBytesPerCall &&
                old.bytes + size <= NESTED_CALL_LIMITS.maxArgumentBytesTotal
            val record = NestedToolCallRecord(buildJsonObject {
                put("id", toolCall.id)
                put("name", toolCall.name)
                put("status", "unfinished")
                if (keep) put("arguments", Json.parseToJsonElement(json)) else put("argumentsBytes", size)
            })
            val next = Entries(old.calls + record, old.bytes + (if (keep) size else 0), old.complete && keep)
            if (entries.compareAndSet(old, next)) return record
        }
    }

    fun finish(record: NestedToolCallRecord?, isError: Boolean, errorText: String) {
        record?.finish(isError, errorText)
    }

    fun addUsage(amount: JsonObject) {
        usage.update { previous -> combineUsage(previous, amount) }
    }

    fun snapshot(): JsonObject? {
        val current = entries.value
        if (current.calls.isEmpty()) return null
        val calls = current.calls.map { it.fields }
        return buildJsonObject {
            put("calls", JsonArray(calls))
            put("complete", current.complete && calls.none { it.string("status") == "unfinished" })
        }
    }
}
