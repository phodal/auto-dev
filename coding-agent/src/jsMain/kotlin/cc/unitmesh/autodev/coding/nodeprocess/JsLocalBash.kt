@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlin.js.json
import kotlin.math.ceil
import kotlinx.coroutines.*

private const val MAX_TIMEOUT_MS = 2_147_483_647
private const val MAX_TIMEOUT_SECONDS = MAX_TIMEOUT_MS / 1000.0

@JsExport
fun jsGetShellConfig(host: dynamic, customShellPath: dynamic = undefined): dynamic =
    lookupShellConfig(host, customShellPath as? String)

@JsExport
fun jsCreateLocalBashOperations(host: dynamic, options: dynamic = undefined): dynamic {
    val shellPath = options?.shellPath as? String
    val injected = options?.getShellConfig ?: host.getShellConfig
    val resolve: (String?) -> dynamic = { custom ->
        if (injected != null && jsTypeOf(injected) == "function") injected(custom ?: undefined)
        else lookupShellConfig(host, custom)
    }
    val lookup = cachedShellLookup(host, resolve)
    val operations: dynamic = json()
    operations.exec = { command: String, cwd: String, params: dynamic ->
        startPromise { execLocal(host, lookup, shellPath, command, cwd, params) }
    }
    return operations
}

private suspend fun execLocal(
    host: dynamic, lookup: (String?) -> dynamic, shellPath: String?,
    command: String, cwd: String, params: dynamic
): dynamic {
    val timeout = params?.timeout
    val timeoutMs = resolveTimeoutMs(timeout)
    val signal = params?.signal
    if (signal?.aborted == true) error("aborted")
    val launch = readShellConfig(lookup(shellPath))
    try {
        host.fs.accessSync(cwd, host.fs.constants.F_OK)
    } catch (_: dynamic) {
        error("Working directory does not exist: $cwd\nCannot execute bash commands.")
    }
    val env = copyEnv(params?.env ?: localShellEnvironment(host))
    val argv = if (launch.transport == "argv") launch.args + command else launch.args
    if (launch.transport == "env") env[SHELL_COMMAND_ENV_VAR] = command
    val stdin = if (launch.transport == "stdin") command else null
    val onData = params?.onData
    val context = OperationContext("local-bash", AbortSignal { signal?.aborted == true })
    val timeoutSeconds = timeout as? Number
    suspend fun execute(): Int {
        val code = runLocalChild(host, context, launch.shell, argv, cwd, env, stdin, idleAfterExit = true) { text, _ ->
            if (onData != null) onData(toBuffer(host, text))
            true
        }
        if (signal?.aborted == true) error("aborted")
        return code ?: 1
    }
    return coroutineScope {
        val job = coroutineContext.job
        val abort: () -> Unit = { job.cancel(CancellationException("aborted")) }
        signal?.addEventListener("abort", abort)
        try {
            val exitCode = if (timeoutMs == null) execute() else {
                val finished = withTimeoutOrNull(ceil(timeoutMs).toLong()) { execute() to Unit }
                    ?: error("timeout:${timeoutSeconds ?: timeout}")
                finished.first
            }
            json("exitCode" to exitCode)
        } catch (failure: CancellationException) {
            if (signal?.aborted == true) error("aborted")
            throw failure
        } finally {
            signal?.removeEventListener("abort", abort)
        }
    }
}

private fun resolveTimeoutMs(timeout: dynamic): Double? {
    if (timeout == null || timeout === undefined) return null
    val seconds = timeout as? Number ?: error("Invalid timeout: must be a finite number of seconds")
    val value = seconds.toDouble()
    if (!value.isFinite() || value <= 0) error("Invalid timeout: must be a finite number of seconds")
    val timeoutMs = value * 1000
    if (timeoutMs > MAX_TIMEOUT_MS) error("Invalid timeout: maximum is $MAX_TIMEOUT_SECONDS seconds")
    return timeoutMs
}

private fun toBuffer(host: dynamic, text: String): dynamic {
    val from = host.bufferFrom
    if (from != null && jsTypeOf(from) == "function") return from(text)
    return js("Buffer").from(text, "utf8")
}
