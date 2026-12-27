@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

private val mistralFields = listOf(
    "apiKey", "headers", "identity", "temperature", "maxTokens", "toolChoice", "cacheRetention",
    "promptMode", "reasoningEffort", "timeoutMs"
)

@JsExport
fun jsMistralStream(
    model: dynamic, context: dynamic, options: dynamic, simple: Boolean, client: dynamic, emit: dynamic,
): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
    val native = options.signal
    val signal = AbortSignal { native?.aborted == true }
    val cancel: () -> Unit = { signal.abort() }
    native?.addEventListener("abort", cancel)
    try {
        val settings = json()
        for (key in mistralFields) if (options[key] != null) settings[key] = options[key]
        val request = ModelRequest(
            Model(Json.parseToJsonElement(JSON.stringify(model)).jsonObject),
            providerMessages(context), signal, options.reasoning as? String ?: "off", options.sessionId as? String,
            Json.parseToJsonElement(JSON.stringify(settings)).jsonObject,
        )
        val http = if (client == null) platformChatTransport() else FetchChatHttpTransport(client.unsafeCast<FetchClient>())
        val reply = MistralConversations(http).stream(
            request,
            emit = { frame ->
                val event = providerJson(frame.fields)
                event.type = frame.type
                event.partial = providerJson(frame.partial.fields)
                if (frame.type == "toolcall_end") event.toolCall = event.partial.content[event.contentIndex]
                emit(event)
            },
            simple = simple,
            observe = if (options.onProviderStreamEvent == null) null else { chunk ->
                val result = options.onProviderStreamEvent(providerJson(chunk), model)
                if (result != null && jsTypeOf(result.then) == "function") result.unsafeCast<Promise<dynamic>>().await()
            },
        )
        providerJson(reply.fields)
    } finally {
        native?.removeEventListener("abort", cancel)
    }
}
