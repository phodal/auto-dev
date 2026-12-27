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
        val env: dynamic = json()
        for (name in listOf("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TZ")) {
            val value = host.process.env[name]
            if (value != null) env[name] = value
        }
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

@JsExport
fun jsNodeProcessTools(host: dynamic): dynamic {
    val node = NodeFiles(host)
    fun factory(localSearch: Boolean = false, bind: (NodeCall) -> AgentTool): (String, dynamic) -> dynamic =
        { cwd, options ->
            val ops = options?.operations
            val workspace = Workspace(node, cwd, ops, remoteRead = ops != null && !localSearch)
            fun tool(ctx: dynamic) = bind(NodeCall(workspace, options, ctx))
            val definition = asJs(tool(null).declaration.toJson())
            definition.label = definition.name
            definition.promptSnippet = builtinContributions.getValue(definition.name).snippet
            if (definition.name == "bash" && options?.exposeSessionEnvironment != false) {
                definition.promptGuidelines = arrayOf(
                    "You can inspect PI_* environment variables for current model and session details."
                )
            }
            if (definition.name == "bash") definition.constrainedSampling = json("type" to "json_schema", "strict" to "prefer")
            definition.execute = { id: String, args: dynamic, signal: dynamic, update: dynamic, ctx: dynamic ->
                startPromise { execute(tool(ctx), id, args, signal, update) }
            }
            definition
        }
    return json(
        "createBashTool" to factory { createBashTool(NodeBash(it)) },
        "createGrepTool" to factory(localSearch = true) { createGrepTool(NodeSearch(it)) },
        "createFindTool" to factory { createFindTool(NodeSearch(it)) },
        "relativizeFindResultPath" to { result: String, root: String, path: dynamic ->
            relativizeFindResultPath(result, root, path ?: host.path)
        },
        "createLsTool" to factory { createLsTool(NodeSearch(it)) }
    )
}
