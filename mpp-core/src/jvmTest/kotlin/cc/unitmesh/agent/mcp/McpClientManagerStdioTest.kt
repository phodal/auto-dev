package cc.unitmesh.agent.mcp

import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.nio.channels.Channels
import java.nio.channels.Pipe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class McpClientManagerStdioTest {
    @Test
    fun `manager discovers and calls an MCP tool over stdio`() = runBlocking {
        val toServer = Pipe.open()
        val fromServer = Pipe.open()
        val server = Server(
            Implementation("fixture", "1"),
            ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools())),
        ) {
            addTool(name = "echo", description = "Echoes the input") { request ->
                val text = request.params.arguments?.get("text")?.jsonPrimitive?.content.orEmpty()
                CallToolResult(content = listOf(TextContent(text)))
            }
        }
        val manager = McpClientManager(object : McpProcessLauncher {
            override suspend fun launchStdioProcess(config: McpProcessConfig): Transport {
                assertEquals("fixture", config.command)
                server.createSession(
                    StdioServerTransport(
                        input = Channels.newInputStream(toServer.source()).asSource().buffered(),
                        output = Channels.newOutputStream(fromServer.sink()).asSink().buffered(),
                    ),
                )
                return StdioClientTransport(
                    input = Channels.newInputStream(fromServer.source()).asSource().buffered(),
                    output = Channels.newOutputStream(toServer.sink()).asSink().buffered(),
                )
            }

            override fun isSupported() = true
        })
        try {
            withTimeout(10_000) {
                manager.initialize(McpConfig(mcpServers = mapOf("fixture" to McpServerConfig(command = "fixture"))))
                val tool = manager.discoverAllTools().getValue("fixture").single()
                assertEquals("echo", tool.name)
                assertEquals("object", Json.parseToJsonElement(tool.inputSchema!!).jsonObject["type"]?.jsonPrimitive?.content)
                val result = manager.executeTool("fixture", "echo", """{"text":"hello"}""")
                assertEquals("hello", Json.parseToJsonElement(result).jsonObject["text"]?.jsonPrimitive?.content)
            }
        } finally {
            manager.shutdown()
            server.close()
            toServer.sink().close()
            toServer.source().close()
            fromServer.sink().close()
            fromServer.source().close()
        }
    }
}
