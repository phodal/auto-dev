@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.PrintStream
import java.nio.file.Files
import kotlin.uuid.Uuid

// Explicit offline route. The stream below must reject every model request.
private val offlineModel = Model(id = "offline", provider = "autodev3", api = "offline")
private val rejectModel = ModelStream { _, _ ->
    error("Offline command execution cannot send model requests")
}

internal suspend fun runPluginCommands(cli: Arguments, out: PrintStream, err: PrintStream, shutdown: CliShutdown): Int {
    val plugins = checkNotNull(cli.plugins) { label("missingPlugins") }
    val workspace = cli.root.toRealPath()
    require(Files.isDirectory(workspace)) { label("invalidOption") }
    val principal = System.getProperty("user.name").orEmpty()
    require(principal.isNotBlank()) { label("invalidOption") }
    val sessionId = Uuid.generateV7().toString()
    val binding = ExecutionBinding(principal, sessionId, "local-jvm", workspace.toString())
    val host = ExecutionHost(
        binding,
        SessionManager.inMemory(binding.workspace, sessionId),
        offlineModel,
        rejectModel,
        emptyList(),
        Authorizer { Permission.Allow },
        pluginGrants = plugins.grants,
    )
    return shutdown.hold(host.cliShutdownTarget()).use {
        try {
            host.reloadSources(plugins.sources)
            if (cli.listCommands) {
                writeList(cli.json, host, out)
                return@use 0
            }
            val name = checkNotNull(cli.command)
            require(host.commands.any { it.name == name }) { label("unknownCommand") }
            val output = host.invokeCommand(name, cli.commandArgs)
            writeResult(cli.json, name, output, out)
            0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            err.println(label("commandFailed") + " " + terminal(failure.message ?: failure.javaClass.simpleName))
            if (failure is IllegalArgumentException) 2 else 1
        }
    }
}

private fun writeList(json: Boolean, host: ExecutionHost, out: PrintStream) {
    if (json) {
        out.println(buildJsonObject {
            put("commands", buildJsonArray {
                for (command in host.commands) add(buildJsonObject {
                    put("name", command.name)
                    put("description", command.description)
                    put("pluginId", command.pluginId)
                    put("version", command.version)
                })
            })
        })
        return
    }
    for (command in host.commands) {
        out.println(
            terminal(command.name) + "\t" + terminal(command.pluginId) + "@" +
                terminal(command.version) + "\t" + terminal(command.description)
        )
    }
}

private fun writeResult(json: Boolean, name: String, output: String, out: PrintStream) {
    if (json) {
        out.println(buildJsonObject {
            put("name", name)
            put("output", output)
        })
        return
    }
    val text = terminal(output)
    if (text.isNotEmpty()) {
        out.print(text)
        if (!text.endsWith('\n')) out.println()
    }
}
