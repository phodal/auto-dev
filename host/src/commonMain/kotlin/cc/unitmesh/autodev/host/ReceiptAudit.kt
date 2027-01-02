package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.DurableStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Session-scoped audit of receipts a human already reconciled. Later receipts stay blocking. */
internal fun receiptAuditRef(sessionId: String) = DocumentRef("receipt-audit", sessionId, "audited")

internal fun receiptKey(receipt: DurableReceipt) = "${receipt.attemptId}/${receipt.callId}"

internal fun receiptKey(attemptId: String, callId: String) = "$attemptId/$callId"

internal suspend fun DurableStore.auditedReceiptKeys(sessionId: String): Set<String> {
    val document = readDocument(sessionId, receiptAuditRef(sessionId)) ?: return emptySet()
    val receipts = document["receipts"] as? JsonArray ?: return emptySet()
    return receipts.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
}

internal suspend fun DurableStore.hasBlockingUnconfirmedReceipt(sessionId: String): Boolean {
    if (!hasUnconfirmedReceipt(sessionId)) return false
    val audited = auditedReceiptKeys(sessionId)
    return unconfirmedReceiptKeys(sessionId).any { it !in audited }
}

/** Call ids whose unconfirmed receipts a human already audited. Later calls stay blocking. */
internal suspend fun DurableStore.auditedCallIds(sessionId: String): Set<String> {
    val audited = auditedReceiptKeys(sessionId)
    return listReceipts(sessionId).filter { receiptKey(it) in audited }.map { it.callId }.toSet()
}

internal fun mergeReceiptAudit(
    previous: JsonObject?,
    requestId: String,
    outcome: String,
    pending: List<DurableReceipt>,
): JsonObject {
    val receipts = linkedSetOf<String>()
    val requests = linkedSetOf<String>()
    previous?.get("receipts")?.jsonArray?.forEach { receipts += it.jsonPrimitive.content }
    previous?.get("requests")?.jsonArray?.forEach { requests += it.jsonPrimitive.content }
    pending.filter { it.result == null }.forEach { receipts += receiptKey(it) }
    requests += requestId
    return buildJsonObject {
        put("requestId", requestId)
        put("outcome", outcome)
        put("receipts", JsonArray(receipts.map(::JsonPrimitive)))
        put("requests", JsonArray(requests.map(::JsonPrimitive)))
    }
}
