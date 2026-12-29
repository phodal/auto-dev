@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.coding.compaction.checkActive
import cc.unitmesh.autodev.coding.session.jsArray
import kotlin.js.json
import kotlinx.serialization.json.Json

@JsExport
fun jsResolveTreeNavigationTarget(entry: dynamic): dynamic {
    val target = resolveTreeNavigationTarget(asObject(entry))
    val result = json("newLeafId" to target.newLeafId)
    target.editorText?.let { result["editorText"] = it }
    return result
}

private fun TreePreparation.toJs() = json(
    "targetId" to targetId, "oldLeafId" to oldLeafId, "commonAncestorId" to commonAncestorId,
    "entriesToSummarize" to entriesToSummarize.jsArray(), "userWantsSummary" to options.summarize,
    "customInstructions" to (options.customInstructions ?: undefined), "replaceInstructions" to options.replaceInstructions,
    "label" to (options.label ?: undefined)
)

private fun treeDecision(value: dynamic): TreeDecision {
    val summary = value?.summary
    return TreeDecision(
        cancel = value?.cancel == true,
        summary = if (summary == null) null else NavigationSummary(
            summary.summary,
            if (summary.details == null) null else Json.parseToJsonElement(JSON.stringify(summary.details)),
            if (summary.usage == null) null else asObject(summary.usage)
        ),
        customInstructions = value?.customInstructions as? String,
        replaceInstructions = value?.replaceInstructions as? Boolean,
        label = value?.label as? String
    )
}

internal suspend fun JsAgentSession.navigate(
    session: AgentSession, targetId: String, params: dynamic, installed: () -> Unit
): dynamic {
    val old = session.manager.leafId
    val summarize = params?.summarize == true
    val reserve = if (settingsManager?.getBranchSummarySettings == null) 0
        else (settingsManager.getBranchSummarySettings().reserveTokens as? Number)?.toInt() ?: 0
    lateinit var result: NavigationResult
    agent.managed { signal ->
        try {
            if (summarize) routing.resetSummaryRoute()
            val options = NavigationOptions(
                summarize, params?.customInstructions as? String, params?.replaceInstructions == true,
                params?.label as? String, resolveTokenBudget = {
                    signal.checkActive()
                    val route = routing.summaryRoute(model, thinkingLevel)
                    signal.checkActive()
                    val window = ((route?.model ?: model)?.contextWindow as? Number)?.toInt() ?: 0
                    (if (window > 0) window else 128000) - reserve
                }
            )
            val summarizer = if (summarize) summaryStream(defaultStream, "branchSummary") else null
            result = session.navigateTree(targetId, options, summarizer, signal) { preparation ->
                val event = json("type" to "session_before_tree", "preparation" to preparation.toJs(), "signal" to agent.signal)
                val decision = if (extensionRunner?.emit == null) null else resolve(extensionRunner.emit(event))
                treeDecision(decision)
            }
        } catch (failure: Throwable) {
            if (!signal.aborted) throw failure
            result = NavigationResult(cancelled = true, aborted = true)
        } finally {
            if (summarize) routing.resetSummaryRoute()
        }
    }
    val output = json("cancelled" to result.cancelled)
    result.editorText?.let { output["editorText"] = it }
    if (result.aborted) output["aborted"] = true
    result.summaryEntry?.let { output["summaryEntry"] = asJs(it) }
    if (result.changed) {
        installed()
        val event = json(
            "type" to "session_tree", "oldLeafId" to old, "newLeafId" to session.manager.leafId,
            "summaryEntry" to (output["summaryEntry"] ?: undefined),
            "fromExtension" to (output.asDynamic().summaryEntry?.fromHook ?: undefined)
        )
        resolve(_emitExtensionEvent(event))
    }
    return output
}
