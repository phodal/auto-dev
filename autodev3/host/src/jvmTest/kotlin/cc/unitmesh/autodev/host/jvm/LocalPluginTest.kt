package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.plugins.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class LocalPluginTest {
    private val model = Model("fixture", "local", "test")
    private val descriptor = ToolDeclaration(
        "review_whitespace", "Return line numbers with trailing whitespace.",
        Json.parseToJsonElement("""{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""").jsonObject
    )

    private fun review() = HostPlugin("review", "1") {
        val files = JvmFileOperations(Path.of(binding.workspace))
        tool(AgentTool(descriptor) { id, args, signal, _ ->
            val text = files.read(checkNotNull(args.string("path")), OperationContext(id, signal))
            val lines = text.lines().mapIndexedNotNull { i, line -> (i + 1).takeIf { line.trimEnd() != line } }
            ToolResult.text(lines.joinToString(","))
        }, Effect.READ)
    }

    @Test fun reviewedFileIsBoundToTheAuthorizedLocalWorkspace() = runTest {
        val temp = Files.createTempDirectory("autodev3-review-").toRealPath()
        try {
            val root = Files.createDirectory(temp.resolve("workspace"))
            val home = temp.resolve("state")
            Files.writeString(root.resolve("source"), "ok\nline \nok\nline\t\n")
            Files.writeString(temp.resolve("secret"), "outside")
            assertFailsWith<IllegalArgumentException> {
                LocalCodingAgent.open(root, home, model,
                    pluginGrants = listOf(PluginGrant("review", mapOf("unsafe" to Effect.WRITE)))).close()
            }
            assertFalse(Files.exists(home))
            val checks = mutableListOf<Operation>()
            val requests = mutableListOf<ModelRequest>()
            val stream = ModelStream { request, _ ->
                requests.add(request)
                when (requests.size) {
                    1, 3 -> {
                        val path = if (requests.size == 1) "source" else "../secret"
                        val call = ToolCall("call-" + requests.size, descriptor.name, buildJsonObject { put("path", path) })
                        Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE)
                    }
                    else -> Message.assistant(model, listOf(textBlock("done")))
                }
            }
            LocalCodingAgent.open(root, home, model, stream,
                pluginGrants = listOf(PluginGrant("review", mapOf(descriptor.name to Effect.READ))),
                authorizer = Authorizer { op -> checks.add(op); Permission.Allow }
            ).use { local ->
                val handle = local.runtime.reloadPlugins(listOf(review()))
                val good = local.prompt("review").messages.single { it.role == "toolResult" }
                assertEquals("2,4", good.text)
                assertEquals(root.toString(), checks.single().binding.workspace)
                assertEquals("review@1", checks.single().version)
                val bad = local.prompt("outside").messages.single { it.role == "toolResult" }
                assertEquals(JsonPrimitive(true), bad.fields["isError"])
                assertFalse(bad.text.contains("outside"))
                assertTrue(handle.dispose())
                local.prompt("next")
                assertFalse(local.runtime.state.tools.any { it.name == descriptor.name })
                assertEquals(2, checks.size)
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
