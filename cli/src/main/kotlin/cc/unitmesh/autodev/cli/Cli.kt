@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.toJsonEvent
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.jvm.CheckOutcomeUnavailable
import cc.unitmesh.autodev.host.jvm.memoraInvocation
import cc.unitmesh.autodev.host.jvm.runMemora
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.ResourceBundle
import kotlin.system.exitProcess
import kotlin.uuid.Uuid

private val strings = ResourceBundle.getBundle("autodev3-cli")
internal fun label(key: String) = strings.getString(key)
internal fun terminal(text: String) = text.filter { it == '\n' || it == '\t' || !it.isISOControl() }

internal class Arguments(args: List<String>, input: InputStream) {
    val acp = args.firstOrNull() == "acp"
    private val flags = mutableSetOf<String>()
    private val values = mutableMapOf<String, String>()
    val configFile: Path? get() = values["--env-file"]?.let { Path.of(it) }
    val plugins: PluginConfig?
    val prompt: String
    val json get() = "--json" in flags
    val listCommands get() = "--list-commands" in flags
    val command: String? get() = values["--command"]
    val commandArgs: String
    val commandMode get() = listCommands || command != null
    val resources get() = "--no-resources" !in flags
    val projectContext get() = "--project-context" in flags
    val root: Path get() = Path.of(values["--workspace"] ?: ".")
    val home: Path get() = values["--state-dir"]?.let { Path.of(it) }
        ?: Path.of(System.getProperty("user.home"), ".autodev3", "sessions")
    val session: String by lazy { values["--session"] ?: Uuid.generateV7().toString() }
    val storage get() = when (values["--store"] ?: "files") {
        "files" -> cc.unitmesh.autodev.host.jvm.SessionStorage.FILES
        "sqlite" -> cc.unitmesh.autodev.host.jvm.SessionStorage.SQLITE
        else -> throw IllegalArgumentException(label("invalidOption"))
    }
    val contextWindow: Int?
    val reserveTokens: Int?
    val keepRecentTokens: Int?
    val effects get() = buildSet {
        add(Effect.READ)
        if ("--allow-write" in flags) add(Effect.WRITE)
        if ("--allow-shell" in flags) add(Effect.PROCESS)
    }
    val codeMode get() = "--code-mode" in flags
    val harnessDir: Path? get() = values["--harness-dir"]?.let { Path.of(it) }
    val harnessSnapshot: Path? get() = values["--harness-snapshot"]?.let { Path.of(it) }

    init {
        var index = if (acp) 1 else 0
        var literals = false
        while (index < args.size && args[index].startsWith("--")) {
            val key = args[index++]
            when (key) {
                "--" -> {
                    literals = true
                    break
                }
                "--session", "--workspace", "--state-dir", "--env-file", "--plugins", "--command",
                "--context-window", "--reserve-tokens", "--keep-recent-tokens", "--store",
                "--harness-dir", "--harness-snapshot" -> {
                    val value = args.getOrNull(index++)
                    require(!value.isNullOrBlank() && !value.startsWith("--") && key !in values) { label("invalidOption") }
                    values[key] = value
                }
                "--allow-write", "--allow-shell", "--json", "--no-resources", "--project-context", "--list-commands", "--code-mode" ->
                    require(flags.add(key)) { label("invalidOption") }
                else -> throw IllegalArgumentException(label("invalidOption"))
            }
        }
        val rest = args.drop(index)
        require(!projectContext || resources) { label("conflictingContext") }
        plugins = values["--plugins"]?.let { readPlugins(Path.of(it), effects) }
        commandArgs = rest.joinToString(" ")
        if (commandMode) {
            require(!acp && plugins != null) { if (plugins == null) label("missingPlugins") else label("invalidOption") }
            require(!projectContext && "--env-file" !in values && "--session" !in values && "--state-dir" !in values &&
                "--store" !in values &&
                "--context-window" !in values && "--reserve-tokens" !in values && "--keep-recent-tokens" !in values &&
                "--harness-dir" !in values && "--harness-snapshot" !in values) {
                label("offlineSession")
            }
            require(!(listCommands && command != null)) { label("commandUsage") }
            require(if (listCommands) rest.isEmpty() else rest.isEmpty() || literals) { label("commandUsage") }
            prompt = ""
        } else if (acp) {
            require(rest.isEmpty() && !json && "--session" !in values) { label("invalidOption") }
            require("--harness-dir" !in values && "--harness-snapshot" !in values) { label("invalidOption") }
            prompt = ""
        } else {
            prompt = if (rest == listOf("-")) input.bufferedReader(Charsets.UTF_8).readText() else rest.joinToString(" ")
            require(prompt.isNotBlank()) { label("missingPrompt") }
        }
        contextWindow = values["--context-window"]?.let(::parseContextWindow)
        reserveTokens = values["--reserve-tokens"]?.let(::parseReserveTokens)
        keepRecentTokens = values["--keep-recent-tokens"]?.let(::parseKeepRecentTokens)
    }
}

private class CliOutput(private val json: Boolean, private val out: PrintStream, private val err: PrintStream) {
    private var streamingText = false

    fun event(event: AgentEvent) {
        if (json) {
            out.println(toJsonEvent(event))
            return
        }
        when (event) {
            is AgentEvent.MessageUpdate -> if (event.frame.type == "text_delta") {
                val delta = event.frame.fields.string("delta").orEmpty()
                if (delta.isNotEmpty()) {
                    out.print(terminal(delta))
                    out.flush()
                    streamingText = true
                }
            }
            is AgentEvent.MessageEnd -> if (event.message.role == "assistant") {
                if (streamingText) out.println()
                else if (event.message.text.isNotEmpty()) out.println(terminal(event.message.text))
                streamingText = false
            }
            is AgentEvent.ToolStart -> err.println(label("tool") + " " + terminal(event.call.name))
            else -> Unit
        }
    }
}

internal suspend fun runCli(
    args: List<String>,
    env: Map<String, String>,
    input: InputStream,
    out: PrintStream,
    err: PrintStream,
    shutdown: CliShutdown = CliShutdown(),
): Int {
    if (args == listOf("--help") || args == listOf("-h") || args == listOf("acp", "--help")) {
        out.println(label("help"))
        return 0
    }
    return try {
        if (memoraInvocation(args)) {
            return runMemora(args, env, input, out, err)
        }
        if (args.firstOrNull() == "task-context" || args.firstOrNull() == "memory") {
            if (args.drop(1) == listOf("--help") || args == listOf("task-context", "--help") || args == listOf("memory", "--help")) {
                out.println(label("contextHelp"))
                return 0
            }
            return runContextCommand(args, out)
        }
        if (args.firstOrNull() == "harness") {
            if (args.drop(1) == listOf("--help") || args == listOf("harness", "export", "--help") ||
                args == listOf("harness", "evolve", "--help")) {
                out.println(label("harnessHelp"))
                return 0
            }
            if (args.getOrNull(1) == "evolve") return runEvolutionCommand(args.drop(2), env, out, shutdown)
            return runHarnessCommand(args, out)
        }
        if (args.firstOrNull() in remoteCommands) return runRemote(args, env, input, out, err)
        if (args.firstOrNull() == "checks" || args.firstOrNull() == "evidence") {
            if (args.drop(1) == listOf("--help")) {
                out.println(label("help").substringBefore("\n\n"))
                out.println(label("checkHelp"))
                return 0
            }
            return runChecks(CheckArguments(args), out, shutdown)
        }
        if (args.firstOrNull() == "external") return runExternal(args.drop(1), env, input, out)
        val cli = Arguments(args, input)
        if (cli.commandMode) return runPluginCommands(cli, out, err, shutdown)
        val config = modelConfig(env, cli.configFile)
        val limits = config.limits
        val selected = config.model
        val options = config.options
        if (cli.acp) {
            serveAcp(cli, selected, options, limits, input, out, shutdown)
            return 0
        }
        val renderer = CliOutput(cli.json, out, err)
        val agent = cli.openAgent(cli.root, cli.session, selected, options, limits = limits)
        shutdown.hold(agent.cliShutdownTarget()).use {
            err.println(label("session") + " " + agent.sessionId)
            for (issue in agent.diagnostics) err.println(label("resource") + " " + terminal(issue.path + " " + issue.message))
            cli.harnessSnapshot?.let { writeHarnessSnapshot(it, agent.harnessSnapshot(), cli.root, cli.harnessDir) }
            agent.runtime.subscribe { event, _ -> renderer.event(event) }
            val run = agent.prompt(cli.prompt)
            val answer = run.messages.lastOrNull { it.role == "assistant" }
            when {
                run.aborted || answer?.stopReason == StopReason.ABORTED -> 130
                answer?.stopReason == StopReason.STOP -> 0
                else -> {
                    err.println(label("incomplete") + " " + terminal(answer?.fields?.string("errorMessage").orEmpty()))
                    1
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: CheckOutcomeUnavailable) {
        err.println(label("checkUnavailable"))
        3
    } catch (failure: Exception) {
        err.println(label("failed") + " " + terminal(failure.message ?: failure.javaClass.simpleName))
        if (failure is IllegalArgumentException) 2 else 1
    }
}

/** Encode console text as UTF-8 so help, errors and check summaries stay readable. */
internal fun utf8Console(stream: java.io.OutputStream): PrintStream =
    PrintStream(stream, true, Charsets.UTF_8)

fun main(args: Array<String>) {
    // Force UTF-8 on stdout/stderr. JDK 17 follows the native charset, which is ASCII without LANG.
    val out = utf8Console(System.out)
    val err = utf8Console(System.err)
    System.setOut(out)
    System.setErr(err)
    val shutdown = CliShutdown()
    shutdown.install()
    val status = try {
        runBlocking { runCli(args.toList(), System.getenv(), System.`in`, out, err, shutdown) }
    } finally {
        shutdown.release()
    }
    exitProcess(status)
}
