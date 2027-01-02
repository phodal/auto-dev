package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.Registration
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

internal fun platformTool(
    name: String,
    description: String,
    execute: suspend (JsonObject) -> String,
) = AgentTool(ToolDeclaration(name, description, buildJsonObject {
    put("type", "object")
    put("additionalProperties", true)
})) { _, args, _, _ -> ToolResult.text(execute(args)) }

class PlatformTools(
    private val service: PlatformService,
    private val runtime: PlatformRuntime,
    private val http: HttpFetch,
    private val searchUrl: String = System.getenv("AUTODEV4_SEARCH_URL") ?: "https://html.duckduckgo.com/html/",
) {
    suspend fun registrations(agent: Record, compiled: CompiledAgentConfig): List<Registration> {
        val tools = mutableListOf<Registration>()
        fun add(name: String, effect: Effect, tool: AgentTool) {
            val policy = compiled.tools[name] ?: return
            if (!policy.enabled) return
            tools += Registration(tool, effect, "1")
        }
        add("web_fetch", Effect.READ, platformTool("web_fetch", "Fetch a public HTTP URL as text with GET or HEAD") { args ->
            val url = args.str("url") ?: error("url is required")
            val method = (args.str("method") ?: "GET").uppercase()
            if (method != "GET" && method != "HEAD") {
                error("web_fetch only allows GET or HEAD; use web_request for mutating HTTP methods")
            }
            val headers = args.obj("headers")?.mapValues { (_, value) ->
                (value as? JsonPrimitive)?.content ?: value.toString()
            } ?: emptyMap()
            val (status, body) = runtime.fetchForAgent(agent, url, headers, method, null)
            runtime.overflow(agent, "web_fetch.txt", "HTTP $status\n$body")
        })
        add("web_request", Effect.WRITE, platformTool("web_request", "Send a mutating HTTP request to a public URL") { args ->
            val url = args.str("url") ?: error("url is required")
            val method = (args.str("method") ?: "POST").uppercase()
            if (method in setOf("GET", "HEAD")) {
                error("web_request does not allow GET or HEAD; use web_fetch")
            }
            if (method !in setOf("POST", "PUT", "PATCH", "DELETE")) {
                error("web_request only allows POST, PUT, PATCH, or DELETE")
            }
            val headers = args.obj("headers")?.mapValues { (_, value) ->
                (value as? JsonPrimitive)?.content ?: value.toString()
            } ?: emptyMap()
            val (status, body) = runtime.fetchForAgent(agent, url, headers, method, args.str("body"))
            runtime.overflow(agent, "web_request.txt", "HTTP $status\n$body")
        })
        add("web_search", Effect.READ, platformTool("web_search", "Search the public web") { args ->
            val query = args.str("query") ?: error("query is required")
            val url = searchUrl.trimEnd('/') + "/?q=" + java.net.URLEncoder.encode(query, Charsets.UTF_8)
            val (_, body) = runtime.fetchForAgent(agent, url)
            body.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").take(8_192)
        })
        add("ask_question", Effect.READ, platformTool("ask_question", "Ask a person a question and wait") { args ->
            runtime.ask(agent, args)
        })
        add("get_current_time", Effect.READ, platformTool("get_current_time", "Return the current UTC time") {
            Instant.now().toString()
        })
        add("create_scheduled_message", Effect.WRITE, platformTool("create_scheduled_message", "Schedule a later message to this agent") { args ->
            runtime.schedule(agent, args.str("message") ?: error("message is required"), args.long("delay_seconds") ?: 60)
        })
        add("list_scheduled_messages", Effect.READ, platformTool("list_scheduled_messages", "List scheduled messages") {
            service.store.list("schedule", projectId = agent.projectId).filter { it.data.str("agent_id") == agent.id }.map { it.data }.toString()
        })
        add("delete_scheduled_message", Effect.WRITE, platformTool("delete_scheduled_message", "Delete a scheduled message") { args ->
            val id = args.str("id") ?: error("id is required")
            val schedule = service.store.get("schedule", id) ?: error("schedule not found")
            if (schedule.data.str("agent_id") != agent.id) error("schedule not found")
            service.store.delete("schedule", id); "deleted"
        })
        add("skill", Effect.READ, platformTool("skill", "Load an attached skill") { args ->
            runtime.loadSkill(agent, compiled, args.str("name") ?: error("name is required"))
        })
        add("tool_search", Effect.READ, platformTool("tool_search", "Search deferred tools") { args ->
            val pattern = Regex(args.str("pattern") ?: ".", RegexOption.IGNORE_CASE)
            val found = compiled.tools.filter { it.value.deferred && pattern.containsMatchIn(it.key) }.keys
            runtime.activateDeferredTools(agent, found)
            found.joinToString("\n")
        })
        add("storage_list", Effect.READ, platformTool("storage_list", "List artifacts or memory files") { args ->
            runtime.storageList(agent, args.str("pattern") ?: "/artifacts/*")
        })
        add("storage_read", Effect.READ, platformTool("storage_read", "Read an artifact or memory file") { args ->
            runtime.storageRead(agent, args.str("path") ?: error("path is required"))
        })
        add("storage_write", Effect.WRITE, platformTool("storage_write", "Write a memory file") { args ->
            runtime.storageWrite(agent, compiled, args.str("path") ?: error("path is required"), args.str("content").orEmpty())
        })
        add("storage_search", Effect.READ, platformTool("storage_search", "Search artifacts or memory") { args ->
            runtime.storageSearch(agent, args.str("query").orEmpty(), args.str("path"))
        })
        add("list_machines", Effect.READ, platformTool("list_machines", "List machines bound to this agent") {
            runtime.listMachines(agent).toString()
        })
        add("inspect_machine", Effect.READ, platformTool("inspect_machine", "Inspect one bound machine") { args ->
            runtime.inspectMachine(agent, args.str("machine_id")).toString()
        })
        add("switch_machine", Effect.WRITE, platformTool("switch_machine", "Switch the agent's current machine") { args ->
            runtime.switchMachine(agent, args.str("machine_id") ?: error("machine_id is required")).toString()
        })
        add("create_machine", Effect.WRITE, platformTool("create_machine", "Create a pool machine") { args ->
            runtime.createPoolMachine(agent, args.str("machine_pool_id")).toString()
        })
        add("delete_machine", Effect.WRITE, platformTool("delete_machine", "Delete a pool machine") { args ->
            runtime.deletePoolMachine(agent, args.str("machine_id") ?: error("machine_id is required")); "deleted"
        })
        add("run_command", Effect.PROCESS, platformTool("run_command", "Run a command on a bound machine") { args ->
            runtime.runCommand(agent, args)
        })
        add("read_process", Effect.READ, platformTool("read_process", "Read background process output") { args ->
            runtime.processState(args.str("process_id") ?: error("process_id is required"), agent)
        })
        add("write_process", Effect.PROCESS, platformTool("write_process", "Write to a background process") { args ->
            runtime.writeProcess(args.str("process_id") ?: error("process_id is required"), args.str("data").orEmpty(), agent)
        })
        add("watch_process", Effect.READ, platformTool("watch_process", "Watch process output") { args ->
            runtime.watchProcess(args.str("process_id") ?: error("process_id is required"), args.str("pattern") ?: ".", agent)
        })
        add("stop_process", Effect.PROCESS, platformTool("stop_process", "Stop a background process") { args ->
            runtime.stopProcess(args.str("process_id") ?: error("process_id is required"), agent); "stopped"
        })
        add("list_processes", Effect.READ, platformTool("list_processes", "List background processes") {
            runtime.listProcesses(agent).toString()
        })
        add("spawn_agent", Effect.WRITE, platformTool("spawn_agent", "Start a subagent") { args ->
            runtime.spawn(agent, compiled, args.str("agent") ?: error("agent is required"), args.str("task") ?: error("task is required"))
        })
        add("read_agent", Effect.READ, platformTool("read_agent", "Read another agent timeline") { args ->
            runtime.readAgent(agent, args.str("agent_id") ?: error("agent_id is required"))
        })
        add("send_agent_message", Effect.WRITE, platformTool("send_agent_message", "Send a message to another agent") { args ->
            runtime.messageAgent(agent, args.str("agent_id") ?: error("agent_id is required"), args.str("message") ?: error("message is required"))
        })
        add("stop_agent", Effect.WRITE, platformTool("stop_agent", "Stop a subagent") { args ->
            runtime.stopAgent(agent, args.str("agent_id") ?: error("agent_id is required")); "stopped"
        })
        add("list_agents", Effect.READ, platformTool("list_agents", "List visible agents") {
            runtime.listAgents(agent).toString()
        })
        compiled.customTools.forEach { (name, spec) ->
            add(name, Effect.WRITE, platformTool(name, spec.str("description") ?: name) { args ->
                runtime.awaitCustomTool(agent, name, args, spec.int("timeout_seconds"))
            })
        }
        compiled.mcp.forEach { (server, spec) ->
            val config = spec as? JsonObject ?: return@forEach
            runtime.mcpTools(agent, compiled, server, config).forEach { tool ->
                tools += Registration(tool, Effect.WRITE, "1")
            }
        }
        service.store.list("integration", projectId = agent.projectId).forEach { integration ->
            val name = integration.data.str("name") ?: return@forEach
            add("int__${name}__post_message", Effect.WRITE, AgentTool(ToolDeclaration("int__${name}__post_message", "Post a message through $name", buildJsonObject {
                put("type", "object")
                put("additionalProperties", true)
            })) { _, args, _, _ ->
                try {
                    ToolResult.text(runtime.postIntegration(integration, args.str("text") ?: args.str("message").orEmpty(), agent, args))
                } catch (failure: PlatformException) {
                    ToolResult(buildJsonObject {
                        put("content", kotlinx.serialization.json.JsonArray(listOf(cc.unitmesh.autodev.ai.textBlock(failure.message ?: "Integration outbound delivery failed"))))
                        put("isError", true)
                    })
                }
            })
        }
        return tools
    }
}

internal suspend fun waitUntil(timeoutMillis: Long, interval: Long = 100, done: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < deadline) {
        if (done()) return
        delay(interval)
    }
}
