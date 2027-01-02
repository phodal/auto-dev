package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Current runtime schema. Bump only when resume cannot read older snapshots. */
internal const val RUNTIME_SCHEMA_VERSION = 1

internal data class RunSnapshot(
    val agentVersion: String,
    val runtimeSchemaVersion: Int,
    val toolManifestHash: String,
) {
    fun toJson() = buildJsonObject {
        put("agent_version", agentVersion)
        put("runtime_schema_version", runtimeSchemaVersion)
        put("tool_manifest_hash", toolManifestHash)
    }

    companion object {
        fun from(data: JsonObject): RunSnapshot? {
            val agentVersion = data.str("agent_version") ?: return null
            val schema = data.int("runtime_schema_version") ?: return null
            val tools = data.str("tool_manifest_hash") ?: return null
            return RunSnapshot(agentVersion, schema, tools)
        }
    }
}

internal fun agentVersionOf(configId: String, compiled: CompiledAgentConfig): String =
    sha256Hex("$configId\n${compiled.source}")

internal fun toolManifestHash(compiled: CompiledAgentConfig): String {
    val names = linkedSetOf<String>()
    fun enabled(name: String, default: Boolean) {
        if (compiled.tools[name]?.enabled ?: default) names += name
    }
    enabled("read", true)
    enabled("ls", true)
    enabled("find", true)
    enabled("grep", true)
    compiled.tools.filter { it.value.enabled }.keys.forEach { names += it }
    compiled.customTools.keys.forEach { names += it }
    compiled.mcp.keys.sorted().forEach { names += "mcp:$it" }
    val canonical = names.sorted().joinToString("\n") { "$it@1" }
    return sha256Hex(canonical)
}

internal fun snapshotOf(configId: String, compiled: CompiledAgentConfig, schemaVersion: Int = RUNTIME_SCHEMA_VERSION) =
    RunSnapshot(agentVersionOf(configId, compiled), schemaVersion, toolManifestHash(compiled))

internal fun compatibilityError(expected: RunSnapshot, current: RunSnapshot): PlatformException =
    PlatformException(
        409,
        "Run snapshot is incompatible with the current runtime",
        buildJsonObject {
            put("expected_agent_version", expected.agentVersion)
            put("current_agent_version", current.agentVersion)
            put("expected_runtime_schema_version", expected.runtimeSchemaVersion)
            put("current_runtime_schema_version", current.runtimeSchemaVersion)
            put("expected_tool_manifest_hash", expected.toolManifestHash)
            put("current_tool_manifest_hash", current.toolManifestHash)
        },
    )

internal fun requireCompatible(expected: RunSnapshot?, current: RunSnapshot) {
    if (expected == null) return
    if (expected.runtimeSchemaVersion != current.runtimeSchemaVersion ||
        expected.toolManifestHash != current.toolManifestHash
    ) {
        throw compatibilityError(expected, current)
    }
}
