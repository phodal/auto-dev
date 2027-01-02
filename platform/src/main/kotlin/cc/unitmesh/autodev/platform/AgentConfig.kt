package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ToolPolicy(val enabled: Boolean, val permission: String, val deferred: Boolean)

data class CompiledAgentConfig(
    val instruction: String,
    val provider: String,
    val model: String,
    val tools: Map<String, ToolPolicy>,
    val mcp: JsonObject,
    val machines: List<JsonObject>,
    val skills: List<String>,
    val memoryStores: List<JsonObject>,
    val subagents: JsonObject,
    val customTools: Map<String, JsonObject>,
    val source: JsonObject,
    val allowedHosts: List<String> = emptyList(),
    val subagentConcurrency: Int = 4,
    val subagentTimeoutMillis: Long = 300_000,
)

private val permissionModes = setOf("always_allow", "always_ask", "always_deny")

fun compileAgentConfig(source: JsonObject): CompiledAgentConfig {
    val instruction = source.str("instruction")?.trim().orEmpty()
    require(instruction.isNotEmpty()) { "instruction is required" }
    val model = source.obj("model") ?: throw IllegalArgumentException("model is required")
    val provider = model.str("provider_config") ?: model.str("provider")
        ?: throw IllegalArgumentException("model.provider_config is required")
    val modelName = model.str("name") ?: throw IllegalArgumentException("model.name is required")
    val tools = linkedMapOf<String, ToolPolicy>()
    val custom = linkedMapOf<String, JsonObject>()
    source.obj("tools")?.forEach { (name, value) ->
        val spec = value as? JsonObject ?: throw IllegalArgumentException("tools.$name must be an object")
        if (spec.str("type") == "custom") custom[name] = spec
        val permission = permissionOf(name, spec)
        require(permission in permissionModes) { "Unsupported permission mode for $name" }
        tools[name] = ToolPolicy(spec.bool("enabled") != false, permission, spec.bool("deferred") == true)
    }
    if (tools.isEmpty()) {
        listOf("read", "ls", "find", "grep").forEach { tools[it] = ToolPolicy(true, "always_allow", false) }
    }
    val machines = source.arr("machine_sources").map { it.jsonObject }
    if (machines.isNotEmpty()) {
        listOf("run_command", "read_process", "write_process", "watch_process", "stop_process", "list_processes",
            "list_machines", "inspect_machine", "switch_machine", "create_machine", "delete_machine").forEach { name ->
            tools.putIfAbsent(name, ToolPolicy(true, if (name == "run_command" || name == "write_process") "always_ask" else "always_allow", false))
        }
    }
    if (source.arr("skills").isNotEmpty()) tools.putIfAbsent("skill", ToolPolicy(true, "always_allow", false))
    if (source.obj("subagents")?.isNotEmpty() == true) {
        listOf("spawn_agent", "read_agent", "send_agent_message", "stop_agent", "list_agents").forEach {
            tools.putIfAbsent(it, ToolPolicy(true, "always_allow", false))
        }
    }
    if (tools.values.any { it.deferred }) tools.putIfAbsent("tool_search", ToolPolicy(true, "always_allow", false))
    return CompiledAgentConfig(
        instruction = instruction,
        provider = provider,
        model = modelName,
        tools = tools,
        mcp = source.obj("mcp") ?: JsonObject(emptyMap()),
        machines = machines,
        skills = source.arr("skills").map { if (it is JsonPrimitive) it.content else it.jsonObject.str("id") ?: it.jsonObject.str("name").orEmpty() },
        memoryStores = source.arr("memory_stores").map { it.jsonObject },
        subagents = source.obj("subagents") ?: JsonObject(emptyMap()),
        customTools = custom,
        source = source,
        allowedHosts = allowedHosts(source.obj("egress") ?: source),
        subagentConcurrency = (source.int("subagent_concurrency") ?: source.obj("subagents")?.int("concurrency") ?: 4).coerceAtLeast(1),
        subagentTimeoutMillis = source.long("subagent_timeout_ms")
            ?: source.obj("subagents")?.long("timeout_ms")
            ?: 300_000L,
    )
}

private fun permissionOf(name: String, spec: JsonObject): String {
    val raw = spec["permission"] ?: return defaultPermission(name)
    val mode = when (raw) {
        is JsonObject -> raw.str("mode")
        is JsonPrimitive -> if (raw.isString) raw.content else null
        else -> null
    } ?: throw IllegalArgumentException("tools.$name.permission must be a supported string or object with a string mode")
    return mode
}

private fun defaultPermission(name: String) = when (name) {
    "run_command", "write_process", "write", "edit", "bash", "web_request" -> "always_ask"
    else -> "always_allow"
}

fun CompiledAgentConfig.toJson() = buildJsonObject {
    put("instruction", JsonPrimitive(instruction))
    put("provider", JsonPrimitive(provider))
    put("model", JsonPrimitive(model))
    put("tools", buildJsonObject {
        tools.forEach { (name, policy) ->
            put(name, buildJsonObject {
                put("enabled", JsonPrimitive(policy.enabled))
                put("permission", JsonPrimitive(policy.permission))
                put("deferred", JsonPrimitive(policy.deferred))
            })
        }
    })
    put("mcp", mcp)
    put("machine_sources", JsonArray(machines))
    put("skills", buildJsonArray { skills.forEach { add(JsonPrimitive(it)) } })
    put("memory_stores", JsonArray(memoryStores))
    put("subagents", subagents)
}
