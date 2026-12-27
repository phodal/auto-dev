@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.coding.session.ProjectedSessionEntry
import cc.unitmesh.autodev.coding.session.SessionContext
import cc.unitmesh.autodev.coding.session.SessionProjection
import kotlin.js.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal fun decode(value: dynamic): JsonObject = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
internal fun records(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonArray.map { it.jsonObject }
internal fun JsonElement.export(): dynamic = JSON.parse<dynamic>(toString())
internal fun List<JsonObject>.exportMessages(): dynamic = JsonArray(this).export()

internal fun settings(value: dynamic) = CompactionSettings(
    value?.enabled as? Boolean ?: DEFAULT_COMPACTION_SETTINGS.enabled,
    (value?.reserveTokens as? Number)?.toInt() ?: DEFAULT_COMPACTION_SETTINGS.reserveTokens,
    (value?.keepRecentTokens as? Number)?.toInt() ?: DEFAULT_COMPACTION_SETTINGS.keepRecentTokens,
)

private fun CompactionSettings.export(): dynamic = json(
    "enabled" to enabled, "reserveTokens" to reserveTokens, "keepRecentTokens" to keepRecentTokens,
)

@JsExport val jsDefaultCompactionSettings: dynamic = DEFAULT_COMPACTION_SETTINGS.export()
@JsExport val jsSummarizationSystemPrompt = SUMMARIZATION_SYSTEM_PROMPT
@JsExport fun jsCalculateContextTokens(usage: dynamic) = calculateContextTokens(decode(usage))
@JsExport fun jsEstimateTokens(message: dynamic) = estimateTokens(decode(message))
@JsExport fun jsGetLastAssistantUsage(entries: dynamic): dynamic =
    getLastAssistantUsage(records(entries))?.export() ?: undefined

private fun ContextUsageEstimate.export(): dynamic = json(
    "tokens" to tokens, "usageTokens" to usageTokens, "trailingTokens" to trailingTokens,
    "lastUsageIndex" to lastUsageIndex,
)

@JsExport fun jsEstimateContextTokens(messages: dynamic): dynamic = estimateContextTokens(records(messages)).export()

@JsExport
fun jsEstimateProjectedContextTokens(projection: dynamic, branchEntries: dynamic): dynamic =
    estimateProjectedContextTokens(readProjection(projection), records(branchEntries)).export()

internal fun readProjection(projection: dynamic): SessionProjection {
    val sources = List(projection.entries.length as Int) {
        val entry = projection.entries[it]
        ProjectedSessionEntry(decode(entry.sourceEntry), records(entry.messages))
    }
    val context = SessionContext(records(projection.messages), projection.thinkingLevel as? String ?: "off", null)
    return SessionProjection(sources, context)
}

@JsExport fun jsShouldCompact(tokens: Int, window: Int, options: dynamic = undefined) =
    shouldCompact(tokens, window, settings(options))

@JsExport fun jsFindTurnStartIndex(entries: dynamic, entryIndex: Int, startIndex: Int) =
    findTurnStartIndex(records(entries), entryIndex, startIndex)

@JsExport
fun jsFindCutPoint(entries: dynamic, startIndex: Int, endIndex: Int, keepRecentTokens: Int): dynamic {
    val cut = findCutPoint(records(entries), startIndex, endIndex, keepRecentTokens)
    return json(
        "firstKeptEntryIndex" to cut.firstKeptEntryIndex, "turnStartIndex" to cut.turnStartIndex,
        "isSplitTurn" to cut.isSplitTurn,
    )
}

@JsExport fun jsSerializeConversation(messages: dynamic) = serializeConversation(records(messages))

@JsExport fun jsCreateFileOps(): dynamic = json(
    "read" to js("new Set()"), "written" to js("new Set()"), "edited" to js("new Set()"),
)

private fun FileOperations.export(target: dynamic): dynamic {
    for (file in read) target.read.add(file)
    for (file in written) target.written.add(file)
    for (file in edited) target.edited.add(file)
    return target
}

private fun strings(values: dynamic) = js("Array").from(values).unsafeCast<Array<String>>().toList()
internal fun fileOps(value: dynamic) = FileOperations(
    strings(value.read).toMutableSet(), strings(value.written).toMutableSet(), strings(value.edited).toMutableSet(),
)

@JsExport
fun jsExtractFileOpsFromMessage(message: dynamic, target: dynamic) {
    val ops = FileOperations()
    extractFileOpsFromMessage(decode(message), ops)
    ops.export(target)
}

@JsExport fun jsComputeFileLists(value: dynamic): dynamic = computeFileLists(fileOps(value)).toJson().export()
@JsExport fun jsFormatFileOperations(readFiles: dynamic, modifiedFiles: dynamic) =
    formatFileOperations(strings(readFiles), strings(modifiedFiles))

@JsExport
fun jsPrepareCompaction(entries: dynamic, options: dynamic = undefined): dynamic {
    val p = prepareCompaction(records(entries), settings(options)) ?: return undefined
    return exportPreparation(p)
}

internal fun exportPreparation(p: CompactionPreparation): dynamic {
    return json(
        "firstKeptEntryId" to p.firstKeptEntryId, "messagesToSummarize" to p.messagesToSummarize.exportMessages(),
        "turnPrefixMessages" to p.turnPrefixMessages.exportMessages(), "isSplitTurn" to p.isSplitTurn,
        "tokensBefore" to p.tokensBefore, "previousSummary" to (p.previousSummary ?: undefined),
        "fileOps" to p.fileOps.export(jsCreateFileOps()), "settings" to p.settings.export(),
    )
}

@JsExport
fun jsCollectEntriesForBranchSummary(session: dynamic, oldLeafId: String?, newLeafId: String?): dynamic {
    val result = collectBranch(oldLeafId, newLeafId) { records(session.getBranch(it)) }
    return json("entries" to result.entries.exportMessages(), "commonAncestorId" to result.commonAncestorId)
}

@JsExport
fun jsPrepareBranchEntries(entries: dynamic, tokenBudget: Int = 0): dynamic {
    val p = prepareBranchEntries(records(entries), tokenBudget)
    return json(
        "messages" to p.messages.exportMessages(), "fileOps" to p.fileOps.export(jsCreateFileOps()),
        "totalTokens" to p.totalTokens,
    )
}
