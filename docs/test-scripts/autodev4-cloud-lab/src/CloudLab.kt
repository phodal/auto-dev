package lab

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.DurableSession
import cc.unitmesh.autodev.host.jvm.toolsFrom
import cc.unitmesh.autodev.storage.postgres.PostgresDurableStore
import cc.unitmesh.autodev.worker.RemoteExecutionEnv
import cc.unitmesh.autodev.worker.defaultWorkerClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

// Only fixed local fixtures are visible to the provider and worker.
internal fun env(key: String) = requireNotNull(System.getenv(key)) { "Missing $key" }
internal fun jdbc() = env("LAB_PG").also { require(it.startsWith("jdbc:postgresql://127.0.0.1:")) }
internal fun record(event: String) {
    Files.writeString(Path.of(env("LAB_TRACE")), "$event\n", CREATE, APPEND)
    println(event)
    System.out.flush()
}
internal fun crash(at: String): Nothing {
    record("HALT $at")
    Runtime.getRuntime().halt(73)
    error("unreachable")
}
internal object Effects {
    private val first = env("LAB_ACTION") == "start"
    fun <T> session(
        id: String,
        create: Boolean = true,
        block: suspend (DurableSession, ExecutionEnv) -> T,
    ): T = runBlocking {
        val binding = ExecutionBinding("lab-owner", id, "lab-worker", "/logical-project")
        val url = env("LAB_WORKER").also { require(it.startsWith("http://127.0.0.1:")) }
        defaultWorkerClient().use { http ->
            val remote = RemoteExecutionEnv(binding.target, url, http, env("AUTODEV4_WORKER_TOKEN"))
            PostgresDurableStore.open(jdbc() + "&password=" + env("PGPASSWORD")).use { store ->
                DurableSession.open(store, binding, createIfMissing = create,
                    owner = "jvm-${ProcessHandle.current().pid()}", ttlMillis = 2500).use { opened ->
                    block(opened, remote)
                }
            }
        }
    }

    suspend fun plan(
        opened: DurableSession, remote: ExecutionEnv, test: String,
        beforeModel: suspend () -> Unit = {},
    ): String {
        val id = opened.binding.sessionId
        val model = Model(buildJsonObject {
            put("baseUrl", env("LAB_MODEL_URL").also { require(it.startsWith("http://127.0.0.1:")) })
            put("id", env("LAB_MODEL")); put("provider", "local"); put("api", "openai-completions")
        })
        val delegate = ModelStreams.builtIn().boundTo(model)
        val stream = ModelStream { request, emit ->
            beforeModel()
            record("MODEL_REQUEST")
            val reply = delegate.stream(request, emit)
            record("MODEL_RETURN ${reply.stopReason}")
            if (test == "model" && first) crash("model-return-before-journal")
            reply
        }
        val file = "$id.txt"
        val host = ExecutionHost(opened.binding, opened.manager, model, stream,
            toolsFrom(remote, setOf(Effect.READ)).filter { it.tool.name == "read" },
            Authorizer { op ->
                if (op.effect == Effect.READ && op.toolName == "read" && op.arguments["path"]?.jsonPrimitive?.content == file) {
                    record("READ_AUTHORIZED")
                    Permission.Allow
                } else Permission.Deny("Only the assigned file is allowed")
            }, opened.receipts, options = buildJsonObject { put("temperature", 0.0); put("maxTokens", 512) },
            durable = DurableRuntime(opened.store, opened.lease), executionEnv = remote)
        try {
            val req = "request-1"
            val prompt = "Call read exactly once on the relative path $file. Reply with the exact code from the file and nothing else."
            val prior = opened.store.findSubmission(id, req)
            record("PLAN ${prior?.get("status")?.jsonPrimitive?.content ?: "fresh"}")
            val result = if (prior?.get("status")?.jsonPrimitive?.content == "pending") host.resume() else host.prompt(prompt, req)
            check(!result.aborted)
            if (prior != null) check(result.attempt.id == prior.getValue("attemptId").jsonPrimitive.content)
            val marker = env("LAB_MARKER")
            check(result.messages.last().text.contains(marker)) { "The model did not return the fixture marker" }
            val journal = checkNotNull(opened.store.load(id)).entries.mapNotNull { it["message"] as? JsonObject }
            check(journal.count { it["role"]?.jsonPrimitive?.content == "user" } == 1)
            check(journal.any { it["role"]?.jsonPrimitive?.content == "toolResult" && marker in it.toString() })
            record("PLAN_DONE ${result.attempt.id}")
            if (test == "commit" && first) crash("host-commit-before-engine-checkpoint")
            return result.attempt.id
        } finally { host.close() }
    }
}
