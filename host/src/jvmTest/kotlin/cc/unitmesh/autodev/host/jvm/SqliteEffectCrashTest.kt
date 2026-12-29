package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.durable.TaskStatus
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.DurableRuntime
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import cc.unitmesh.autodev.host.STABLE_OPERATION_ATTEMPT
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A fresh JVM dies at a named durable boundary. The parent never infers a receipt from the counter. */
class SqliteEffectCrashTest {
    private val schema: JsonObject = Json.parseToJsonElement(
        """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
    ) as JsonObject
    private val args: JsonObject = buildJsonObject { put("target", "note") }
    private val model = Model("fixture", "local", "test")

    private class Fixture(
        val root: Path,
        val database: Path,
        val binding: ExecutionBinding,
    ) {
        val counter: Path = Path.of(binding.workspace).resolve("counter.txt")

        // Independent effect file: every write appends exactly one byte.
        fun effects(): Long = if (Files.isRegularFile(counter)) Files.size(counter) else 0L

        fun appendEffect() = Files.write(
            counter, byteArrayOf(1), StandardOpenOption.CREATE, StandardOpenOption.APPEND,
        )
    }

    private fun host(fixture: Fixture, session: DurableSession, stream: ModelStream, write: () -> Unit): ExecutionHost {
        val tool = AgentTool(ToolDeclaration("change", "change", schema)) { _, _, _, _ ->
            write()
            ToolResult.text("wrote one byte")
        }
        return ExecutionHost(
            fixture.binding, session.manager, model, stream,
            listOf(Registration(tool, Effect.WRITE, "1")), Authorizer { Permission.Allow },
            durable = DurableRuntime(session.store, session.lease),
        )
    }

    private fun child(fixture: Fixture, mode: String) {
        fun halt() {
            println("BOUNDARY $mode")
            System.out.flush()
            Runtime.getRuntime().halt(137)
        }
        val store = SqliteDurableStore.open(fixture.database) { 1_000L }
        val session = DurableSession.open(store, fixture.binding, owner = "child", heartbeat = { AutoCloseable {} })
        val stream = ModelStream { request, _ ->
            if (request.messages.any { it.role == "toolResult" }) {
                Message.assistant(model, listOf(textBlock("stopped")))
            } else {
                Message.assistant(model, listOf(ToolCall("call-write-1", "change", args).fields), StopReason.TOOL_USE)
            }
        }
        val host = host(fixture, session, stream) {
            if (mode == "before") halt()
            fixture.appendEffect()
            if (mode == "after") halt()
        }
        val result = runBlocking { host.prompt("go", "req-crash") }
        check(mode == "lost" && result.messages.last().text == "stopped")
        halt()
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val root = Path.of(args[0])
            val binding = ExecutionBinding("parent", args[2], "local", args[1])
            SqliteEffectCrashTest().child(Fixture(root, root.resolve("sessions/autodev.sqlite"), binding), args[3])
        }
    }

    private fun fixture(block: (Fixture) -> Unit) {
        val root = Files.createTempDirectory("autodev-effect-crash-").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("repo"))
            val binding = ExecutionBinding("parent", "crash-session", "local", workspace.toString())
            block(Fixture(root, root.resolve("sessions").resolve("autodev.sqlite"), binding))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun crashChild(fixture: Fixture, mode: String) {
        val log = fixture.root.resolve("child.log").toFile()
        val marker = "BOUNDARY $mode"
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            javaBin, "-cp", System.getProperty("java.class.path"),
            SqliteEffectCrashTest::class.java.name, fixture.root.toString(),
            fixture.binding.workspace, fixture.binding.sessionId, mode,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "child process timed out")
            assertEquals(137, process.exitValue(), log.readText())
        } finally {
            // Destroy on timeout as well; a halted child is already gone.
            if (process.isAlive) process.destroyForcibly()
        }
        assertTrue(log.readText().contains(marker), "child must report $marker")
    }

    private fun runCrashCase(mode: String, expectedEffects: Long) = fixture { fixture ->
        crashChild(fixture, mode)
        assertEquals(expectedEffects, fixture.effects())
        val committed = mode == "lost"
        val id = fixture.binding.sessionId
        SqliteDurableStore.open(fixture.database) { 50_000L }.use { store ->
            DurableSession.open(store, fixture.binding, createIfMissing = false, owner = "parent").use { session ->
                var parentWrites = 0
                val seen = mutableListOf<Message?>()
                val stream = ModelStream { request, _ ->
                    seen += request.messages.lastOrNull { it.role == "toolResult" }
                    Message.assistant(model, listOf(textBlock("recovered")))
                }
                val host = host(fixture, session, stream) { parentWrites++ }
                try {
                    runBlocking {
                        val submission = assertNotNull(store.findSubmission(id, "req-crash"))
                        assertEquals(if (committed) "completed" else "pending", submission["status"]?.jsonPrimitive?.content)
                        val attempt = submission["attemptId"]!!.jsonPrimitive.content
                        val receipt = assertNotNull(store.lookupReceipt(id, STABLE_OPERATION_ATTEMPT, "call-write-1"))
                        assertEquals(committed, receipt.result != null)
                        val result = host.prompt("go", "req-crash")
                        assertEquals(attempt, result.attempt.id)
                        assertEquals(if (committed) "stopped" else "recovered", result.messages.last().text)
                        assertEquals(TaskStatus.COMPLETED, store.lookupTask(id, attempt)?.status)
                        val tool = assertNotNull(store.lookupTask(id, "call-write-1"))
                        assertEquals(attempt, tool.ownerTaskId)
                        assertEquals(if (committed) TaskStatus.COMPLETED else TaskStatus.INTERRUPTED, tool.status)
                        if (!committed) {
                            val unknown = assertNotNull(seen.single())
                            assertTrue(unknown.text.contains("unknown", ignoreCase = true))
                            assertEquals("true", unknown.fields["isError"]?.jsonPrimitive?.content)
                        }
                        assertEquals(result, host.prompt("go", "req-crash"))
                        assertEquals(if (committed) 0 else 1, seen.size)
                        assertEquals(0, parentWrites)
                        assertEquals(expectedEffects, fixture.effects())
                        assertEquals(receipt, store.lookupReceipt(id, STABLE_OPERATION_ATTEMPT, "call-write-1"))
                    }
                } finally {
                    host.close()
                }
            }
        }
    }

    @Test fun crashBeforeEffectKeepsClaimUnknown() = runCrashCase("before", 0)
    @Test fun crashAfterEffectDoesNotRepeatTheWrite() = runCrashCase("after", 1)
    @Test fun lostResponseReplaysCommittedSubmissionAcrossProcesses() = runCrashCase("lost", 1)
}
