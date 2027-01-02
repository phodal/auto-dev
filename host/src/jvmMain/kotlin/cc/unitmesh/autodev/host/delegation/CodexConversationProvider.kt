package cc.unitmesh.autodev.host.delegation

import kotlinx.serialization.json.*
import java.nio.file.Path

/** Existing persistent threads only. The profile and workspace are fixed by the host. */
class CodexConversationProvider internal constructor(
    override val binding: BindingRef,
    private val workspace: Path,
    private val rpc: CodexRpc,
) : ConversationProvider, ResultReader, ExactCancellation, AutoCloseable {
    constructor(binding: BindingRef, executable: Path, workspace: Path, home: Path) : this(
        binding, workspace.toRealPath(), CodexAppServer(executable.toRealPath(), workspace.toRealPath(), home.toRealPath()),
    )

    private val sources = setOf("cli", "exec", "appServer", "vscode")

    override suspend fun threads(page: PageRequest): ThreadPage {
        val reply = rpc.call("thread/list", buildJsonObject {
            put("cwd", workspace.toString())
            put("archived", false)
            put("limit", page.limit)
            putJsonArray("modelProviders") {}
            putJsonArray("sourceKinds") { sources.forEach { add(it) } }
            page.cursor?.let { put("cursor", it) }
        })
        return ThreadPage(reply.array("data").map { it.summary() }, reply.text("nextCursor"))
    }

    private fun JsonObject.summary(expected: String? = null): ExternalThread {
        val id = id("id")
        verify(expected == null || id == expected)
        if (text("cwd") != workspace.toString() || this["ephemeral"] != JsonPrimitive(false) ||
            text("source") !in sources || (this["parentThreadId"] ?: JsonNull) != JsonNull) throw AccessDenied()
        return ExternalThread(id, text("name") ?: text("preview").orEmpty().take(160))
    }

    private suspend fun read(thread: String) = rpc.call("thread/read", buildJsonObject {
        put("threadId", thread)
        put("includeTurns", false)
    }).getValue("thread").jsonObject.summary(thread)

    private suspend fun turns(thread: String, page: PageRequest) = rpc.call("thread/turns/list", buildJsonObject {
        put("threadId", thread)
        put("sortDirection", "desc")
        put("limit", page.limit)
        put("itemsView", "full")
        page.cursor?.let { put("cursor", it) }
    })

    override suspend fun history(thread: String, page: PageRequest): HistoryPage {
        val summary = read(thread)
        val result = turns(thread, page)
        val messages = result.array("data").asReversed().flatMap { turn ->
            turn.array("items").mapNotNull { item ->
                when (item.text("type")) {
                    "userMessage" -> item.array("content").filter { it.text("type") == "text" }
                        .mapNotNull { it.text("text") }.joinToString("\n").takeIf { it.isNotBlank() }
                        ?.let { ExternalMessage(Speaker.USER, it) }
                    "agentMessage" -> item.text("text")?.let { ExternalMessage(Speaker.ASSISTANT, it) }
                    else -> null
                }
            }
        }
        return HistoryPage(summary, messages, result.text("nextCursor"))
    }

    override suspend fun send(thread: String, key: ExecutionRef, prompt: String, beforeSend: suspend () -> Unit): Observation {
        read(thread)
        val resume = rpc.call("thread/resume", buildJsonObject {
            put("threadId", thread)
            put("sandbox", "read-only")
            put("approvalPolicy", "never")
            put("excludeTurns", true)
        })
        val loaded = resume.getValue("thread").jsonObject
        loaded.summary(thread)
        verify(resume.text("cwd") == workspace.toString() && resume.text("approvalPolicy") == "never" &&
            resume["sandbox"]?.jsonObject?.text("type") == "readOnly")
        check(loaded["status"]?.jsonObject?.text("type") == "idle") { "Codex 线程未空闲，尚未发送消息" }
        beforeSend()
        val turn = rpc.call("turn/start", buildJsonObject {
            put("threadId", thread)
            put("clientUserMessageId", key.id)
            putJsonArray("input") {
                addJsonObject { put("type", "text"); put("text", prompt); putJsonArray("text_elements") {} }
            }
        }).getValue("turn").jsonObject
        return Observation(NativeRun(binding.target, turn.id("id"), thread), turn.state())
    }

    private fun JsonObject.state() = when (text("status")) {
        "completed" -> State.COMPLETED
        "interrupted" -> State.CANCELLED
        "failed" -> State.FAILED
        "inProgress" -> State.RUNNING
        else -> State.UNCONFIRMED
    }

    private suspend fun find(native: NativeRun): JsonObject? {
        val thread = native.thread ?: throw InvalidReceipt()
        verify(native.target == binding.target)
        read(thread)
        return turns(thread, PageRequest(limit = 20)).array("data").singleOrNull { it.text("id") == native.run }
    }

    override suspend fun observe(native: NativeRun) = Observation(native, find(native)?.state() ?: State.UNCONFIRMED)

    override suspend fun result(native: NativeRun): Answer? {
        val turn = find(native)?.takeIf { it.state() == State.COMPLETED } ?: return null
        val message = turn.array("items").lastOrNull {
            it.text("type") == "agentMessage" && it.text("phase") != "commentary"
        }
        return message?.text("text")?.takeIf(String::isNotBlank)?.let { Answer(native, it) }
    }

    override suspend fun cancel(native: NativeRun, beforeInterrupt: suspend () -> Unit): Observation {
        val view = observe(native)
        if (view.state != State.RUNNING) return view
        beforeInterrupt()
        rpc.call("turn/interrupt", buildJsonObject {
            put("threadId", native.thread)
            put("turnId", native.run)
        })
        return observe(native)
    }

    override fun close() { (rpc as? AutoCloseable)?.close() }
}
