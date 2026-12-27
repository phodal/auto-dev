@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

import cc.unitmesh.autodev.ai.provider.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

private fun obj(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject

private val wireSettings = listOf(
    "temperature", "apiKey", "maxTokens", "toolChoice", "headers", "samplingParams",
    "cacheRetention", "reasoningEffort", "thinkingBudgets", "identity",
)

/** Keep callbacks, the AbortSignal and host credentials outside the transcript. */
@JsExport
fun jsChatCompletion(
    model: dynamic, context: dynamic, options: dynamic, emit: dynamic, client: dynamic = undefined
): Promise<dynamic> =
    CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
        val native = options?.signal
        val signal = AbortSignal { native?.aborted == true }
        val cancel: () -> Unit = { signal.abort() }
        native?.addEventListener("abort", cancel)
        try {
            val target = Model(obj(model))
            require(target.api == "openai-completions") { "Unsupported chat API: ${target.api}" }
            val history = normalizeContext(context).messages
            val messages = List(history.length as Int) { Message(obj(history[it])) }
            val settings = json()
            if (options != null) for (key in wireSettings) {
                if (options[key] != null) settings[key] = options[key]
            }
            settings.applyCacheRetentionDefault(options)
            val request = ModelRequest(target, messages, signal, options?.reasoning as? String ?: "off",
                options?.sessionId as? String, obj(settings))
            val transport = if (client == null) platformChatTransport() else FetchChatHttpTransport(client.unsafeCast<FetchClient>())
            val observe: (suspend (JsonObject) -> Unit)? = if (options?.onProviderStreamEvent == null) null else { event ->
                val result = options.onProviderStreamEvent(providerJson(event), model)
                if (result != null && jsTypeOf(result.then) == "function") result.unsafeCast<Promise<dynamic>>().await()
            }
            val reply = OpenAIChatCompletions(transport, observe).stream(request) { frame ->
                val event = providerJson(frame.fields)
                event.type = frame.type
                event.partial = providerJson(frame.partial.fields)
                emit(event)
            }
            providerJson(reply.fields)
        } finally {
            native?.removeEventListener("abort", cancel)
        }
    }
