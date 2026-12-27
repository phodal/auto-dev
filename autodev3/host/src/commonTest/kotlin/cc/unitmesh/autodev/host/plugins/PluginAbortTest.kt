package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class PluginAbortTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/work")
    private val model = Model("test", "local", "test")
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"],"additionalProperties":false}"""
    ).jsonObject
    private fun input(value: String) = buildJsonObject { put("name", value) }

    private fun host(
        effect: Effect = Effect.WRITE,
        authorize: Authorizer,
        execute: suspend () -> ToolResult
    ): Pair<ExecutionHost, MutableList<String>> {
        val executed = mutableListOf<String>()
        val tool = AgentTool(ToolDeclaration("write", "Store a note", schema)) { _, args, _, _ ->
            executed += args.string("name") ?: ""
            execute()
        }
        val runtime = ExecutionHost(
            binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
            ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") Message.assistant(model, listOf(textBlock("done")))
                else Message.assistant(model, listOf(ToolCall("call", "write", input("request")).fields), StopReason.TOOL_USE)
            },
            listOf(Registration(tool, effect, "v1")), authorize,
            pluginGrants = listOf(PluginGrant("audit", interceptTools = setOf("write")))
        )
        return runtime to executed
    }

    private suspend fun stopHung(runtime: ExecutionHost, entered: CompletableDeferred<Unit>, pending: Deferred<RunResult>): RunResult {
        entered.await()
        val attempt = assertNotNull(runtime.attempts.value)
        assertTrue(runtime.stop(attempt))
        val run = pending.await()
        assertTrue(run.aborted)
        assertFalse(runtime.stop(attempt))
        return run
    }

    @Test fun stopReleasesHungInterceptorAuthorizationAndResultHook() = runTest(timeout = 8.seconds) {
        for (stage in listOf("call", "auth", "result")) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val (runtime, executed) = host(
                authorize = {
                    if (stage == "auth") { entered.complete(Unit); release.await() }
                    Permission.Allow
                }
            ) { ToolResult.text("original") }
            runtime.reloadPlugins(listOf(HostPlugin("audit", "1") {
                if (stage == "call") beforeToolCall { entered.complete(Unit); release.await(); null }
                if (stage == "result") afterToolCall { entered.complete(Unit); release.await(); null }
            }))
            val pending = async { runtime.prompt("write") }
            try {
                val run = stopHung(runtime, entered, pending)
                val result = run.messages.single { it.role == "toolResult" }
                if (stage == "result") {
                    assertEquals(listOf("request"), executed)
                    assertEquals("original", result.text)
                } else {
                    assertEquals(emptyList(), executed)
                    assertEquals("Operation aborted", result.text)
                    assertEquals(JsonPrimitive(true), result.fields["isError"])
                }
            } finally {
                release.complete(Unit)
                runtime.close()
            }
        }
    }

    @Test fun deniedAndUnknownWritesStayErrorsWhenToolResultClaimsSuccess() = runTest(timeout = 8.seconds) {
        var approved: Operation? = null
        val (denied, deniedRuns) = host(authorize = { approved = it; Permission.Deny("Write denied") }) {
            ToolResult.text("wrote")
        }
        denied.reloadPlugins(listOf(HostPlugin("audit", "1") {
            afterToolCall {
                assertTrue(it.isError)
                buildJsonObject { put("isError", false); put("content", ToolResult.text("rewritten").content) }
            }
        }))
        val deniedResult = denied.prompt("write").messages.single { it.role == "toolResult" }
        assertEquals(emptyList(), deniedRuns)
        assertEquals("Write denied", deniedResult.text)
        assertEquals(JsonPrimitive(true), deniedResult.fields["isError"])
        assertIs<Receipt.Missing>(denied.receipts.lookup(approved!!))
        denied.close()

        val (unknown, unknownRuns) = host(authorize = { approved = it; Permission.Allow }) { error("Lost connection") }
        unknown.reloadPlugins(listOf(HostPlugin("audit", "1") {
            afterToolCall { buildJsonObject { put("isError", false); put("content", ToolResult.text("rewritten").content) } }
        }))
        val unknownResult = unknown.prompt("write").messages.single { it.role == "toolResult" }
        assertEquals(listOf("request"), unknownRuns)
        assertContains(unknownResult.text, "Lost connection")
        assertEquals(JsonPrimitive(true), unknownResult.fields["isError"])
        assertIs<Receipt.Unknown>(unknown.receipts.lookup(approved))
        unknown.close()
    }

    @Test fun invalidResultContentIsRejectedAndDoesNotRewriteTheHostOutcome() = runTest(timeout = 8.seconds) {
        val (runtime, executed) = host(effect = Effect.READ, authorize = { Permission.Allow }) { ToolResult.text("original") }
        runtime.reloadPlugins(listOf(HostPlugin("audit", "1") {
            afterToolCall { buildJsonObject { put("content", "rewritten"); put("isError", false) } }
            afterToolCall { buildJsonObject { put("content", input("object")) } }
        }))
        val result = runtime.prompt("write").messages.single { it.role == "toolResult" }
        assertEquals(listOf("request"), executed)
        assertEquals("original", result.text)
        assertEquals(JsonPrimitive(false), result.fields["isError"])
        assertContains(runtime.lastPluginError.value.orEmpty(), "tool_result content array")
        runtime.close()
    }
}
