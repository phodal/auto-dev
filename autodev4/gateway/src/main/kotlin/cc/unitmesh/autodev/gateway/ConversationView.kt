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
        val entries = store.readEntries(sessionId)
        val seq = entries.lastOrNull()?.seq ?: loaded?.seq ?: 0
        val working = if (loaded == null) emptyList() else buildContextEntries(loaded.entries, loaded.leafId)
        return ConversationSnapshot(
            seq,
            buildJsonObject {
                put("sessionId", sessionId)
                put("seq", seq)
                put("leafId", loaded?.leafId)
                put("entries", buildJsonArray { working.forEach { add(it) } })
            },
        )
    }

    fun watch(afterSeq: Long? = null): Flow<ViewDelta> = flow {
        var cursor = afterSeq ?: snapshot().seq
        while (true) {
            val fresh = store.readEntries(sessionId, cursor)
            if (fresh.isNotEmpty()) {
                val seq = fresh.last().seq
                emit(
                    ViewDelta(
                        seq,
                        fresh.map { stored ->
                            buildJsonObject {
                                put("sessionId", sessionId)
                                put("seq", stored.seq)
                                put("entry", stored.entry)
                            }
                        },
                    )
                )
                cursor = seq
            }
            delay(25)
        }
    }
}
