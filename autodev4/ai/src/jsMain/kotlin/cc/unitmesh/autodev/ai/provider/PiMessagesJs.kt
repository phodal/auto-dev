@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

private fun read(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private val optionKeys = listOf("apiKey", "headers", "temperature", "maxTokens", "reasoning", "cacheRetention", "toolChoice", "debug")

@JsExport
fun jsPiMessagesStream(
    model: dynamic, context: dynamic, options: dynamic, client: dynamic, emit: dynamic,
): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
    val native = options.signal
    val signal = AbortSignal { native?.aborted == true }
    val cancel: () -> Unit = { signal.abort() }
    native?.addEventListener("abort", cancel)
    try {
        val wire = json()
        for (name in optionKeys) if (options[name] != null) wire[name] = options[name]
        wire.applyCacheRetentionDefault(options)
        val request = ModelRequest(
            Model(read(model)), providerMessages(context), signal, sessionId = options.sessionId as? String, options = read(wire)
        )
        val http = if (client == null) platformChatTransport() else FetchChatHttpTransport(client.unsafeCast<FetchClient>())
        val result = PiMessages(http).stream(
            request,
            emit = { frame ->
                val event = providerJson(frame.fields)
                event.type = frame.type
                event.partial = providerJson(frame.partial.fields)
                if (frame.type == "toolcall_end") event.toolCall = event.partial.content[event.contentIndex]
                emit(event)
            },
            observe = if (options.onProviderStreamEvent == null) null else { chunk ->
                val observed = options.onProviderStreamEvent(providerJson(chunk), model)
                if (observed != null && jsTypeOf(observed.then) == "function") observed.unsafeCast<Promise<dynamic>>().await()
            },
        )
        providerJson(result.fields)
    } finally {
        native?.removeEventListener("abort", cancel)
    }
}
