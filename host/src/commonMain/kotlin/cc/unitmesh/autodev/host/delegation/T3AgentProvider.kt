package cc.unitmesh.autodev.host.delegation

import kotlinx.serialization.json.*

fun interface T3Client {
    suspend fun call(name: String, arguments: JsonObject): JsonObject
}

/** The binding target is a single authorized T3 project, not an arbitrary thread. */
class T3AgentProvider(
    override val binding: BindingRef,
    private val client: T3Client,
    private val providerInstance: String,
    private val model: String,
) : AgentProvider, ConversationProvider, ResultReader, ExactCancellation, SubmissionLookup {
    init { require(providerInstance.isNotBlank() && model.isNotBlank()) }

    override suspend fun threads(page: PageRequest): ThreadPage {
        val result = client.call("t3_thread_list", buildJsonObject {
            put("projectId", binding.target)
            put("limit", page.limit)
            page.cursor?.let { put("cursor", it.toInt().also { n -> require(n >= 0) }) }
        })
        verify(result.text("projectId") == binding.target)
        return ThreadPage(result.array("threads").map { it.summary() }, result.cursor("nextCursor"))
    }

    private fun JsonObject.summary(): ExternalThread {
        verify(text("projectId") == binding.target)
        return ExternalThread(id("threadId"), text("title").orEmpty())
    }

    override suspend fun history(thread: String, page: PageRequest): HistoryPage {
        val reply = read(thread, messages = true, page = page)
        val messages = reply.array("items").mapNotNull { item ->
            if (!item.local(thread)) return@mapNotNull null
            val role = when (item.text("type")) {
                "assistant_message" -> Speaker.ASSISTANT
                "user_message" -> Speaker.USER
                else -> return@mapNotNull null
            }
            ExternalMessage(role, item.text("text") ?: return@mapNotNull null, item["textTruncated"] == JsonPrimitive(true))
        }
        return HistoryPage(reply.getValue("thread").jsonObject.summary(), messages, reply.cursor("earlierPosition"))
    }

    private fun JsonObject.cursor(field: String) = (get(field) as? JsonPrimitive)?.intOrNull?.toString()

    private fun JsonObject.local(thread: String) = text("sourceThreadId") == thread && text("visibility") == "local" &&
        (get("subagentId") == null || get("subagentId") == JsonNull)

    override suspend fun send(thread: String, key: ExecutionRef, prompt: String, beforeSend: suspend () -> Unit): Observation {
        val detail = read(thread).getValue("thread").jsonObject
        if (detail["readOnly"] == JsonPrimitive(true) || detail["archived"] != JsonPrimitive(false) ||
            detail.text("providerInstanceId") != providerInstance || detail.text("model") != model) throw AccessDenied()
        beforeSend()
        val receipt = client.call("t3_thread_send", buildJsonObject {
            put("threadId", thread)
            put("mode", "queue")
            put("message", prompt)
            put("clientRequestId", key.id)
        })
        verify(receipt.text("threadId") == thread && receipt.text("delivery") in setOf("started", "queued"))
        return Observation(NativeRun(binding.target, receipt.id("runId"), thread), receipt.state())
    }

    override suspend fun submit(key: ExecutionRef, prompt: String): Observation {
        val receipt = client.call("t3_thread_launch", buildJsonObject {
            put("projectId", binding.target)
            put("clientRequestId", key.id)
            put("message", prompt)
            put("title", prompt.take(80).trimEnd { it.isHighSurrogate() })
            putJsonObject("modelSelection") {
                put("instanceId", providerInstance)
                put("model", model)
            }
        })
        verify(receipt.text("projectId") == binding.target)
        return Observation(NativeRun(binding.target, receipt.id("runId"), receipt.id("threadId")), receipt.state())
    }

    override suspend fun lookup(key: ExecutionRef): Observation? {
        val page = client.call("t3_thread_list", buildJsonObject {
            put("projectId", binding.target)
            put("clientRequestId", key.id)
        })
        verify(page.text("projectId") == binding.target)
        if (page["nextCursor"] != null && page["nextCursor"] != JsonNull) return null
        val match = page.array("threads").singleOrNull() ?: return null
        verify(match.text("projectId") == binding.target)
        val thread = match.id("threadId")
        val first = read(thread).array("recentRuns").singleOrNull { it["ordinal"] == JsonPrimitive(1) } ?: return null
        return Observation(NativeRun(binding.target, first.id("runId"), thread), first.state())
    }

    override suspend fun observe(native: NativeRun) = control(native, null)
    override suspend fun cancel(native: NativeRun, beforeInterrupt: suspend () -> Unit) = control(native, beforeInterrupt)

    private suspend fun control(native: NativeRun, guard: (suspend () -> Unit)?): Observation {
        val thread = threadId(native)
        val detail = read(thread)["thread"]!!.jsonObject
        guard?.invoke()
        val interrupt = guard != null
        val reply = client.call(if (interrupt) "t3_thread_interrupt" else "t3_thread_wait", buildJsonObject {
            put("threadId", thread)
            put("runId", native.run)
            if (interrupt) put("stop", false) else put("timeoutMs", 1000)
        })
        verify(reply.text("threadId") == thread && reply.text("runId") == native.run)
        val state = reply.state()
        val pending = (detail["pendingRequestCount"] as? JsonPrimitive)?.intOrNull ?: 0
        val waiting = state == State.RUNNING && pending > 0 && detail.text("latestRunId") == native.run &&
            (detail.text("activeRunId") == null || detail.text("activeRunId") == native.run)
        return Observation(native, if (waiting) State.WAITING_FOR_USER else state)
    }

    override suspend fun result(native: NativeRun): Answer? {
        val thread = threadId(native)
        val message = read(thread, messages = true).array("items").lastOrNull {
            it.local(thread) && it.text("runId") == native.run && it.text("type") == "assistant_message"
        } ?: return null
        if (message.text("status") != "completed" ||
            (message.containsKey("textTruncated") && message["textTruncated"] != JsonPrimitive(false))) return null
        return message.text("text")?.takeIf(String::isNotBlank)?.let { Answer(native, it) }
    }

    private fun threadId(native: NativeRun): String {
        verify(native.target == binding.target)
        return native.thread ?: throw InvalidReceipt()
    }

    private suspend fun read(thread: String, messages: Boolean = false, page: PageRequest? = null): JsonObject {
        val page = client.call("t3_thread_read", buildJsonObject {
            put("threadId", thread)
            put("view", "messages")
            put("limit", page?.limit ?: if (messages) 100 else 1)
            page?.cursor?.let { put("beforePosition", it.toInt().also { n -> require(n >= 0) }) }
            put("maxCharsPerItem", if (messages) 20000 else 1)
        })
        val row = page["thread"] as? JsonObject ?: throw InvalidReceipt()
        verify(row.text("projectId") == binding.target && row.text("threadId") == thread)
        return page
    }

    private fun JsonObject.state() = when (text("status")) {
        "queued" -> State.ACCEPTED
        "starting", "preparing", "running", "interrupt_requested" -> State.RUNNING
        "waiting" -> State.WAITING_FOR_USER
        "completed" -> State.COMPLETED
        "interrupted", "cancelled" -> State.CANCELLED
        "failed", "rolled_back" -> State.FAILED
        else -> State.UNCONFIRMED
    }
}

internal fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.id(name: String) = text(name)?.takeIf { it.isNotBlank() } ?: throw InvalidReceipt()
internal fun JsonObject.array(name: String) = (get(name) as? JsonArray)?.map {
    it as? JsonObject ?: throw InvalidReceipt()
} ?: throw InvalidReceipt()
internal fun verify(condition: Boolean) { if (!condition) throw InvalidReceipt() }
