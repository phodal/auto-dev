@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ChatHttpRequest
import cc.unitmesh.autodev.ai.provider.ChatHttpTransport
import cc.unitmesh.autodev.ai.provider.FetchChatHttpTransport
import kotlinx.serialization.json.*
import kotlin.js.json

/** Use the event queue from the AI module linked into this agent's own JS runtime. */
@JsExport
fun jsProxyEvents(): JsEventStream = JsEventStream(
    { event: dynamic -> event.type == "done" || event.type == "error" },
    { event: dynamic -> if (event.type == "done") event.message else event.error },
    timed = true, explicitEnd = true,
)

@JsExport
fun jsAgentEvents(): JsEventStream = JsEventStream(
    { event: dynamic -> event.type == "agent_end" },
    { event: dynamic -> event.messages },
    explicitEnd = true,
)

/** Project immutable snapshots without serializing growing strings again on every delta. */
private class ProxyValues {
    private val exported: dynamic = js("new WeakMap()")
    private var live: dynamic = null

    private fun native(value: JsonElement): dynamic {
        if (value is JsonPrimitive) return if (value.isString) value.content else asJs(value)
        if (exported.has(value) as Boolean) return exported.get(value)
        val result: dynamic = if (value is JsonArray) Array<Any?>(value.size) { native(value[it]) }
        else {
            val block: dynamic = js("({})")
            for ((name, element) in value.jsonObject) {
                val field = native(element)
                if (name == "__proto__") {
                    js("Object.defineProperty(block, name, { value: field, enumerable: true, writable: true, configurable: true })")
                } else block[name] = field
            }
            block
        }
        exported.set(value, result)
        return result
    }

    // Only this JS view is live. Retained Kotlin frames always refer to their original snapshots.
    fun event(frame: AssistantFrame): dynamic {
        val event = native(frame.fields)
        val index = event.contentIndex as? Int
        if (live == null) live = native(frame.partial.fields)
        if (index != null) {
            val next = native(frame.partial.content.jsonArray[index])
            val block = live.content[index]
            if (block == null || frame.type == "toolcall_delta") {
                live.content[index] = next
            } else if (frame.type == "text_end") {
                block.textSignature = next.textSignature
            } else if (frame.type == "thinking_end") {
                block.thinkingSignature = next.thinkingSignature
            } else {
                // Preserve block identity without invoking prototype setters on provider metadata.
                js("Object.defineProperties(block, Object.getOwnPropertyDescriptors(next))")
            }
            if (frame.type == "toolcall_end") event.toolCall = live.content[index]
        }
        event.type = frame.type
        event.partial = live
        return event
    }

    fun finish(result: Message): dynamic {
        if (live == null) live = native(result.fields)
        for ((name, value) in result.fields) if (name != "content") live[name] = native(value)
        if (result.stopReason == StopReason.ERROR || result.stopReason == StopReason.ABORTED) {
            if ("errorMessage" !in result.fields) live.errorMessage = undefined
        }
        return live
    }
}

private val phrase = Regex("[A-Za-z]{1,24}(?:[ -][A-Za-z]{1,24}){0,7}")
private val sensitive = Regex("bearer|password|secret|token|credential|api[ -]?key", RegexOption.IGNORE_CASE)

/** Fetch exposes an untrusted reason phrase, which may even contain echoed credentials. */
private fun safeStatus(raw: String, token: String): String? =
    raw.takeIf { it.length <= 64 && phrase.matches(it) && !it.contains(token, true) && !sensitive.containsMatchIn(it) }

/** Only bridge the native signal, serializable inputs and the final iterator event. */
internal suspend fun runProxy(
    model: dynamic, context: dynamic, options: dynamic, emit: (dynamic) -> Unit,
): dynamic {
    val native = options.signal
    val signal = AbortSignal { native?.aborted == true }
    val cancel: () -> Unit = { signal.abort() }
    native?.addEventListener("abort", cancel)
    try {
        val request = try {
            val values = JsValues { native }
            val wire = json()
            for (key in proxyOptionKeys) if (options[key] !== undefined) wire[key] = options[key]
            ModelRequest(values.model(model), values.messages(context.messages), signal, options = asObject(wire))
        } catch (_: dynamic) {
            // A cyclic value or a throwing toJSON must still settle the iterator without exposing the prompt.
            val selected = Model(model?.id ?: "unknown", model?.provider ?: "unknown", model?.api ?: "unknown")
            val message = asJs(Message.assistant(selected, emptyList(), StopReason.ERROR, error = "Invalid proxy request").fields)
            emit(json("type" to "error", "reason" to "error", "error" to message))
            return message
        }
        val url = options.proxyUrl as? String ?: ""
        val token = options.authToken as? String ?: ""
        var fallback: String? = null
        var statusText: String? = null
        val fetch = FetchChatHttpTransport { status, reason ->
            if (status !in 200..299) {
                fallback = "Proxy error: $status"
                statusText = safeStatus(reason, token)
            }
        }
        // The JS API appends the path literally, including a caller-supplied trailing slash.
        val provider = ProxyStream(url, token, ChatHttpTransport { wire, receive ->
            fetch.post(ChatHttpRequest("$url/api/stream", wire.headers, wire.body), receive)
        })
        val output = ProxyValues()
        val result = provider.stream(request) { frame -> emit(output.event(frame)) }
        val message = output.finish(result)
        if (statusText != null && message.errorMessage == fallback) message.errorMessage = "$fallback $statusText"
        val reason = message.stopReason
        if (reason == "error" || reason == "aborted") emit(json("type" to "error", "reason" to reason, "error" to message))
        else emit(json("type" to "done", "reason" to reason, "message" to message))
        return message
    } finally {
        native?.removeEventListener("abort", cancel)
    }
}
