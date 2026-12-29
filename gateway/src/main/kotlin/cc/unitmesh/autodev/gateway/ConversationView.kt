package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.coding.session.buildContextEntries
import cc.unitmesh.autodev.durable.ConversationSnapshot
import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.ViewDelta
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class StoreConversationView(
    private val store: DurableStore,
    private val sessionId: String,
) {
    suspend fun snapshot(): ConversationSnapshot {
        val loaded = store.load(sessionId)
        val seq = loaded?.journalSeq ?: 0
        val revision = loaded?.seq ?: 0
        val working = if (loaded == null) emptyList() else buildContextEntries(loaded.entries, loaded.leafId)
        return ConversationSnapshot(
            seq,
            buildJsonObject {
                put("sessionId", sessionId)
                put("seq", seq)
                put("revision", revision)
                put("leafId", loaded?.leafId)
                put("entries", buildJsonArray { working.forEach { add(it) } })
            },
            revision,
        )
    }

    /** Journal rows are append-only. Selection is a replaceable value with its own revision. */
    fun watch(afterSeq: Long? = null, afterRevision: Long? = null): Flow<ViewDelta> = flow {
        val initial = if (afterSeq == null) store.cursor(sessionId) else null
        var seq = afterSeq ?: initial?.journalSeq ?: 0
        var revision = afterRevision ?: initial?.seq ?: -1L
        while (true) {
            // Read the high-water mark first. A commit racing readEntries belongs to the next batch.
            val current = store.cursor(sessionId)
            if (current != null && (current.journalSeq > seq || current.seq > revision)) {
                val fresh = if (current.journalSeq > seq) {
                    store.readEntries(sessionId, seq).takeWhile { it.seq <= current.journalSeq }
                } else emptyList()
                check(current.journalSeq == seq + fresh.size && fresh.withIndex().all { (index, row) ->
                    row.seq == seq + index + 1
                }) { "Non-contiguous journal, reload the snapshot" }
                val ops = fresh.map { stored ->
                    buildJsonObject {
                        put("sessionId", sessionId)
                        put("seq", stored.seq)
                        put("entry", stored.entry)
                    }
                } + buildJsonObject {
                    // Old clients have no revision. Reasserting the selected leaf is idempotent.
                    put("sessionId", sessionId)
                    put("type", "selection")
                    put("leafId", current.leafId)
                    put("seq", current.journalSeq)
                    put("revision", current.seq)
                }
                emit(ViewDelta(current.journalSeq, ops, current.seq))
                seq = current.journalSeq
                revision = current.seq
            }
            delay(25)
        }
    }
}
