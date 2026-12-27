package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.RetryPolicy
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.jvm.LocalCodingAgent
import cc.unitmesh.autodev.host.jvm.plugins.jarPluginSource
import cc.unitmesh.autodev.host.plugins.PluginGrant
import cc.unitmesh.autodev.host.plugins.PluginSource
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class PluginConfig(val grants: List<PluginGrant>, val sources: List<PluginSource>)

private fun JsonElement.requiredText(): String {
    val value = jsonPrimitive
    require(value.isString && value.content.isNotBlank())
    return value.content
}

/** Only an operator-selected manifest may load code. Resolve artifacts relative to that file. */
internal fun readPlugins(path: Path, effects: Set<Effect>): PluginConfig = try {
    val file = path.toAbsolutePath().normalize()
    require(Files.isRegularFile(file, NOFOLLOW_LINKS))
    val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(65537) }
    require(bytes.size <= 65536)
    val document = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
    require(document.keys == setOf("plugins"))
    val ids = mutableSetOf<String>()
    val grants = mutableListOf<PluginGrant>()
    val sources = mutableListOf<PluginSource>()
    for (entry in document.getValue("plugins").jsonArray) {
        val spec = entry.jsonObject
        require(spec.keys.all { it in setOf("id", "jar", "tools", "observeEvents", "interceptTools", "commands") })
        val id = spec.getValue("id").requiredText()
        require(ids.add(id))
        val target = file.parent.resolve(spec.getValue("jar").requiredText()).normalize()
        val tools = spec["tools"]?.jsonObject.orEmpty().mapValues { (name, effect) ->
            require(name.isNotBlank())
            when (effect.requiredText()) {
                "read" -> Effect.READ
                "write" -> Effect.WRITE
                "process" -> Effect.PROCESS
                else -> error("Unsupported tool effect")
            }
        }
        require(effects.containsAll(tools.values))
        val events = spec["observeEvents"]?.jsonPrimitive?.let {
            require(!it.isString)
            it.boolean
        } ?: false
        val intercept = spec["interceptTools"]?.jsonArray.orEmpty().map { it.requiredText() }
        require(intercept.distinct().size == intercept.size)
        val commands = spec["commands"]?.jsonArray.orEmpty().map { command ->
            command.requiredText().also { require(it == it.trim()) }
        }
        require(commands.distinct().size == commands.size)
        grants.add(PluginGrant(id, tools, events, intercept.toSet(), commands = commands.toSet()))
        sources.add(jarPluginSource(id, target))
    }
    PluginConfig(grants, sources)
} catch (_: Exception) {
    throw IllegalArgumentException(label("invalidPlugins"))
}

internal suspend fun Arguments.openAgent(
    workspace: Path, sessionId: String, model: Model, options: JsonObject,
    authorizer: Authorizer = Authorizer { Permission.Allow }, create: Boolean = true,
): LocalCodingAgent {
    val local = LocalCodingAgent.open(
        workspace, home, model, sessionId = sessionId, effects = effects, modelOptions = options,
        loadProjectResources = resources, authorizer = authorizer, createIfMissing = create,
        retryPolicy = RetryPolicy(), pluginGrants = plugins?.grants.orEmpty(), codeMode = codeMode
    )
    return try {
        plugins?.let { local.runtime.reloadSources(it.sources) }
        local
    } catch (failure: Throwable) {
        try { local.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }
}
