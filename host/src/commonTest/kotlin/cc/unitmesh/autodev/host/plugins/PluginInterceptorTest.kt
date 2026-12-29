package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class PluginInterceptorTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/work")
    private val model = Model("test", "local", "test")
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"],"additionalProperties":false}"""
    ).jsonObject
    private val log = mutableListOf<String>()
    private var executed = 0
    private var approved: Operation? = null

    private fun input(value: String) = buildJsonObject { put("name", value) }

    private fun host(
        grants: List<PluginGrant> = listOf(PluginGrant("audit", interceptTools = setOf("write"))),
        hooks: ToolHooks = ToolHooks(),
        allowed: Boolean = true
    ): ExecutionHost {
        val tool = AgentTool(ToolDeclaration("write", "Store a note", schema)) { _, args, _, _ ->
            executed++
            log.add("write:" + args.string("name"))
            ToolResult(buildJsonObject {
                put("content", JsonArray(listOf(textBlock("original"))))
                put("structuredContent", input("original"))
                put("details", input("metadata"))
            })
        }
        return ExecutionHost(
            binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
            ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") {
                    Message.assistant(model, listOf(textBlock("done")))
                } else {
                    val call = ToolCall("call", "write", input("request"))
                    Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE)
                }
            },
            listOf(Registration(tool, Effect.WRITE, "v1")),
            Authorizer { operation ->
                approved = operation
                log.add("auth:" + operation.arguments.string("name"))
                if (allowed) Permission.Allow else Permission.Deny("Write denied")
            }, hooks = hooks, pluginGrants = grants
        )
    }

    private suspend fun ExecutionHost.result() = prompt("write").messages.single { it.role == "toolResult" }

    @Test fun orderedInputChangesPrecedeAuthorizationAndPresentationNeverRewritesReceipts() = runTest {
        val runtime = host(hooks = ToolHooks(
            before = { log.add("policy:" + it.arguments.string("name")); null },
            after = { _, outcome ->
                log.add("redact:" + contentText(outcome.result.content))
                buildJsonObject { put("details", input("safe")) }
            }
        ))
        var end: ToolOutcome? = null
        runtime.subscribe { event, _ -> if (event is AgentEvent.ToolEnd) end = event.outcome }
        runtime.reloadPlugins(listOf(HostPlugin("audit", "1") {
            beforeToolCall { event ->
                assertEquals(input("request"), event.input)
                assertEquals("call", event.toolCallId)
                BeforeTool(arguments = input("amended"))
            }
            beforeToolCall { event ->
                assertEquals(input("amended"), event.input)
                BeforeTool(arguments = input("final"))
            }
            afterToolCall { event ->
                assertEquals(input("final"), event.call.input)
                assertEquals(input("original"), event.result.fields["structuredContent"])
                buildJsonObject { put("content", ToolResult.text("visible").content) }
            }
            afterToolCall { event ->
                assertFalse("structuredContent" in event.result.fields)
                assertEquals("visible", contentText(event.result.content))
                buildJsonObject { put("isError", true); put("terminate", true) }
            }
        }))
        val result = runtime.result()
        assertEquals(listOf("policy:final", "auth:final", "write:final", "redact:visible"), log)
        assertEquals(input("safe"), result.fields["details"])
        assertEquals("visible", result.text)
        assertEquals(JsonPrimitive(true), result.fields["isError"])
        val final = assertNotNull(end)
        assertFalse(final.result.terminate)
        assertFalse("structuredContent" in final.result.fields)
        val stored = assertIs<Receipt.Completed>(runtime.receipts.lookup(approved!!))
        assertEquals("original", contentText(stored.result.content))
        assertFalse(stored.result.isError)
        runtime.close()
    }

    @Test fun interceptionRequiresASeparateGrantAndNeverExposesOtherTools() = runTest {
        val listener = HostPlugin("audit", "1") {
            beforeToolCall { fail("No permission for ${it.toolName}") }
            afterToolCall { fail("No permission for ${it.call.toolName}") }
        }
        val observeOnly = host(listOf(PluginGrant("audit", observeEvents = true)))
        assertFailsWith<IllegalArgumentException> { observeOnly.reloadPlugins(listOf(listener)) }
        observeOnly.close()
        val other = host(listOf(PluginGrant("audit", interceptTools = setOf("read"))))
        other.reloadPlugins(listOf(listener))
        assertEquals("original", other.result().text)
        assertNull(other.lastPluginError.value)
        other.close()
    }

    @Test fun invalidRewritesBlockedDecisionsAndThrownErrorsAllFailBeforeEffects() = runTest {
        val runtime = host()
        val decisions = listOf<suspend (PluginToolCall) -> BeforeTool?>(
            { BeforeTool(arguments = JsonObject(emptyMap())) },
            { BeforeTool(block = true, reason = "blocked", terminate = true) },
            { error("hook error") }
        )
        for ((index, decision) in decisions.withIndex()) {
            runtime.reloadPlugins(listOf(HostPlugin("audit", index.toString()) {
                beforeToolCall(decision)
                afterToolCall { fail("No result hooks for rejected calls") }
            }))
            val result = runtime.result()
            assertEquals(JsonPrimitive(true), result.fields["isError"])
            when (index) {
                0 -> assertContains(result.text, "name")
                1 -> assertEquals("blocked", result.text)
                2 -> assertContains(result.text, "hook error")
            }
        }
        assertNull(approved)
        assertEquals(0, executed)
        runtime.close()
    }

    @Test fun successfulPreflightCannotBypassTheHostAndAResultHookErrorDoesNotBlockOthers() = runTest {
        val runtime = host(allowed = false)
        runtime.reloadPlugins(listOf(HostPlugin("audit", "1") {
            beforeToolCall { BeforeTool(arguments = input("revised")) }
            afterToolCall { buildJsonObject { put("content", "invalid") } }
            afterToolCall {
                assertTrue(it.isError)
                assertEquals("Write denied", contentText(it.result.content))
                buildJsonObject { put("details", input("logged")) }
            }
        }))
        val result = runtime.result()
        assertEquals(input("revised"), approved?.arguments)
        assertEquals(input("logged"), result.fields["details"])
        assertEquals(0, executed)
        assertContains(runtime.lastPluginError.value.orEmpty(), "tool_result")
        assertIs<Receipt.Missing>(runtime.receipts.lookup(approved!!))
        runtime.close()
    }
}
