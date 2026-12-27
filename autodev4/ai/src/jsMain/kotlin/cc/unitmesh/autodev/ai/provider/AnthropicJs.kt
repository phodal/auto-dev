@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

private fun read(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private val optionNames = listOf(
    "apiKey", "headers", "maxTokens", "temperature", "metadata", "toolChoice", "cacheRetention",
    "thinkingEnabled", "thinkingBudgetTokens", "thinkingBudgets", "thinkingDisplay", "effort", "interleavedThinking"
)

/** SDK clients and fetch implementations are byte sources. All protocol decisions stay in commonMain. */
@JsExport
fun jsAnthropicStream(
    model: dynamic, context: dynamic, options: dynamic, simple: Boolean, client: dynamic, emit: dynamic,
): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
    val native = options.signal
    val signal = AbortSignal { native?.aborted == true }
    val cancel: () -> Unit = { signal.abort() }
    native?.addEventListener("abort", cancel)
    try {
        val target = Model(read(model))
        val messages = providerMessages(context)
        val wire = json()
        for (name in optionNames) if (options[name] != null) wire[name] = options[name]
        wire.applyCacheRetentionDefault(options)
        val requested = options.reasoning as? String
        val level = if (simple && requested != null) effectiveLevel(target, requested) else "off"
        val request = ModelRequest(target, messages, signal, level, options.sessionId as? String, read(wire))
        val http = if (client == null) platformChatTransport() else FetchChatHttpTransport(client.unsafeCast<FetchClient>())
        val message = AnthropicMessages(http).stream(
            request,
            emit = { frame ->
                val event = providerJson(frame.fields)
                event.type = frame.type
                event.partial = providerJson(frame.partial.fields)
                if (frame.type == "toolcall_end") event.toolCall = event.partial.content[event.contentIndex]
                emit(event)
            },
            simple = simple,
            clientOwnsAuth = client != null && jsTypeOf(options.client?.beta?.messages?.create) == "function",
            observe = if (options.onProviderStreamEvent == null) null else { event ->
                val result = options.onProviderStreamEvent(providerJson(event), model)
                if (result != null && jsTypeOf(result.then) == "function") result.unsafeCast<Promise<dynamic>>().await()
            },
        )
        providerJson(message.fields)
    } finally {
        native?.removeEventListener("abort", cancel)
    }
}
