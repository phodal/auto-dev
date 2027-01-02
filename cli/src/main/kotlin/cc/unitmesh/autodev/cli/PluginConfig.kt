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

internal class PluginConfig(
    val grants: List<PluginGrant>,
    val sources: List<PluginSource>,
    val routing: PluginRouting? = null,
)

private fun JsonElement.requiredText(): String {
    val value = jsonPrimitive
    require(value.isString && value.content.isNotBlank())
    return value.content
}

/** Only an operator-selected manifest may load code. Resolve artifacts relative to that file. */
internal fun readPlugins(path: Path, effects: Set<Effect>): PluginConfig {
    val file = path.toAbsolutePath().normalize()
    val bytes = try {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(65537) }.also { require(it.size <= 65536) }
    } catch (_: Exception) {
        throw IllegalArgumentException(label("invalidPluginsFile"))
    }
    val document = try {
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
    } catch (_: Exception) {
        throw IllegalArgumentException(label("invalidPluginsJson"))
    }
    return try {
        require(document.keys.all { it == "plugins" || it == "routing" } && "plugins" in document)
        val ids = mutableSetOf<String>()
        val grants = mutableListOf<PluginGrant>()
        val sources = mutableListOf<PluginSource>()
        val grantedVirtual = mutableSetOf<Pair<String, String>>()
        for (entry in document.getValue("plugins").jsonArray) {
            val spec = entry.jsonObject
            require(spec.keys.all {
                it in setOf("id", "jar", "tools", "observeEvents", "interceptTools", "commands", "virtualModels")
            })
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
            val virtualModels = parseVirtualModels(spec)
            require(virtualModels.all { grantedVirtual.add(it.provider to it.id) })
            grants.add(
                PluginGrant(
                    id, tools, events, intercept.toSet(), commands = commands.toSet(), virtualModels = virtualModels
                )
            )
            sources.add(jarPluginSource(id, target))
        }
        val routing = parsePluginRouting(document)
        routing?.let { requireRoutingGrant(it, grants) }
        PluginConfig(grants, sources, routing)
    } catch (_: PluginGrantMismatch) {
        throw IllegalArgumentException(label("invalidPluginsGrant"))
    } catch (_: Exception) {
        throw IllegalArgumentException(label("invalidPluginsField"))
    }
}

internal suspend fun Arguments.openAgent(
    workspace: Path, sessionId: String, model: Model, options: JsonObject,
    authorizer: Authorizer = Authorizer { Permission.Allow }, create: Boolean = true,
    limits: CompactionLimits? = null,
): LocalCodingAgent {
    val resolved = resolveLimits(model, limits ?: CompactionLimits())
    val stamped = resolved.contextWindow?.let(model::withContextWindow) ?: model
    val routing = plugins?.routing
    val bound = routing?.let { bindPluginRouting(it, stamped, options) }
    val local = LocalCodingAgent.open(
        workspace, home, bound?.model ?: stamped, sessionId = sessionId, effects = effects, modelOptions = options,
        loadProjectResources = resources, loadProjectContext = projectContext,
        authorizer = authorizer, createIfMissing = create,
        retryPolicy = RetryPolicy(), pluginGrants = plugins?.grants.orEmpty(), storage = storage,
        modelTargets = bound?.targets.orEmpty(), thinkingLevel = bound?.thinkingLevel ?: "off",
        automaticCompaction = resolved.settings(), codeMode = codeMode, harnessDir = harnessDir,
    )
    return try {
        plugins?.let { local.runtime.reloadSources(it.sources) }
        local
    } catch (failure: Throwable) {
        try { local.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }
}
