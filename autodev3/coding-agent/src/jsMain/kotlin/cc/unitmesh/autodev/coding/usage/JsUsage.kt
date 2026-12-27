@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.usage

import cc.unitmesh.autodev.agent.asJs
import cc.unitmesh.autodev.agent.asObject
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.coding.compaction.records
import cc.unitmesh.autodev.coding.session.JsSessionManager
import kotlin.js.json

private fun UsageTotals.export() = json(
    "input" to input.toDouble(), "output" to output.toDouble(),
    "cacheRead" to cacheRead.toDouble(), "cacheWrite" to cacheWrite.toDouble(), "cost" to cost,
)

@JsExport fun jsCreateUsageTotals(): dynamic = UsageTotals().export()

@JsExport
fun jsAddUsageToTotals(totals: dynamic, usage: dynamic) {
    val current = UsageTotals(
        (totals.input as Number).toLong(), (totals.output as Number).toLong(),
        (totals.cacheRead as Number).toLong(), (totals.cacheWrite as Number).toLong(),
        totals.cost as Double,
    )
    current.add(asObject(usage))
    js("Object").assign(totals, current.export())
}

@JsExport
fun jsCombineUsage(first: dynamic, second: dynamic): dynamic =
    asJs(combineUsage(if (first == null) null else asObject(first), asObject(second)))

@JsExport
fun jsEstimateMessagesTokens(messages: dynamic) = estimateMessagesTokens(records(messages).map(::Message))

@JsExport
fun jsGetUsageCostBreakdown(entries: dynamic): dynamic = getUsageCostBreakdown(records(entries)).map {
    json("key" to it.key, "cost" to it.cost, "tokens" to it.tokens.toDouble())
}.toTypedArray()

fun ContextUsage?.toJs(): dynamic = if (this == null) undefined else json(
    "tokens" to tokens, "contextWindow" to contextWindow, "percent" to percent,
)

fun SessionStats.toJs(): dynamic = json(
    "sessionFile" to (sessionFile ?: undefined), "sessionId" to sessionId,
    "userMessages" to userMessages, "assistantMessages" to assistantMessages,
    "toolCalls" to toolCalls, "toolResults" to toolResults, "totalMessages" to totalMessages,
    "tokens" to json(
        "input" to tokens.input.toDouble(), "output" to tokens.output.toDouble(),
        "cacheRead" to tokens.cacheRead.toDouble(), "cacheWrite" to tokens.cacheWrite.toDouble(),
        "total" to tokens.total.toDouble(),
    ),
    "cost" to cost, "contextUsage" to contextUsage.toJs(),
)

// Read the manager's live JS views so edits to previously exposed entries are visible.
private fun JsSessionManager.currentUsage(window: Int?): ContextUsage? =
    contextUsage(window) { records(getBranch()) }

@JsExport
fun jsGetContextUsage(manager: JsSessionManager, contextWindow: Int? = null): dynamic =
    manager.currentUsage(contextWindow).toJs()

@JsExport
fun jsGetSessionStats(manager: JsSessionManager, contextWindow: Int? = null, sessionFile: String? = null): dynamic =
    sessionStats(
        records(manager.getEntries()), manager.getSessionId(), sessionFile ?: (manager.getSessionFile() as? String),
        manager.currentUsage(contextWindow),
    ).toJs()
