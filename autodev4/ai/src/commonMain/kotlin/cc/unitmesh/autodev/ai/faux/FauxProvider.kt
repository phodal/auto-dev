package cc.unitmesh.autodev.ai.faux

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import kotlin.random.Random

internal fun fauxId(prefix: String) = "$prefix:${nowMs()}:${Random.nextLong().toString(36)}"

fun fauxAssistantMessage(content: List<JsonObject>, options: JsonObject = JsonObject(emptyMap())): Message {
    val base = Message.assistant(Model("faux-1", "faux", "faux"), content)
    val keys = setOf("stopReason", "deferred", "errorMessage", "responseId", "timestamp")
    return Message(JsonObject(base.fields + options.filter { it.key in keys && it.value != JsonNull }))
}

fun fauxAssistantMessage(text: String) = fauxAssistantMessage(listOf(textBlock(text)))

fun interface FauxResponse {
    suspend fun resolve(request: ModelRequest): Message

    companion object {
        fun fixed(message: Message) = FauxResponse { message }
    }
}

/** Explicit, offline model stream for scripted tests and rehearsals. */
class FauxProvider(
    val api: String = fauxId("faux"),
    val provider: String = "faux",
    definitions: List<JsonObject> = emptyList(),
    minTokenSize: Int = 3,
    maxTokenSize: Int = 5,
    tokensPerSecond: Double = 0.0,
) : ModelStream {
    val models = definitions.ifEmpty {
        listOf(buildJsonObject { put("id", "faux-1"); put("name", "Faux Model") })
    }.map { definition ->
        val id = requireNotNull(definition.string("id"))
        Model(buildJsonObject {
            put("id", id)
            put("name", definition.string("name") ?: id)
            put("api", api)
            put("provider", provider)
            put("baseUrl", "http://localhost:0")
            put("reasoning", definition["reasoning"] ?: JsonPrimitive(false))
            put("input", definition["input"] ?: buildJsonArray { add("text"); add("image") })
            put("cost", definition["cost"] ?: buildJsonObject {
                for (key in listOf("input", "output", "cacheRead", "cacheWrite")) put(key, 0)
            })
            put("contextWindow", definition["contextWindow"] ?: JsonPrimitive(128000))
            put("maxTokens", definition["maxTokens"] ?: JsonPrimitive(16384))
            for (key in listOf("inputLimits", "rank", "label")) definition[key]?.let { put(key, it) }
        })
    }

    private class Script(val steps: List<FauxResponse>, val calls: Int, val index: Int = 0) {
        val remaining get() = steps.size - index

        fun advance() = if (remaining <= 1) Script(emptyList(), calls + 1)
            else Script(steps, calls + 1, index + 1)
    }

    private val script = MutableStateFlow(Script(emptyList(), 0))
    private val usage = FauxUsage()
    private val deltas = FauxDeltas(minTokenSize, maxTokenSize, tokensPerSecond)

    val callCount get() = script.value.calls
    val pendingResponseCount get() = script.value.remaining

    fun setResponses(steps: List<FauxResponse>) = script.update { Script(steps.toList(), it.calls) }
    fun appendResponses(steps: List<FauxResponse>) = script.update {
        Script(it.steps.subList(it.index, it.steps.size) + steps, it.calls)
    }

    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message =
        respond(request, {}, emit)

    internal suspend fun respond(
        request: ModelRequest,
        onResponse: suspend () -> Unit,
        emit: suspend (AssistantFrame) -> Unit,
    ): Message {
        // Reserve before any suspension, including a host callback or an async factory.
        val reserved = script.getAndUpdate { it.advance() }
        val step = reserved.steps.getOrNull(reserved.index)
        val model = Model(request.model.id, provider, api)
        fun failure(detail: String) = Message.assistant(model, emptyList(), StopReason.ERROR, error = detail)
        val reply = try {
            onResponse()
            if (step != null && request.options.string("deferred") == "true") {
                return failure("Deferred requests are not supported by this faux stream")
            }
            val source = step?.resolve(request) ?: failure("No more faux responses queued")
            val estimate = usage.estimate(request, source)
            Message(buildJsonObject {
                source.fields.forEach { (key, value) -> put(key, value) }
                put("api", api)
                put("provider", provider)
                put("model", model.id)
                put("usage", estimate)
                if (source.fields.string("timestamp") == null) put("timestamp", nowMs())
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return failure(e.message ?: e.toString())
        }
        if (step == null) return reply
        val result = deltas.stream(reply, request.signal, emit)
        return if (result.fields.string("stopReason") == "pending") {
            failure("Faux response ended without a stop reason")
        } else result
    }
}
