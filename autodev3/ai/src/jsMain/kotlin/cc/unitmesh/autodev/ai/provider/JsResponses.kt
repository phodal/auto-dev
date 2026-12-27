@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

private fun obj(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject

private fun properties(options: JsonObject) =
    (options["grammarToolInputProperties"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.content }

private fun AssistantFrame.native(): dynamic {
    val event = providerJson(fields)
    event.type = type
    event.partial = providerJson(partial.fields)
    return event
}

@JsExport
fun jsResponsesPrompt(model: dynamic, context: dynamic, providers: Array<String>, options: dynamic): dynamic {
    val settings = obj(options)
    val prompt = responsesPrompt(Model(obj(model)), providerMessages(context), settings, properties(settings), providers.toSet())
    return json(
        "input" to providerJson(prompt.input), "requestTools" to providerJson(prompt.tools),
        "requestEffortBaseline" to (prompt.effortBaseline ?: undefined),
    )
}

@JsExport
fun jsResponsesTools(tools: dynamic, options: dynamic): dynamic =
    providerJson(responsesTools(List(tools.length as Int) { obj(tools[it]) }, obj(options)))

@JsExport
fun jsResponsesToolSupport(options: dynamic): String = obj(options).responsesToolSupport().name.lowercase()

@JsExport
fun jsResponsesStrictSchema(schema: dynamic, reject: dynamic): dynamic =
    providerJson(makeStrictJsonSchema(obj(schema)) { key, value -> reject != null && reject(key, providerJson(value)) == true })

@JsExport
fun jsResponsesStrict(tool: dynamic, supported: Boolean, reject: dynamic): dynamic {
    val check: ((String, JsonElement) -> Boolean)? =
        if (reject == null) null else { key, value -> reject(key, providerJson(value)) == true }
    return if (obj(tool).responsesStrict(supported, check) != null) true else undefined
}

@JsExport
fun jsResponsesGrammar(tool: dynamic, supported: Boolean): dynamic {
    if (!supported) return undefined
    val grammar = obj(tool).responsesGrammar() ?: return undefined
    return json("format" to grammar.syntax, "definition" to grammar.definition, "inputProperty" to grammar.property)
}

@JsExport
fun jsResponsesToolInput(name: String, arguments: dynamic, property: String): String =
    responsesGrammarInput(name, obj(arguments), property)

@JsExport
fun jsResponsesGrammarInput(buffer: dynamic, property: String, value: dynamic, last: Boolean): dynamic {
    val state = GrammarInput(property, buffer.input as String, buffer.started == true, buffer.closed == true)
    val delta = if (last) state.close(value as? String) else state.append(value as String)
    buffer.input = state.input
    buffer.started = state.started
    buffer.closed = state.closed
    return delta ?: undefined
}

/** Consume provider events already decoded by a caller-supplied SDK or a recorded trace. */
@JsExport
class JsResponsesEventDecoder(model: dynamic, initial: dynamic, options: dynamic, emit: dynamic) {
    private val settings = obj(options)
    private val grammar = properties(settings)
    private val decoder = ResponsesEventDecoder(
        Model(obj(model)), { emit(it.native()) }, { grammar }, serviceTier = settings.string("serviceTier"),
        initial = Message(obj(initial))
    )

    fun push(event: dynamic): Promise<Boolean> = CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
        decoder.chunk(obj(event))
        decoder.terminal
    }

    fun finish(): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
        val result = decoder.finish()
        json("message" to providerJson(result.fields), "rejected" to decoder.rejected)
    }
}

private val wireKeys = listOf(
    "apiKey", "headers", "maxTokens", "temperature", "samplingParams", "toolChoice",
    "cacheRetention", "serviceTier", "reasoningEffort", "reasoningSummary",
    "textVerbosity", "accountId", "transport", "timeoutMs", "identity", "originator", "websocketConnectTimeoutMs"
)

/** Fetch is injected solely as a byte transport. The portable provider owns payloads, SSE and termination. */
@JsExport
fun jsResponsesStream(
    model: dynamic, context: dynamic, options: dynamic, simple: Boolean, client: dynamic, emit: dynamic,
): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
    val native = options.signal
    val signal = AbortSignal { native?.aborted == true }
    val cancel: () -> Unit = { signal.abort() }
    native?.addEventListener("abort", cancel)
    try {
        val target = Model(obj(model))
        require(target.api == "openai-responses" || target.api == "openai-codex-responses")
        val wire = json()
        for (name in wireKeys) if (options[name] != null) wire[name] = options[name]
        if (target.api == "openai-responses") wire.applyCacheRetentionDefault(options)
        val requested = options.reasoning as? String
        val level = if (simple && requested != null) effectiveLevel(target, requested) else "off"
        val request = ModelRequest(target, providerMessages(context), signal, level, options.sessionId as? String, obj(wire))
        val transport = if (client == null) platformChatTransport() else FetchChatHttpTransport(client.unsafeCast<FetchClient>())
        val observe: (suspend (JsonObject) -> Unit)? = if (options.onProviderStreamEvent == null) null else { event ->
            val result = options.onProviderStreamEvent(providerJson(event), model)
            if (result != null && jsTypeOf(result.then) == "function") result.unsafeCast<Promise<dynamic>>().await()
        }
        val receiver: suspend (AssistantFrame) -> Unit = { emit(it.native()) }
        val result = if (target.api == "openai-codex-responses") {
            val prepare: (suspend (JsonObject) -> JsonObject)? = if (options.prepareCodexPayload == null) null else { body ->
                val raw = providerJson(body)
                val value = options.prepareCodexPayload(raw, model)
                val changed = if (value?.then == null) value else value.unsafeCast<Promise<dynamic>>().await()
                obj(if (changed === undefined) raw else changed)
            }
            CodexResponses(transport, jsCodexSocketSessions(options), prepare).stream(request, receiver, simple, observe)
        } else OpenAIResponses(transport).stream(request, receiver, simple, observe)
        providerJson(result.fields)
    } finally {
        native?.removeEventListener("abort", cancel)
    }
}
