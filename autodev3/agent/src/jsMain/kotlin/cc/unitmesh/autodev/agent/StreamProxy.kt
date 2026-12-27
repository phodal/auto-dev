package cc.unitmesh.autodev.agent

import kotlinx.coroutines.await
import kotlin.js.Promise
import kotlin.js.json
import kotlin.math.roundToInt

private const val ABORTED = "Request aborted by user"
private val proxyOptions = listOf(
    "temperature", "samplingParams", "maxTokens", "reasoning", "cacheRetention", "sessionId",
    "disableContinuation", "headers", "metadata", "transport", "thinkingBudgets", "maxRetryDelayMs",
)

private suspend fun awaitProxy(promise: Promise<dynamic>): dynamic = promise.await()

private suspend fun fetchProxy(model: dynamic, context: dynamic, options: dynamic): dynamic {
    val forwarded = json()
    for (key in proxyOptions) forwarded[key] = options[key]
    val request = json(
        "method" to "POST",
        "headers" to json(
            "Authorization" to "Bearer ${options.authToken}",
            "Content-Type" to "application/json",
        ),
        "body" to JSON.stringify(json("model" to model, "context" to context, "options" to forwarded)),
        "signal" to options.signal,
    )
    val response = awaitProxy(js("globalThis").fetch("${options.proxyUrl}/api/stream", request))
    if (response.ok != true) {
        val detail = try {
            awaitProxy(response.json())?.error as? String
        } catch (_: dynamic) {
            null
        }
        val description = detail?.takeIf { it.isNotEmpty() } ?: "${response.status} ${response.statusText}"
        error("Proxy error: $description")
    }
    return response.body.getReader()
}

private fun proxyMessage(model: dynamic): dynamic = json(
    "role" to "assistant",
    "stopReason" to "pending",
    "content" to js("[]"),
    "api" to model.api,
    "provider" to model.provider,
    "model" to model.id,
    "usage" to json(
        "input" to 0, "output" to 0, "cacheRead" to 0, "cacheWrite" to 0, "totalTokens" to 0,
        "cost" to json("input" to 0, "output" to 0, "cacheRead" to 0, "cacheWrite" to 0, "total" to 0),
    ),
    "timestamp" to js("Date.now()"),
)

private fun proxyObject(fields: Map<String, Any?>): Any {
    val result = json()
    for ((key, value) in fields) {
        if (key == "__proto__") {
            js("Object").defineProperty(result, key, json(
                "value" to value, "enumerable" to true, "writable" to true, "configurable" to true,
            ))
        } else result[key] = value
    }
    return result
}

private class ProxyEvents(val message: dynamic, private val emit: (dynamic) -> Unit) {
    private val calls = mutableMapOf<Int, ProxyArguments>()
    private val started: Double = js("performance.now()")
    var complete = false
        private set

    fun finish(reason: String, failed: Boolean, detail: dynamic) {
        complete = true
        message.stopReason = reason
        val now: Double = js("performance.now()")
        message.durationMs = (now - started).roundToInt().coerceAtLeast(0)
        if (failed) {
            message.errorMessage = detail
            emit(json("type" to "error", "reason" to reason, "error" to message))
        } else {
            emit(json("type" to "done", "reason" to reason, "message" to message))
        }
    }

    fun line(line: String) {
        if (!line.startsWith("data: ")) return
        val data = line.substring(6).trim()
        if (data.isEmpty()) return
        val wire = JSON.parse<dynamic>(data)
        val type = wire.type as String
        when (type) {
            "start" -> emit(json("type" to type, "partial" to message))
            "done", "error" -> {
                message.usage = wire.usage
                if (wire.providerThinkingLevel !== undefined) message.providerThinkingLevel = wire.providerThinkingLevel
                finish(wire.reason, type == "error", wire.errorMessage)
            }
            "text_start", "text_delta", "text_end", "thinking_start", "thinking_delta", "thinking_end",
            "toolcall_start", "toolcall_delta", "toolcall_end" -> contentEvent(type, wire)
            else -> console.warn("Unhandled proxy event type: $type")
        }
    }

    private fun contentEvent(type: String, wire: dynamic) {
        val index = wire.contentIndex as Int
        val blocks = message.content
        val block = blocks[index]
        val event = json("type" to type, "contentIndex" to index, "partial" to message)
        when (type) {
            "toolcall_start" -> {
                blocks[index] = json(
                    "type" to "toolCall", "id" to wire.id, "name" to wire.toolName, "arguments" to json(),
                )
                // Kotlin/JS StringBuilder exposes the underlying immutable JS string.
                calls[index] = ProxyArguments(
                    sharedStrings = true,
                    objectValue = ::proxyObject,
                    arrayValue = { it.toTypedArray() },
                )
            }
            "toolcall_delta" -> {
                val parser = calls[index]
                if (parser == null || block?.type != "toolCall") error("Received toolcall_delta for non-toolCall content")
                val args = parser.append(wire.delta)
                blocks[index] = js("Object").assign(json(), block, json("arguments" to args))
                event["delta"] = wire.delta
            }
            "toolcall_end" -> {
                if (block?.type != "toolCall") return
                js("Object").assign(block, wire.toolCall)
                calls.remove(index)
                event["toolCall"] = block
            }
            else -> {
                val kind = type.substringBefore('_')
                when (type.substringAfter('_')) {
                    "start" -> blocks[index] = json("type" to kind, kind to "")
                    "delta" -> {
                        check(block?.type == kind) { "Received $type for non-$kind content" }
                        block[kind] = block[kind] + wire.delta
                        event["delta"] = wire.delta
                    }
                    "end" -> {
                        check(block?.type == kind) { "Received $type for non-$kind content" }
                        block["${kind}Signature"] = wire.contentSignature
                        event["content"] = block[kind]
                    }
                }
            }
        }
        emit(event)
    }
}

internal suspend fun runProxy(
    model: dynamic,
    context: dynamic,
    options: dynamic,
    emit: (dynamic) -> Unit,
): dynamic {
    val events = ProxyEvents(proxyMessage(model), emit)
    val signal = options.signal
    var reader: dynamic = null
    var ended = false
    fun cancelReader(reason: String) {
        if (reader == null || ended) return
        ended = true
        reader.cancel(reason).catch { _: dynamic -> Unit }
    }
    val abort: () -> Unit = { cancelReader(ABORTED) }
    signal?.addEventListener("abort", abort)
    try {
        reader = fetchProxy(model, context, options)
        val decoder = js("new TextDecoder()")
        val streaming = json("stream" to true)
        val pending = StringBuilder()
        while (!events.complete) {
            if (signal?.aborted == true) error(ABORTED)
            val chunk = awaitProxy(reader.read())
            if (signal?.aborted == true) error(ABORTED)
            if (chunk.done == true) {
                ended = true
                pending.append(decoder.decode() as String)
                events.line(pending.toString())
                if (!events.complete) error("Connection closed by proxy server before the response completed")
                break
            }
            // Only search the new chunk. A single large event can span many reads.
            val text = decoder.decode(chunk.value, streaming) as String
            var start = 0
            while (!events.complete) {
                val end = text.indexOf('\n', start)
                if (end < 0) {
                    pending.appendRange(text, start, text.length)
                    break
                }
                pending.appendRange(text, start, end)
                events.line(pending.toString())
                pending.clear()
                start = end + 1
            }
        }
    } catch (failure: dynamic) {
        val reason = if (signal?.aborted == true) "aborted" else "error"
        if (!events.complete) events.finish(reason, true, failure?.message ?: js("String")(failure))
    } finally {
        signal?.removeEventListener("abort", abort)
        // A terminal event can arrive before the server closes the response.
        cancelReader("Proxy stream finished")
        reader?.releaseLock()
    }
    return events.message
}
