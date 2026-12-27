package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.durable.ConversationSnapshot
import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.ViewDelta
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class StoreConversationView(
    private val store: DurableStore,
    private val sessionId: String,
) {
    suspend fun snapshot(): ConversationSnapshot {
        val loaded = store.load(sessionId)
        val seq = loaded?.seq ?: 0
        return ConversationSnapshot(
            seq,
            buildJsonObject {
                put("sessionId", sessionId)
                put("seq", seq)
                put("leafId", loaded?.leafId)
                put("entries", loaded?.entries?.size ?: 0)
            },
        )
    }

    fun watch(afterSeq: Long? = null): Flow<ViewDelta> = flow {
        var cursor = afterSeq ?: snapshot().seq
        while (true) {
            val loaded = store.load(sessionId)
            val seq = loaded?.seq ?: 0
            if (seq > cursor) {
                emit(
                    ViewDelta(
                        seq,
                        listOf(
                            buildJsonObject {
                                put("sessionId", sessionId)
                                put("from", cursor)
                                put("to", seq)
                                put("leafId", loaded?.leafId)
                            }
                        ),
                    )
                )
                cursor = seq
            }
            delay(25)
        }
    }
}
