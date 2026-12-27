package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.coding.nodefiles.awaitNode
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import kotlin.js.json
import kotlin.math.ceil
import kotlinx.coroutines.*

internal class NodeBash(private val call: NodeCall) : ProcessOperations {
    override suspend fun run(
        command: String, timeoutSeconds: Double?, context: OperationContext, emit: suspend (String) -> Unit
    ): Int? {
        suspend fun execute(): Int? {
            val options = call.options
            val local = call.ops == null
            require(!local || options?.trustedShell == true) { "Local bash requires trustedShell: true" }
            val workspace = call.workspace
            val cwd = workspace.checked(workspace.candidates(".", call.ctx, false).first())
            val prefix = options?.commandPrefix as? String
            val input = if (prefix.isNullOrEmpty()) command else "$prefix\n$command"
            val base = json("command" to input, "cwd" to cwd, "env" to call.environment(options?.exposeSessionEnvironment != false))
            val spec: dynamic = if (options?.spawnHook == null) base else awaitNode(options.spawnHook(base))
            context.checkActive()
            require(spec?.command is String && spec.cwd is String && spec.env != null && jsTypeOf(spec.env) == "object") {
                "Invalid spawn context"
            }
            if (!local) return custom(spec, timeoutSeconds, emit)

            val resolver = options?.getShellConfig
            val launch = readShellConfig(if (jsTypeOf(resolver) == "function") {
                resolver(options?.shellPath ?: undefined)
            } else lookupShellConfig(call.host, options?.shellPath as? String))
            val transport = launch.transport
            val commandText = spec.command as String
            val args = if (transport == "argv") launch.args + commandText else launch.args
            val env = if (transport == "env") copyEnv(spec.env) else spec.env
            if (transport == "env") env[SHELL_COMMAND_ENV_VAR] = commandText
            val stdin = if (transport == "stdin") commandText else null
            val code = call.runChild(context, launch.shell, args, spec.cwd, env, stdin, idleAfterExit = true) { text, _ ->
                emit(text)
                true
            }
            return code ?: 1
        }
        if (timeoutSeconds == null) return execute()
        val result = withTimeoutOrNull(ceil(timeoutSeconds * 1000).toLong()) {
            // Preserve null as an abnormal exit distinct from a timeout.
            execute() to Unit
        } ?: error("Command timed out after $timeoutSeconds seconds")
        return result.first
    }

    private suspend fun custom(
        spec: dynamic, timeout: Double?, emit: suspend (String) -> Unit
    ): Int? = coroutineScope {
        val controller = js("new AbortController()")
        val decoder = call.host.decoder()
        val pending = StringBuilder()
        var accepting = true
        var emitting = false
        // Pi's synchronous onData has no backpressure. Bound only the backlog during an async update.
        fun push(data: dynamic) {
            // An asynchronous host may call onData outside its promise's exception handler.
            launch(start = CoroutineStart.UNDISPATCHED) {
                val text: String = if (data == null) decoder.end() else decoder.write(data)
                if (text.isEmpty()) return@launch
                if (emitting) {
                    check(pending.length + text.length <= 1024 * 1024) { "Host process output queue exceeded" }
                    pending.append(text)
                    return@launch
                }
                emitting = true
                emit(text)
                while (pending.isNotEmpty()) {
                    val next = pending.toString()
                    pending.clear()
                    emit(next)
                }
                emitting = false
            }
        }
        val onData: (dynamic) -> Unit = { data ->
            if (accepting && isActive) push(data)
        }
        val params = json(
            "signal" to controller.signal, "timeout" to (timeout ?: undefined),
            "env" to spec.env, "onData" to onData
        )
        try {
            val result = awaitNode(call.ops.exec(spec.command, spec.cwd, params))
            push(null)
            result.exitCode as Int?
        } catch (failure: dynamic) {
            controller.abort()
            val message = failure?.message as? String
            if (message != null && message.startsWith("timeout:")) {
                error("Command timed out after " + message.substringAfter(':') + " seconds")
            }
            throw failure
        } finally {
            accepting = false
        }
    }
}
