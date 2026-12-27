@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

import cc.unitmesh.autodev.ai.provider.OpenAIChatCompletions
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

private fun obj(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private fun expose(value: JsonObject): dynamic = JSON.parse<dynamic>(value.toString())

private val wireSettings = listOf("temperature", "apiKey", "maxTokens", "toolChoice", "headers", "samplingParams")

/** Keep callbacks, the AbortSignal and host credentials outside the transcript. */
@JsExport
fun jsChatCompletion(model: dynamic, context: dynamic, options: dynamic, emit: dynamic): Promise<dynamic> =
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
            val request = ModelRequest(target, messages, signal, options?.reasoning as? String ?: "off",
                options?.sessionId as? String, obj(settings))
            val reply = OpenAIChatCompletions().stream(request) { frame ->
                val event = expose(frame.fields)
                event.type = frame.type
                event.partial = expose(frame.partial.fields)
                emit(event)
            }
            expose(reply.fields)
        } finally {
            native?.removeEventListener("abort", cancel)
        }
    }
