@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.asJs
import cc.unitmesh.autodev.ai.Message
import kotlin.js.Date
import kotlinx.serialization.json.*

@JsExport val jsCompactionSummaryPrefix = COMPACTION_SUMMARY_PREFIX
@JsExport val jsCompactionSummarySuffix = COMPACTION_SUMMARY_SUFFIX
@JsExport val jsBranchSummaryPrefix = BRANCH_SUMMARY_PREFIX
@JsExport val jsBranchSummarySuffix = BRANCH_SUMMARY_SUFFIX

private fun JsonObjectBuilder.truncationFields(raw: dynamic) {
    put("fullOutputPath", raw.fullOutputPath as? String)
    put("fullOutputError", raw.fullOutputError as? String)
}

private fun JsonObjectBuilder.bashFields(raw: dynamic) {
    put("command", raw.command as? String)
    put("output", raw.output as? String)
    put("exitCode", raw.exitCode as? Number)
    put("cancelled", raw.cancelled as? Boolean)
    put("truncated", raw.truncated as? Boolean)
    truncationFields(raw)
}

@JsExport fun jsBashExecutionToText(message: dynamic) = bashExecutionToText(buildJsonObject { bashFields(message) })
@JsExport fun jsBashTruncationNote(message: dynamic) = bashTruncationNote(buildJsonObject { truncationFields(message) })

// JS Date also accepts non-ISO input and returns NaN for invalid dates.
private fun Message.exportCreated(timestamp: String): dynamic {
    val result = asJs(fields)
    result.timestamp = Date(timestamp).getTime()
    return result
}

@JsExport
fun jsCreateBranchSummaryMessage(summary: String, fromId: String?, timestamp: String): dynamic =
    createBranchSummaryMessage(summary, fromId, timestamp).exportCreated(timestamp)

@JsExport
fun jsCreateCompactionSummaryMessage(summary: String, tokensBefore: Int, timestamp: String): dynamic =
    createCompactionSummaryMessage(summary, tokensBefore, timestamp).exportCreated(timestamp)

@JsExport
fun jsCreateCustomMessage(
    customType: String, content: dynamic, display: Boolean, details: dynamic, timestamp: String,
): dynamic {
    // Blocks and opaque extension details stay on the host, including an explicit undefined.
    val value = (content as? String)?.let { JsonPrimitive(it) } ?: JsonArray(emptyList())
    val result = createCustomMessage(customType, value, display, null, timestamp).exportCreated(timestamp)
    result.content = content
    result.details = details
    return result
}

@JsExport
fun jsConvertToLlm(messages: dynamic): dynamic {
    val result = js("[]")
    for (i in 0 until (messages.length as Int)) {
        val raw = messages[i]
        val role = raw.role as? String ?: continue
        // Avoid serializing model messages, private details, or large image blocks.
        val content: dynamic = if (role == "custom") raw.content else null
        val fields = buildJsonObject {
            put("role", role)
            when (role) {
                "bashExecution" -> if (raw.excludeFromContext == true) put("excludeFromContext", true)
                    else bashFields(raw)
                "branchSummary", "compactionSummary" -> put("summary", raw.summary as? String)
                "custom" -> (content as? String)?.let { put("content", it) }
            }
        }
        val input = Message(fields)
        val projected = toLlmMessage(input) ?: continue
        if (projected === input) {
            result.push(raw)
        } else {
            val user = asJs(projected.fields)
            user.timestamp = raw.timestamp
            if (role == "custom" && content !is String) user.content = content
            result.push(user)
        }
    }
    return result
}
