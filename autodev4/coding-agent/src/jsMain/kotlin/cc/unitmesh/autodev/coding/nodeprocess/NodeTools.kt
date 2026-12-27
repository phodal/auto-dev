@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.nodefiles.*
import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json
import kotlinx.coroutines.*

internal class NodeCall(val workspace: Workspace, val options: dynamic, val ctx: dynamic) {
    val host: dynamic = workspace.node.host
    val ops: dynamic = workspace.ops

    fun environment(session: Boolean = false): dynamic {
        val env = localShellEnvironment(host)
        if (session && ctx?.sessionManager != null) {
            env.PI_SESSION_ID = ctx.sessionManager.getSessionId()
            val file = ctx.sessionManager.getSessionFile()
            if (file != null) env.PI_SESSION_FILE = file
            if (ctx.model != null) {
                env.PI_PROVIDER = ctx.model.provider
                env.PI_MODEL = ctx.model.id
            }
            if (ctx.thinkingLevel != null) env.PI_REASONING_LEVEL = ctx.thinkingLevel
        }
        return env
    }
}

private suspend fun execute(
    tool: AgentTool, id: String, args: dynamic, signal: dynamic, update: dynamic
): dynamic {
    checkAbort(signal)
    try {
        return coroutineScope {
            val job = coroutineContext.job
            val abort = { job.cancel(CancellationException("Operation aborted")) }
            signal?.addEventListener("abort", abort)
            try {
                val result = tool.execute(id, asObject(args), AbortSignal { signal?.aborted == true }) {
                    if (update != null) awaitNode(update(asJs(it.fields)))
                }
                asJs(result.fields)
            } finally {
                signal?.removeEventListener("abort", abort)
            }
        }
    } catch (failure: dynamic) {
        checkAbort(signal)
        if (failure is Throwable) throw failure
        error(failure?.message as? String ?: failure.toString())
    }
}

private suspend fun executeBash(
    call: NodeCall, id: String, args: dynamic, signal: dynamic, update: dynamic
): dynamic {
    val spill = BashSpill(call.host)
    val hooked: dynamic = { partial: dynamic ->
        spill.annotate(partial)
        if (update != null) update(partial) else undefined
    }
    return try {
        val result = execute(createBashTool(spill.wrap(NodeBash(call))), id, args, signal, hooked)
        spill.attach(result)
        result
    } catch (failure: dynamic) {
        val message = (failure as? Throwable)?.message ?: (failure?.message as? String) ?: failure.toString()
        // Caller abort deletes the partial log. Timeout and operations abort keep a truncated log.
        if (signal?.aborted == true || !keepsFailedOutput(message)) {
            spill.discard()
            if (failure is Throwable) throw failure
            error(message)
        }
        error(spill.retainFailure(message))
    }
}

private fun keepsFailedOutput(message: String) =
    message == "aborted" || message.endsWith("Command aborted") ||
        message.startsWith("timeout:") || "Command timed out" in message ||
        "Command terminated without an exit code" in message

@JsExport
fun jsNodeProcessTools(host: dynamic): dynamic {
    val node = NodeFiles(host)
    fun factory(localSearch: Boolean = false, shell: Boolean = false, bind: (NodeCall) -> AgentTool): (String, dynamic) -> dynamic =
        { cwd, options ->
            val ops = options?.operations
            val workspace = Workspace(node, cwd, ops, remoteRead = ops != null && !localSearch, deferMissing = shell)
            fun tool(ctx: dynamic) = bind(NodeCall(workspace, options, ctx))
            val definition = asJs(tool(null).declaration.toJson())
            definition.label = definition.name
            definition.promptSnippet = builtinContributions.getValue(definition.name).snippet
            if (definition.name == "bash" && options?.exposeSessionEnvironment != false) {
                definition.promptGuidelines = arrayOf(
                    "You can inspect PI_* environment variables for current model and session details."
                )
            }
            if (definition.name == "bash") {
                definition.constrainedSampling = json("type" to "json_schema", "strict" to "prefer")
                definition.outputSchema = asJs(bashOutputSchema)
            }
            definition.execute = { id: String, args: dynamic, signal: dynamic, update: dynamic, ctx: dynamic ->
                startPromise {
                    if (definition.name == "bash") executeBash(NodeCall(workspace, options, ctx), id, args, signal, update)
                    else execute(tool(ctx), id, args, signal, update)
                }
            }
            definition
        }
    return json(
        "createBashTool" to factory(shell = true) { createBashTool(NodeBash(it)) },
        "createGrepTool" to factory(localSearch = true) { createGrepTool(NodeSearch(it)) },
        "createFindTool" to factory { createFindTool(NodeSearch(it)) },
        "relativizeFindResultPath" to { result: String, root: String, path: dynamic ->
            relativizeFindResultPath(result, root, path ?: host.path)
        },
        "createLsTool" to factory { createLsTool(NodeSearch(it)) }
    )
}
