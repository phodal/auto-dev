@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.js.Promise
import kotlin.js.json

@JsExport
fun jsNestedCallLimits(): dynamic = with(NESTED_CALL_LIMITS) {
    json(
        "maxCalls" to maxCalls,
        "maxArgumentBytesPerCall" to maxArgumentBytesPerCall,
        "maxArgumentBytesTotal" to maxArgumentBytesTotal,
        "maxErrorChars" to maxErrorChars
    )
}

private fun JsonObject?.exportOrUndefined(): dynamic = if (this == null) undefined else asJs(this)

@JsExport
class JsNestedCallRecorder {
    private val recorder = NestedCallRecorder()
    private val records = js("new WeakMap()")

    fun start(toolCall: dynamic): dynamic {
        val record = recorder.start(ToolCall(asObject(toolCall))) ?: return undefined
        val view = asJs(record.fields)
        records.set(view, record)
        return view
    }

    fun finish(record: dynamic, isError: Boolean, errorText: String) {
        val entry = records.get(record) as? NestedToolCallRecord ?: return
        recorder.finish(entry, isError, errorText)
        js("Object").assign(record, asJs(entry.fields))
        records.delete(record)
    }

    fun addUsage(usage: dynamic) = recorder.addUsage(asObject(usage))
    val totalUsage: dynamic get() = recorder.totalUsage.exportOrUndefined()
    fun snapshot(): dynamic = recorder.snapshot().exportOrUndefined()
}

private class JsNestedHost(private val host: dynamic) : NestedToolCallHost {
    private val values = JsValues { undefined }
    // Signals and result details can contain non-JSON host objects.
    val originals = js("new WeakMap()")

    // The queue can produce an aborted result before runToolCall reaches the host.
    fun outcome(value: ToolOutcome): dynamic = originals.get(value) ?: values.outcome(value)

    override fun isSequential(name: String): Boolean {
        if (host.isSequential() == true) return true
        val tool = host.getTools().find { candidate: dynamic -> candidate.name == name }
        return tool?.executionMode == "sequential"
    }

    override suspend fun runToolCall(
        call: ToolCall, parentToolCallId: String, signal: AbortSignal, update: ToolUpdate
    ): ToolOutcome {
        val receive: (dynamic) -> Promise<Unit> = { partial ->
            startPromise {
                val result = ToolResult(asObject(json("content" to partial.content)))
                originals.set(result, partial)
                update(result)
            }
        }
        val raw = resolve(host.runToolCall(asJs(call.fields), parentToolCallId, originals.get(signal), receive))
        val fields = json("usage" to raw.result.usage)
        if (raw.isError == true) fields["content"] = raw.result.content
        val outcome = ToolOutcome(call, ToolResult(asObject(fields)), raw.isError == true)
        originals.set(outcome, raw)
        return outcome
    }

    override suspend fun emit(parentToolCallId: String, event: AgentEvent) {
        val raw = values.event(event)
        raw.parentToolCallId = parentToolCallId
        when (event) {
            is AgentEvent.ToolUpdate -> raw.partialResult = originals.get(event.partial)
            is AgentEvent.ToolEnd -> {
                val outcome = outcome(event.outcome)
                raw.result = outcome.result
                if (outcome.durationMs != null) raw.durationMs = outcome.durationMs
            }
            else -> Unit
        }
        resolve(host.emit(raw))
    }
}

@JsExport
class JsNestedToolCallRunner(host: dynamic) {
    private val bridge = JsNestedHost(host)
    private val runner = NestedToolCallRunner(bridge)

    fun execute(callerId: String, name: String, args: dynamic, options: dynamic = json()): Promise<dynamic> =
        startPromise {
            val nativeSignal = options.signal
            val signal = AbortSignal { nativeSignal?.aborted == true }
            bridge.originals.set(signal, nativeSignal)
            val arguments = Json.parseToJsonElement(JSON.stringify(args ?: json()))
            val outcome = runner.execute(callerId, name, arguments, signal) { partial ->
                if (options.onUpdate != null) options.onUpdate(bridge.originals.get(partial))
            }
            bridge.outcome(outcome)
        }

    fun takeRecord(toolCallId: String): dynamic {
        val summary = runner.takeRecord(toolCallId) ?: return undefined
        return json("calls" to summary.calls.exportOrUndefined(), "usage" to summary.usage.exportOrUndefined())
    }

    fun clear() = runner.clear()
}
