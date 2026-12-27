@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.faux

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.js.Promise
import kotlin.js.json

private fun obj(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private fun export(value: JsonElement): dynamic = JSON.parse<dynamic>(value.toString())

@JsExport
fun jsFauxAssistantMessage(content: dynamic, options: dynamic): dynamic {
    val blocks = when (val value = Json.parseToJsonElement(JSON.stringify(content))) {
        is JsonPrimitive -> listOf(textBlock(value.content))
        is JsonArray -> value.map { it.jsonObject }
        else -> listOf(value.jsonObject)
    }
    return export(fauxAssistantMessage(blocks, obj(options)).fields)
}

@JsExport
fun jsFauxToolId() = fauxId("tool")

// Keep callback identity and non-serializable options scoped to the invoking coroutine.
private class Call(val context: dynamic, val options: dynamic, val model: dynamic) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Call>
}

@JsExport
class JsFauxProvider(options: dynamic) {
    private val core = FauxProvider(
        api = options.api as? String ?: fauxId("faux"),
        provider = options.provider as? String ?: "faux",
        definitions = List(options.models?.length as? Int ?: 0) { obj(options.models[it]) },
        minTokenSize = (options.tokenSize?.min as? Number)?.toInt() ?: 3,
        maxTokenSize = (options.tokenSize?.max as? Number)?.toInt() ?: 5,
        tokensPerSecond = options.tokensPerSecond as? Double ?: 0.0,
    )
    val api get() = core.api
    val models: dynamic = core.models.map { export(it.fields) }.toTypedArray()
    val callCount get() = core.callCount
    val pendingResponseCount get() = core.pendingResponseCount

    fun queue(steps: dynamic, append: Boolean) {
        val responses = List(steps.length as Int) {
            val step = steps[it]
            FauxResponse {
                val call = requireNotNull(currentCoroutineContext()[Call])
                val result = step(call.context, call.options, call.model)
                Message(obj(Promise.resolve<dynamic>(result).await()))
            }
        }
        if (append) core.appendResponses(responses) else core.setResponses(responses)
    }

    fun stream(model: dynamic, context: dynamic, options: dynamic, emit: dynamic): Promise<dynamic> {
        val call = Call(normalizeContext(context), options, model)
        return CoroutineScope(Dispatchers.Default + call).promise(start = CoroutineStart.UNDISPATCHED) {
            val native = options?.signal
            val signal = AbortSignal { native?.aborted == true }
            val abort: () -> Unit = { signal.abort() }
            native?.addEventListener("abort", abort)
            try {
                val history = call.context.messages
                val request = ModelRequest(
                    Model(obj(model)), List(history.length as Int) { Message(obj(history[it])) }, signal,
                    sessionId = options?.sessionId as? String,
                    options = obj(json("cacheRetention" to options?.cacheRetention, "deferred" to options?.deferred)),
                )
                val message = core.respond(request, {
                    yield()
                    if (options?.onResponse != null) {
                        val response = json("status" to 200, "headers" to json())
                        Promise.resolve<dynamic>(options.onResponse(response, model)).await()
                    }
                }) { frame ->
                    val event = export(frame.fields)
                    event.type = frame.type
                    event.partial = export(frame.partial.fields)
                    emit(event)
                }
                export(message.fields)
            } finally {
                native?.removeEventListener("abort", abort)
            }
        }
    }
}
