package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.coding.tools.createFindTool
import cc.unitmesh.autodev.coding.tools.createGrepTool
import cc.unitmesh.autodev.coding.tools.createLsTool
import cc.unitmesh.autodev.coding.tools.createReadTool
import cc.unitmesh.autodev.coding.tools.createWriteTool
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import cc.unitmesh.autodev.host.jvm.supervisor.HostCapabilities
import cc.unitmesh.autodev.host.jvm.supervisor.HostFactory
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSupervisor
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class PlatformRuntime(
    private val service: PlatformService,
    private val sessions: SqliteDurableStore,
    private val http: HttpFetch,
    private val streamOverride: ModelStream? = null,
) : HostFactory, AutoCloseable {
    val supervisor = SessionSupervisor(sessions, this)
    private val tools by lazy { PlatformTools(service, this, http) }
    private val processes = ConcurrentHashMap<String, JsonObject>()
    private val traces = ConcurrentHashMap<String, MutableList<JsonObject>>()

    suspend fun launch(principal: Principal, projectId: String, configId: String?, profileId: String?, message: String, actor: JsonObject? = null): JsonObject {
        service.project(principal, projectId)
        val config = resolveConfig(projectId, configId, profileId)
        val compiled = compileAgentConfig(parseConfigSource(config.data.str("source")!!, config.data.str("source_format") ?: "json"))
        enforceBudget(principal.orgId!!, projectId)
        val agentId = newId("agt")
        val workspace = bindWorkspace(principal, projectId, agentId, compiled)
        val data = buildJsonObject {
            put("id", agentId)
            put("project_id", projectId)
            put("config_id", config.id)
            put("profile_id", profileId)
            put("principal", principal.userId ?: principal.id)
            put("state", "idle")
            put("workspace", workspace.toString())
            put("instruction", compiled.instruction)
            put("parent_agent_id", null as String?)
            actor?.let { put("actor", it) }
        }
        service.store.put("agent", agentId, data, principal.orgId, projectId)
        supervisor.provision(
            SessionSpec(agentId, principal.userId ?: principal.id, "machine", workspace.toString(), "1", compiled.provider, config.id)
        )
        if (message.isNotBlank()) submit(principal, projectId, agentId, newId("req"), message, "queued")
        event(projectId, agentId, "agent_created", data)
        return service.store.get("agent", agentId)!!.data
    }

    suspend fun submit(principal: Principal, projectId: String, agentId: String, requestId: String, text: String, mode: String, actor: JsonObject? = null): JsonObject {
        val agent = agent(principal, projectId, agentId)
        val payload = if (actor == null) text else "[${actor.str("display_name") ?: actor.str("provider_user_id")}] $text"
        if (mode == "steering") {
            service.store.put("steer", requestId, jsonOf("agent_id" to agentId, "text" to payload, "state" to "queued"), agent.orgId, projectId)
        }
        val view = supervisor.submit(agentId, agent.data.str("principal")!!, requestId, payload)
            ?: throw PlatformException(404, "Agent session is not provisioned")
        service.store.put("input", requestId, jsonOf("id" to requestId, "agent_id" to agentId, "text" to payload, "mode" to mode, "state" to "queued"), agent.orgId, projectId)
        event(projectId, agentId, "agent_input", jsonOf("request_id" to requestId, "text" to payload, "mode" to mode, "actor" to actor))
        exportTrace(agentId)
        return jsonOf("request_id" to view.requestId, "status" to view.status, "agent_id" to agentId)
    }

    suspend fun changeConfig(principal: Principal, projectId: String, agentId: String, configId: String): JsonObject {
        val agent = agent(principal, projectId, agentId)
        service.ownedProject(projectId, "config", configId)
        val data = JsonObject(agent.data + ("config_id" to JsonPrimitive(configId)))
        service.store.put("agent", agentId, data, agent.orgId, projectId)
        event(projectId, agentId, "config_change", jsonOf("config_id" to configId))
        return data
    }

    override suspend fun resolve(spec: SessionSpec): HostCapabilities {
        val agent = service.store.get("agent", spec.sessionId) ?: error("Unknown agent ${spec.sessionId}")
        val config = service.store.get("config", agent.data.str("config_id")!!) ?: error("Missing agent config")
        val compiled = compileAgentConfig(parseConfigSource(config.data.str("source")!!, config.data.str("source_format") ?: "json"))
        val env = environment(spec, agent, compiled)
        val registrations = mutableListOf<Registration>()
        if (compiled.tools["read"]?.enabled != false) registrations += Registration(createReadTool(env.files), Effect.READ, "1")
        registrations += Registration(createLsTool(env.search), Effect.READ, "1")
        registrations += Registration(createFindTool(env.search), Effect.READ, "1")
        registrations += Registration(createGrepTool(env.search), Effect.READ, "1")
        if (compiled.tools["write"]?.enabled == true) registrations += Registration(createWriteTool(env.files), Effect.WRITE, "1")
        registrations += tools.registrations(agent, compiled).filter { registration ->
            compiled.tools[registration.tool.name]?.deferred != true || registration.tool.name == "tool_search"
        }
        val model = resolveModel(agent.orgId!!, compiled)
        val stream = streamOverride ?: resolveStream(agent.orgId!!, model)
        return HostCapabilities(
            model, stream, registrations, authorizer(agent, compiled), env, compiled.instruction,
        )
    }

    private fun authorizer(agent: Record, compiled: CompiledAgentConfig) = Authorizer { operation ->
        val policy = compiled.tools[operation.toolName]
        when (policy?.permission) {
            "always_deny" -> Permission.Deny("Tool ${operation.toolName} is denied")
            "always_ask" -> {
                val interactionId = openInteraction(agent, "permission", operation.toolName, operation.arguments)
                waitForInteraction(interactionId)
                val resolved = service.store.get("interaction", interactionId)!!
                if (resolved.data.bool("approved") == true) Permission.Allow else Permission.Deny("Denied by operator")
            }
            else -> Permission.Allow
        }
    }

    suspend fun ask(agent: Record, args: JsonObject): String {
        val id = openInteraction(agent, "question", "ask_question", args)
        waitForInteraction(id, 3_600_000)
        return service.store.get("interaction", id)?.data?.str("answer") ?: "unanswered"
    }

    fun resolveInteraction(principal: Principal, projectId: String, interactionId: String, approved: Boolean?, answer: String?): JsonObject {
        service.project(principal, projectId)
        val interaction = service.store.get("interaction", interactionId) ?: throw PlatformException(404, "Interaction not found")
        if (interaction.projectId != projectId) throw PlatformException(404, "Interaction not found")
        val data = JsonObject(interaction.data + mapOf(
            "state" to JsonPrimitive("resolved"),
            "approved" to JsonPrimitive(approved ?: true),
            "answer" to JsonPrimitive(answer ?: if (approved == false) "denied" else "approved"),
        ))
        service.store.put("interaction", interactionId, data, interaction.orgId, projectId)
        event(projectId, interaction.data.str("agent_id")!!, "interaction_resolved", data)
        return data
    }

    fun schedule(agent: Record, message: String, delaySeconds: Long): String {
        val id = newId("sch")
        service.store.put("schedule", id, jsonOf(
            "id" to id, "agent_id" to agent.id, "message" to message,
            "due_at" to System.currentTimeMillis() + delaySeconds * 1000, "state" to "scheduled",
        ), agent.orgId, agent.projectId)
        return id
    }

    fun loadSkill(agent: Record, compiled: CompiledAgentConfig, name: String): String {
        val skill = service.store.list("skill", agent.orgId).firstOrNull { it.data.str("name") == name || it.id == name }
            ?: throw PlatformException(404, "Skill not found")
        if (compiled.skills.isNotEmpty() && skill.id !in compiled.skills && skill.data.str("name") !in compiled.skills) {
            throw PlatformException(403, "Skill is not attached")
        }
        return skill.data.str("body").orEmpty()
    }

    fun storageList(agent: Record, pattern: String): String {
        if (pattern.startsWith("/memory")) {
            return service.store.list("memory", projectId = agent.projectId).joinToString("\n") { it.data.str("name").orEmpty() }
        }
        return service.store.list("artifact", projectId = agent.projectId).filter { it.data.str("agent_id") == agent.id }
            .joinToString("\n") { it.id }
    }

    fun storageRead(agent: Record, path: String): String {
        if (path.startsWith("/memory/")) {
            val parts = path.removePrefix("/memory/").split('/', limit = 2)
            return service.readMemory(agent.projectId!!, parts[0], parts.getOrElse(1) { "" })
        }
        val id = path.removePrefix("/artifacts/")
        return service.store.getBlob("artifact", id)?.second?.decodeToString() ?: throw PlatformException(404, "Artifact not found")
    }

    fun storageWrite(agent: Record, compiled: CompiledAgentConfig, path: String, content: String): String {
        require(path.startsWith("/memory/")) { "Only memory paths are writable" }
        val parts = path.removePrefix("/memory/").split('/', limit = 2)
        val attached = compiled.memoryStores.firstOrNull { it.str("name") == parts[0] }
        require(attached?.str("access") != "read") { "Memory store is read-only" }
        service.writeMemory(agent.projectId!!, parts[0], parts.getOrElse(1) { "note.md" }, content)
        return path
    }

    fun putArtifact(agent: Record, name: String, bytes: ByteArray, contentType: String): String {
        val id = newId("art")
        service.store.put("artifact", id, jsonOf("id" to id, "agent_id" to agent.id, "name" to name, "content_type" to contentType), agent.orgId, agent.projectId)
        service.store.putBlob("artifact", id, bytes, contentType)
        event(agent.projectId!!, agent.id, "artifact", jsonOf("artifact_id" to id, "name" to name))
        return id
    }

    fun listMachines(agent: Record) = service.store.list("binding", projectId = agent.projectId)
        .filter { it.data.str("agent_id") == agent.id }
        .map { binding ->
            val machine = service.store.get("machine", binding.data.str("machine_id")!!)
            jsonOf(
                "machine_id" to binding.data.str("machine_id"),
                "connection_state" to if (machine != null && (machine.data.str("source_kind") == "local" || service.machines.isOnline(machine.id))) "online" else "offline",
            )
        }

    fun inspectMachine(agent: Record, machineId: String?): JsonObject {
        val machines = listMachines(agent)
        val selected = machineId ?: machines.singleOrNull()?.str("machine_id") ?: throw PlatformException(400, "machine_id is required")
        return machines.firstOrNull { it.str("machine_id") == selected } ?: throw PlatformException(404, "Machine is not bound")
    }

    fun createPoolMachine(agent: Record, poolId: String?): JsonObject {
        val pool = if (poolId != null) service.store.get("pool", poolId) else service.store.list("pool", agent.orgId).firstOrNull()
        pool ?: throw PlatformException(404, "Machine pool not found")
        val machineId = newId("mch")
        val workspace = Path.of(pool.data.str("workspace_root")!!).resolve(machineId)
        Files.createDirectories(workspace)
        val data = jsonOf("id" to machineId, "name" to machineId, "source_kind" to "local", "pool_id" to pool.id, "workspace" to workspace.toString(), "lifecycle_state" to "active")
        service.store.put("machine", machineId, data, agent.orgId)
        bind(agent, machineId)
        return data
    }

    fun deletePoolMachine(agent: Record, machineId: String) {
        val machine = service.store.get("machine", machineId) ?: throw PlatformException(404, "Machine not found")
        require(machine.data.str("source_kind") == "local") { "Only pool machines can be deleted" }
        service.store.delete("machine", machineId)
        service.store.list("binding", projectId = agent.projectId).filter { it.data.str("machine_id") == machineId }
            .forEach { service.store.delete("binding", it.id) }
    }

    suspend fun runCommand(agent: Record, args: JsonObject): String {
        val machineId = args.str("machine_id") ?: listMachines(agent).singleOrNull()?.str("machine_id")
            ?: throw PlatformException(400, "machine_id is required")
        val machine = service.store.get("machine", machineId) ?: throw PlatformException(404, "Machine not found")
        val env = machineEnv(machine.id, machine, true)
        val processId = newId("prc")
        val output = StringBuilder()
        val code = env.process?.run(args.str("command") ?: error("command is required"), 30.0, cc.unitmesh.autodev.coding.tools.OperationContext(processId, cc.unitmesh.autodev.ai.AbortSignal()), { output.append(it) })
        val result = jsonOf("process_id" to processId, "state" to "exited", "exit_code" to code, "output" to output.toString().take(16_384), "agent_id" to agent.id)
        processes[processId] = result
        return result.toString()
    }

    fun processState(processId: String) = processes[processId]?.toString() ?: throw PlatformException(404, "Process not found")
    fun writeProcess(processId: String, data: String): String {
        processes[processId] ?: throw PlatformException(404, "Process not found")
        return "accepted ${data.length} bytes"
    }
    fun stopProcess(processId: String) { processes.remove(processId) }
    fun listProcesses(agent: Record) = processes.values.filter { it.str("agent_id") == agent.id }

    suspend fun spawn(parent: Record, compiled: CompiledAgentConfig, key: String, task: String): String {
        val spec = compiled.subagents[key]?.jsonObject ?: throw PlatformException(400, "Unknown subagent $key")
        val principal = Principal("user", parent.data.str("principal")!!, parent.orgId, parent.data.str("principal"), "admin")
        val configId = if (spec.str("type") == "profile") {
            val profile = service.store.list("profile", projectId = parent.projectId).first { it.data.str("name") == spec.str("profile") }
            profile.data.str("config_id")
        } else parent.data.str("config_id")
        val child = launch(principal, parent.projectId!!, configId, spec.str("profile"), task)
        service.store.put("agent", child.str("id")!!, JsonObject(child + ("parent_agent_id" to JsonPrimitive(parent.id))), parent.orgId, parent.projectId)
        event(parent.projectId!!, parent.id, "subagent_spawned", jsonOf("agent_id" to child.str("id"), "key" to key))
        return child.str("id")!!
    }

    fun readAgent(viewer: Record, agentId: String): String {
        val target = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (target.projectId != viewer.projectId) throw PlatformException(404, "Agent not found")
        return service.store.events(agentId).joinToString("\n") { it.second.toString() }
    }

    suspend fun messageAgent(sender: Record, agentId: String, message: String): String {
        val target = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (target.projectId != sender.projectId) throw PlatformException(404, "Agent not found")
        val principal = Principal("user", target.data.str("principal")!!, target.orgId, target.data.str("principal"), "admin")
        submit(principal, target.projectId!!, agentId, newId("req"), message, "queued")
        return "delivered"
    }

    fun stopAgent(parent: Record, agentId: String) {
        val target = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (target.data.str("parent_agent_id") != parent.id) throw PlatformException(403, "Only direct subagents can be stopped")
        service.store.put("agent", agentId, JsonObject(target.data + ("state" to JsonPrimitive("idle"))), target.orgId, target.projectId)
    }

    fun listAgents(agent: Record) = service.store.list("agent", projectId = agent.projectId).map {
        jsonOf("agent_id" to it.id, "state" to it.data.str("state"), "relation" to if (it.data.str("parent_agent_id") == agent.id) "subagent" else "peer")
    }

    suspend fun awaitCustomTool(agent: Record, name: String, args: JsonObject, timeoutSeconds: Int?): String {
        val id = newId("tcl")
        service.store.put("tool_call", id, buildJsonObject {
            put("id", id); put("agent_id", agent.id); put("name", name); put("arguments", args); put("state", "ready")
        }, agent.orgId, agent.projectId)
        event(agent.projectId!!, agent.id, "custom_tool", jsonOf("tool_call_id" to id, "name" to name))
        if (timeoutSeconds == 0) return "sent"
        val timeout = (timeoutSeconds ?: 3600) * 1000L
        waitUntil(timeout) { service.store.get("tool_call", id)?.data?.str("state") == "completed" }
        return service.store.get("tool_call", id)?.data?.str("result") ?: "custom tool timed out"
    }

    fun completeCustomTool(principal: Principal, projectId: String, toolCallId: String, result: String): JsonObject {
        service.project(principal, projectId)
        val call = service.store.get("tool_call", toolCallId) ?: throw PlatformException(404, "Tool call not found")
        if (call.data.str("state") == "completed") throw PlatformException(409, "Result already submitted")
        val data = JsonObject(call.data + mapOf("state" to JsonPrimitive("completed"), "result" to JsonPrimitive(result)))
        service.store.put("tool_call", toolCallId, data, call.orgId, projectId)
        return data
    }

    fun mcpTools(agent: Record, server: String, config: JsonObject): List<cc.unitmesh.autodev.agent.AgentTool> {
        val url = config.str("url") ?: return emptyList()
        return listOf(platformTool("mcp__${server}__proxy", "Call MCP server $server") { args ->
            val token = config.obj("auth")?.str("secret_id")?.let { service.secretValue(agent.orgId!!, it) }
            val headers = if (token == null) emptyMap() else mapOf("Authorization" to "Bearer $token")
            val body = buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", args.str("method") ?: "tools/call")
                put("params", args)
            }
            http.postJson(url, body.toString(), headers, service.allowPrivateNetwork).second
        })
    }

    fun postIntegration(integration: Record, text: String): String {
        val kind = integration.data.str("kind")
        event(integration.projectId!!, integration.data.str("agent_id") ?: integration.id, "integration_post", jsonOf("kind" to kind, "text" to text))
        return "posted to $kind"
    }

    fun event(projectId: String, agentId: String, kind: String, payload: JsonObject) {
        val event = buildJsonObject {
            put("event_kind", kind)
            put("agent_id", agentId)
            put("project_id", projectId)
            put("data", payload)
        }
        service.store.appendEvent(projectId, agentId, event)
        traces.computeIfAbsent(agentId) { mutableListOf() }.add(event)
    }

    fun trace(agentId: String) = traces[agentId].orEmpty()

    private suspend fun exportTrace(agentId: String) {
        val agent = service.store.get("agent", agentId) ?: return
        val exporters = service.store.list("otel", agent.orgId)
        if (exporters.isEmpty()) return
        val body = jsonOf("resourceSpans" to listOf(jsonOf("agent_id" to agentId, "spans" to trace(agentId)))).toString()
        exporters.forEach { exporter ->
            val endpoint = exporter.data.str("endpoint") ?: return@forEach
            runCatching { http.postJson(endpoint, body, allowPrivate = service.allowPrivateNetwork) }
        }
    }

    private fun agent(principal: Principal, projectId: String, agentId: String): Record {
        service.project(principal, projectId)
        val agent = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (agent.projectId != projectId) throw PlatformException(404, "Agent not found")
        return agent
    }

    private fun resolveConfig(projectId: String, configId: String?, profileId: String?): Record {
        val id = configId ?: profileId?.let { service.store.get("profile", it)?.data?.str("config_id") }
        ?: throw PlatformException(400, "config or profile is required")
        return service.ownedProject(projectId, "config", id)
    }

    private fun bindWorkspace(principal: Principal, projectId: String, agentId: String, compiled: CompiledAgentConfig): Path {
        val source = compiled.machines.firstOrNull()
        val machine = when {
            source?.str("machine_name") != null -> service.store.list("machine", principal.orgId).first { it.data.str("name") == source.str("machine_name") }
            source?.str("machine_pool_name") != null -> {
                val pool = service.store.list("pool", principal.orgId).first { it.data.str("name") == source.str("machine_pool_name") }
                val created = createPoolMachine(
                    Record("agent", agentId, principal.orgId, projectId, jsonOf("id" to agentId), 0),
                    pool.id,
                )
                service.store.get("machine", created.str("id")!!)!!
            }
            else -> {
                val workspace = service.dataDir.resolve("workspaces").resolve(agentId)
                Files.createDirectories(workspace)
                val id = newId("mch")
                val data = jsonOf("id" to id, "name" to id, "source_kind" to "local", "workspace" to workspace.toString(), "lifecycle_state" to "active")
                service.store.put("machine", id, data, principal.orgId)
                service.store.get("machine", id)!!
            }
        }
        if (machine.data.str("source_kind") == "byo" && !service.machines.isOnline(machine.id)) {
            throw PlatformException(409, "Machine ${machine.id} is offline")
        }
        bind(Record("agent", agentId, principal.orgId, projectId, jsonOf("id" to agentId), 0), machine.id)
        return Path.of(machine.data.str("workspace") ?: service.dataDir.resolve("workspaces").resolve(agentId).toString()).also { Files.createDirectories(it) }
    }

    private fun bind(agent: Record, machineId: String) {
        val id = newId("bnd")
        service.store.put("binding", id, jsonOf("id" to id, "agent_id" to agent.id, "machine_id" to machineId, "state" to "attached"), agent.orgId, agent.projectId)
    }

    private fun environment(spec: SessionSpec, agent: Record, compiled: CompiledAgentConfig) =
        machineEnv(
            spec.target,
            service.store.list("binding", projectId = agent.projectId).first { it.data.str("agent_id") == agent.id }
                .let { service.store.get("machine", it.data.str("machine_id")!!)!! },
            compiled.tools["run_command"]?.enabled == true || compiled.tools["bash"]?.enabled == true,
        )

    private fun machineEnv(target: String, machine: Record, allowShell: Boolean) =
        if (machine.data.str("source_kind") == "byo") {
            if (!service.machines.isOnline(machine.id)) throw IllegalStateException("Machine ${machine.id} is offline")
            DaemonMachineEnv(target, machine.id, service.machines, allowShell)
        } else {
            LocalMachineEnv(target, Path.of(machine.data.str("workspace")!!), allowShell)
        }

    private fun resolveModel(orgId: String, compiled: CompiledAgentConfig): Model {
        val provider = service.store.list("provider", orgId).firstOrNull { it.data.str("name") == compiled.provider }
            ?: return Model(compiled.model, compiled.provider, "openai-completions")
        val api = provider.data.str("api") ?: "openai-completions"
        val baseUrl = provider.data.str("base_url")
        return Model(buildJsonObject {
            put("id", compiled.model)
            put("provider", compiled.provider)
            put("api", api)
            if (baseUrl != null) put("baseUrl", baseUrl)
        })
    }

    private fun resolveStream(orgId: String, model: Model): ModelStream {
        if (model.api != "bedrock-converse") return ModelStreams.builtIn().boundTo(model)
        val provider = service.store.list("provider", orgId).first { it.data.str("name") == model.provider }
        val secretId = provider.data.str("secret_id") ?: error("Bedrock provider requires an AWS credentials secret")
        val secret = platformJson.parseToJsonElement(service.secretValue(orgId, secretId)).jsonObject
        return BedrockConverse(
            secret.str("access_key") ?: secret.str("accessKey") ?: error("Missing AWS access key"),
            secret.str("secret_key") ?: secret.str("secretKey") ?: error("Missing AWS secret key"),
            secret.str("region") ?: "us-east-1",
            secret.str("session_token") ?: secret.str("sessionToken"),
        )
    }

    private fun openInteraction(agent: Record, kind: String, tool: String, args: JsonObject): String {
        val id = newId("int")
        service.store.put("interaction", id, buildJsonObject {
            put("id", id); put("agent_id", agent.id); put("kind", kind); put("tool", tool); put("arguments", args); put("state", "open")
        }, agent.orgId, agent.projectId)
        event(agent.projectId!!, agent.id, "interaction", jsonOf("interaction_id" to id, "kind" to kind))
        return id
    }

    private suspend fun waitForInteraction(id: String, timeoutMillis: Long = 3_600_000) {
        waitUntil(timeoutMillis, 50) { service.store.get("interaction", id)?.data?.str("state") == "resolved" }
    }

    private fun enforceBudget(orgId: String, projectId: String) {
        val budget = service.store.list("budget", orgId).firstOrNull { it.data.str("scope_id") == projectId || it.data.str("scope") == "org" }
            ?: return
        val amount = budget.data.str("amount_usd")?.toDoubleOrNull() ?: return
        val usage = budget.data.str("usage")?.toDoubleOrNull() ?: 0.0
        if (usage >= amount) throw PlatformException(402, "Budget exhausted")
    }

    override fun close() {
        sessions.close()
    }
}
