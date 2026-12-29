package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.durable.DocumentRef
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A retry cannot substitute a later conversation or silently start another logical request. */
class SubmissionConflict(message: String) : IllegalStateException(message)

internal fun activeSubmission(sessionId: String) = DocumentRef("active-prompt", sessionId, "current")

internal data class DurableSubmission(
    val id: String, val text: String, val leaf: String?, val observed: JsonObject? = null,
) {
    fun record(attempt: Attempt, status: String, result: RunResult? = null) = buildJsonObject {
        put("requestId", id)
        put("text", text)
        put("attemptId", attempt.id)
        put("status", status)
        leaf?.let { put("leafId", it) }
        if (result != null) {
            put("aborted", result.aborted)
            put("messages", JsonArray(result.messages.map { it.fields }))
            put("steering", JsonArray(result.pendingSteering.map { it.fields }))
            put("followUps", JsonArray(result.pendingFollowUps.map { it.fields }))
        }
    }
}

internal fun JsonObject.submissionResult(sessionId: String): RunResult {
    fun missing(): Nothing = throw SubmissionConflict("Original submission result unavailable. Reconcile the session journal.")
    fun messages(key: String) = (get(key) as? JsonArray)?.map { Message(it.jsonObject) } ?: missing()
    return RunResult(
        Attempt(sessionId, string("attemptId") ?: missing()), messages("messages"),
        get("aborted")?.jsonPrimitive?.booleanOrNull ?: missing(), messages("steering"), messages("followUps"),
    )
}
