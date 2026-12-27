package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.catalog.calculateCost
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** Stateless Responses API over SSE. Every turn replays the model-visible transcript. */
class OpenAIResponses(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit) =
        stream(request, emit, simple = true, observe = null)

    internal suspend fun stream(
        request: ModelRequest, emit: suspend (AssistantFrame) -> Unit, simple: Boolean,
        observe: (suspend (JsonObject) -> Unit)?,
    ): Message {
        val wire = ResponsesRequest(request, simple)
        return request.streamHttp(transport, "OpenAI Responses", { wire.http() }, emit) {
            ResponsesEventDecoder(
                request.model, it, { wire.grammarProperties }, wire.updateEffort, request.options.string("serviceTier"),
                onProviderStreamEvent = observe,
            )
        }
    }
}

/** An output index is a provider routing key. The content index is the block's position in display order. */
internal class ResponsesEventDecoder(
    private val model: Model,
    private val emit: suspend (AssistantFrame) -> Unit,
    private val grammarProperties: () -> Map<String, String> = { emptyMap() },
    private val updateEffort: String? = null,
    private val serviceTier: String? = null,
    private val initial: Message = Message.assistant(model, emptyList()),
    private val onProviderStreamEvent: (suspend (JsonObject) -> Unit)? = null,
) : StreamingCompletion {
    private val blocks = initial.fields.objects("content").toMutableList()
    private val active = mutableMapOf<Int, ResponsesSlot>()
    private var incompleteCall: ResponsesSlot? = null
    private val calls = mutableSetOf<String>()
    private val reasoning = mutableMapOf<String, Int>()
    private var responseId: String? = null
    private var rawStop: String? = null
    private var stop: StopReason? = null
    private var error: String? = null
    private var usage = initial.fields["usage"] as? JsonObject ?: emptyUsage()
    private var diagnostics = initial.fields.objects("diagnostics")

    override var terminal = false
        private set

    // Low-level callers that already own the event iterable must reject protocol failures.
    var rejected = false
        private set

    private fun message(reason: StopReason? = stop, failure: String? = error) = Message(buildJsonObject {
        initial.fields.forEach { (key, value) -> if (key != "errorMessage") put(key, value) }
        put("content", JsonArray(blocks.toList()))
        put("usage", usage)
        put("stopReason", reason?.wire ?: "pending")
        rawStop?.let { put("rawStopReason", it) }
        responseId?.let { put("responseId", it) }
        failure?.let { put("errorMessage", it) }
        updateEffort?.let { put("providerThinkingLevel", it) }
        if (diagnostics.isNotEmpty()) put("diagnostics", JsonArray(diagnostics))
    })

    override fun failure(reason: StopReason, error: String) = message(reason, error)

    override suspend fun httpFailure(status: Int, body: Flow<ByteArray>): String? {
        if (status != 429) return null
        // Inspect only small rate-limit responses. Never retain or echo free-form error text.
        return withTimeoutOrNull(1_000) {
            val bytes = ByteArray(16 * 1024)
            var offset = 0
            body.takeWhile { chunk ->
                if (chunk.size > bytes.size - offset) false
                else {
                    chunk.copyInto(bytes, offset)
                    offset += chunk.size
                    true
                }
            }.collect()
            val root = Json.parseToJsonElement(bytes.decodeToString(0, offset)).jsonObject
            val code = (root["error"] as? JsonObject)?.string("code") ?: return@withTimeoutOrNull null
            knownResponsesError(code)
        }
    }

    override suspend fun start() = emit(AssistantFrame("start", message()))

    private suspend fun frame(slot: ResponsesSlot, phase: String, delta: String? = null) {
        val index = slot.index
        blocks[index] = slot.block
        emit(AssistantFrame("${slot.channel}_$phase", message(), buildJsonObject {
            put("contentIndex", index)
            delta?.let { put("delta", it) }
            if (phase == "end") {
                if (slot.isCall) put("toolCall", slot.block)
                else put("content", slot.block.getValue(slot.channel))
            }
        }))
    }

    private suspend fun open(index: Int, item: JsonObject): ResponsesSlot? {
        val previous = active[index]
        if (previous != null) {
            if (previous.isCall) rejectUnfinished(previous) else reject("Overlapping OpenAI Responses output items")
            return null
        }
        val slot = ResponsesSlot.create(item, blocks.size, grammarProperties()) ?: return null
        if (slot.isCall) check(calls.add(requireNotNull(item.string("call_id"))))
        active[index] = slot
        blocks.add(slot.block)
        frame(slot, "start")
        return slot
    }

    override suspend fun chunk(chunk: JsonObject) {
        if (terminal) return
        onProviderStreamEvent?.invoke(chunk)
        val type = requireNotNull(chunk.string("type"))
        val index = chunk["output_index"]?.jsonPrimitive?.int?.also { require(it >= 0) } ?: -1
        val slot = active[index]
        val response = chunk["response"] as? JsonObject
        val item = chunk["item"] as? JsonObject
        when (type) {
            "response.created" -> recordResponseId(response)
            "response.output_item.added", "response.output_item.done" -> {
                requireNotNull(item)
                if (item.string("type") == "message" && item.string("phase") == "final_answer") stop = StopReason.STOP
                if (type == "response.output_item.added") {
                    open(index, item)
                    return
                }
                val target = slot ?: open(index, item) ?: return
                target.complete(item)?.let { frame(target, "delta", it) }
                if (target.isCall && item.string("status") == "incomplete") incompleteCall = target
                if (target.channel == "thinking") item.string("id")?.let { reasoning[it] = target.index }
                frame(target, "end")
                active.remove(index)
            }
            "response.completed", "response.incomplete", "response.done" ->
                complete(requireNotNull(response), type)
            "response.failed", "error", "response.cancelled" -> {
                rawStop = if (type == "response.cancelled") "cancelled" else "failed"
                recordResponseId(response)
                val problem = (response?.get("error") as? JsonObject) ?: chunk
                reject(knownResponsesError(problem.string("code")) ?: "OpenAI Responses failed")
            }
            "response.reasoning_text.delta", "response.reasoning_summary_text.delta",
            "response.reasoning_summary_part.done", "response.output_text.delta", "response.refusal.delta",
            "response.function_call_arguments.delta", "response.function_call_arguments.done",
            "response.custom_tool_call_input.delta", "response.custom_tool_call_input.done" -> {
                if (slot == null) {
                    check(!type.startsWith("response.function_call") && !type.startsWith("response.custom_tool"))
                    return
                }
                slot.delta(type, chunk)?.let { frame(slot, "delta", it) }
            }
        }
    }

    private fun recordResponseId(response: JsonObject?) {
        val id = response?.string("id") ?: return
        require(responseId == null || responseId == id)
        responseId = id
    }

    private fun complete(response: JsonObject, type: String) {
        terminal = true
        recordResponseId(response)
        val status = response.string("status") ?: if (type == "response.incomplete") "incomplete" else "completed"
        require(type != "response.incomplete" || status == "incomplete")
        require(status in setOf("completed", "incomplete", "cancelled", "failed"))
        val detail = (response["incomplete_details"] as? JsonObject)?.string("reason")
            ?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,63}")) }
        rawStop = if (detail == null) status else "$status.$detail"
        val problem = response["error"] as? JsonObject
        stop = when {
            problem != null || status == "failed" || status == "cancelled" -> {
                error = knownResponsesError(problem?.string("code")) ?: "OpenAI Responses failed"
                StopReason.ERROR
            }
            status == "incomplete" && detail == "max_output_tokens" -> StopReason.LENGTH
            status == "incomplete" -> {
                error = detail?.let { "Response incomplete: $it" } ?: "Response incomplete without a provider reason"
                StopReason.ERROR
            }
            calls.isNotEmpty() -> StopReason.TOOL_USE
            else -> StopReason.STOP
        }
        if (stop == StopReason.TOOL_USE) {
            (incompleteCall ?: active.values.firstOrNull { it.isCall })?.let(::rejectUnfinished)
        }
        val multiplier = model.responsesMultiplier(response.string("service_tier") ?: serviceTier)
        val counts = response["usage"] as? JsonObject
        usage = when {
            counts != null -> counts.responsesUsage(model, multiplier)
            // A terminal response without usage still reprices the caller's existing counters.
            model.fields["cost"] is JsonObject -> JsonObject(usage + ("cost" to calculateCost(model, usage, multiplier)))
            else -> usage
        }
        // Some providers return the replay token only on the terminal event.
        for (item in response.objects("output")) {
            if (stop == StopReason.STOP || stop == StopReason.TOOL_USE) {
                if (item.string("type") in setOf("function_call", "custom_tool_call")) {
                    require(item.string("call_id") in calls && item.string("status") != "incomplete")
                }
            }
            if (item.string("type") != "reasoning") continue
            val encrypted = item.string("encrypted_content")?.takeIf { it.isNotEmpty() } ?: continue
            val position = reasoning[item.string("id")] ?: continue
            val block = blocks[position]
            val signature = Json.parseToJsonElement(block.getValue("thinkingSignature").jsonPrimitive.content).jsonObject
            if (signature.string("encrypted_content").isNullOrEmpty()) {
                val updated = JsonObject(signature + ("encrypted_content" to JsonPrimitive(encrypted)))
                blocks[position] = JsonObject(block + ("thinkingSignature" to JsonPrimitive(updated.toString())))
            }
        }
        val removals = response.objects("input_transformations").filter {
            it.string("type") == "reasoning" && it.string("action") == "removed" && it.string("reason") != "turn_boundary"
        }
        if (removals.isNotEmpty()) diagnostics = diagnostics + buildJsonObject {
            put("type", "openai_input_transformations")
            put("timestamp", nowMs())
            putJsonObject("details") {
                putJsonArray("transformations") {
                    val fields = setOf("type", "id", "action", "reason")
                    removals.forEach { add(JsonObject(it.filterKeys(fields::contains))) }
                }
            }
        }
    }

    private fun rejectUnfinished(slot: ResponsesSlot) {
        val call = ToolCall(slot.block)
        reject("OpenAI Responses stream completed with an unfinished tool call: ${call.name} (${call.id})")
    }

    private fun reject(message: String) {
        terminal = true
        rejected = true
        stop = StopReason.ERROR
        error = message
    }

    override suspend fun finish(): Message {
        if (!terminal) reject("OpenAI Responses stream ended before a terminal response event")
        return message()
    }
}

private fun Model.responsesMultiplier(tier: String?): Double = when {
    tier == "flex" -> 0.5
    tier == "priority" || (tier == "fast" && api != "openai-codex-responses") -> if (id == "gpt-5.5") 2.5 else 2.0
    else -> 1.0
}

private fun JsonObject.responsesUsage(model: Model, multiplier: Double): JsonObject {
    fun JsonObject.count(key: String) = string(key)?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
    val details = this["input_tokens_details"] as? JsonObject
    val read = details?.count("cached_tokens") ?: 0
    val write = details?.count("cache_write_tokens") ?: 0
    val prompt = count("input_tokens")
    val output = count("output_tokens")
    val reasoning = (this["output_tokens_details"] as? JsonObject)?.count("reasoning_tokens") ?: 0L
    return model.usage(
        (prompt - read - write).coerceAtLeast(0), output, read, write, reasoning,
        totalTokens = string("total_tokens")?.toLongOrNull() ?: 0L, multiplier = multiplier,
    )
}

// Only recognized error codes may cross the model boundary. Provider messages can echo secrets.
private fun knownResponsesError(code: String?): String? = when (code) {
    "subscription_sharing_usage_limit_exceeded" ->
        "$code: Usage limit reached.\nCheck your ChatGPT usage: https://chatgpt.com/settings/usage"
    "subscription_sharing_workplace_individual_usage_limit_exceeded" ->
        "$code: Workspace usage limit reached. Ask your workspace admin to increase it at admin.openai.com."
    "context_length_exceeded", "rate_limit_exceeded", "invalid_api_key", "server_error" ->
        "OpenAI Responses failed: $code"
    else -> null
}
