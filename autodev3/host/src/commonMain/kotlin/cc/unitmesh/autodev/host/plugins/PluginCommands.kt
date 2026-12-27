package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.host.ExecutionBinding

/** Slash, whitespace and punctuation are rejected so a command name cannot be parsed as a path or prompt. */
internal val pluginCommandName = Regex("[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*")

internal fun requirePluginCommandName(name: String) {
    require(pluginCommandName.matches(name)) { "Invalid command name" }
}

/** Host-visible command metadata. Commands are never published as model tools. */
data class PluginCommandDescriptor(
    val name: String,
    val description: String,
    val pluginId: String,
    val version: String,
)

/** Explicit host invocation. The payload carries no file, shell or model ports. */
class PluginCommandCall(
    val args: String,
    val binding: ExecutionBinding,
    val attemptId: String,
    val signal: AbortSignal,
)

internal class PluginCommand(
    val descriptor: PluginCommandDescriptor,
    val handler: suspend (PluginCommandCall) -> String,
)
