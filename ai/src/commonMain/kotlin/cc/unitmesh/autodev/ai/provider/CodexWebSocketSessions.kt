@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.concurrent.atomics.AtomicReference

/** A single, exclusive, cancellable connection. No application data travels in the URL. */
interface CodexWebSocket {
    val isOpen: Boolean
    suspend fun send(text: String)
    suspend fun receive(): String
    /** Discard unconsumed frames and detach request-specific listeners before caching. */
    fun idle()
    fun close(reason: String)
}

fun interface CodexWebSocketFactory {
    suspend fun connect(url: String, headers: Map<String, String>): CodexWebSocket

    /** A host can opt into reuse by providing a secure fingerprint. Never return raw credentials. */
    fun fingerprint(scope: String): String? = null
}

internal class CodexSocketFailure(val diagnostic: String) : Exception(diagnostic)
internal data class CodexSocketKey(val session: String, val scope: String)
internal class CodexConnection(val socket: CodexWebSocket, val opened: Long) {
    var previous: CodexContinuation? = null

    fun close(reason: String) {
        try { socket.close(reason) } catch (_: Exception) { /* Closing is idempotent. */ }
    }
}

private class Lease(val session: String?, val job: Job)
private class Idle(val connection: CodexConnection, val timer: Job)
private data class Pool(
    val idle: Map<CodexSocketKey, Idle> = emptyMap(),
    val active: Set<Lease> = emptySet(),
    val fallback: Set<CodexSocketKey> = emptySet(),
    val stats: Map<String, JsonObject> = emptyMap(),
)

/** A host-owned pool. Only idle connections may be claimed, and only by the same authenticated scope. */
class CodexWebSocketSessions(
    private val factory: CodexWebSocketFactory,
    private val timers: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clock: () -> Long = ::nowMs,
) {
    private val state = AtomicReference(Pool())

    // Retrying an update must not repeat side effects such as closing a newly claimed socket.
    private inline fun change(transform: (Pool) -> Pool): Pool {
        while (true) {
            val before = state.load()
            if (state.compareAndSet(before, transform(before))) return before
        }
    }

    fun close(sessionId: String? = null) {
        fun matches(id: String?) = sessionId == null || id == sessionId
        val old = change { current ->
            current.copy(
                idle = current.idle.filterKeys { !matches(it.session) },
                active = current.active.filterNot { matches(it.session) }.toSet(),
            )
        }
        old.idle.forEach { (key, entry) ->
            if (matches(key.session)) {
                entry.timer.cancel()
                entry.connection.close("session_closed")
            }
        }
        old.active.forEach { if (matches(it.session)) it.job.cancel() }
    }

    fun stats(sessionId: String): JsonObject? = state.load().stats[sessionId]

    fun resetStats(sessionId: String? = null) {
        change { current ->
            current.copy(
                stats = current.stats.filterKeys { sessionId != null && sessionId != it },
                fallback = current.fallback.filter { sessionId != null && sessionId != it.session }.toSet(),
            )
        }
    }

    internal fun key(request: ModelRequest, wire: ChatHttpRequest): CodexSocketKey? {
        val session = request.sessionId?.takeIf { it.isNotBlank() } ?: return null
        if (request.options.string("cacheRetention") == "none") return null
        val scope = buildJsonObject {
            put("endpoint", wire.url)
            put("provider", request.model.provider)
            put("model", request.model.id)
            put("identity", request.options["identity"] ?: JsonNull)
            putJsonObject("headers") {
                wire.headers.keys.sorted().forEach { put(it, wire.headers.getValue(it)) }
            }
        }
        val tag = factory.fingerprint(scope.toString())?.takeIf { it.isNotBlank() } ?: return null
        return CodexSocketKey(session, tag)
    }

    internal fun disabled(key: CodexSocketKey?) = key != null && key in state.load().fallback

    internal fun failure(key: CodexSocketKey?, failure: String?, fallback: Boolean) {
        if (key == null) return
        change { current ->
            val stats = current.stats[key.session] ?: initialStats
            val next = stats.toMutableMap()
            if (failure != null) {
                next.increment("websocketFailures")
                next["lastWebSocketError"] = JsonPrimitive(failure)
            }
            if (fallback) next.increment("sseFallbacks")
            next["websocketFallbackActive"] = JsonPrimitive(true)
            current.copy(fallback = current.fallback + key, stats = current.stats + (key.session to JsonObject(next)))
        }
    }

    internal fun request(key: CodexSocketKey?, reused: Boolean, cached: Boolean, body: JsonObject) {
        if (key == null) return
        change { current ->
            val next = (current.stats[key.session] ?: initialStats).toMutableMap()
            next.increment("requests")
            next.increment(if (reused) "connectionsReused" else "connectionsCreated")
            if (cached) next.increment("cachedContextRequests")
            if (body.enabled("store")) next.increment("storeTrueRequests")
            val count = JsonPrimitive(body.getValue("input").jsonArray.size)
            next["lastInputItems"] = count
            val previous = body["previous_response_id"]
            if (previous != null) {
                next.increment("deltaRequests")
                next["lastDeltaInputItems"] = count
                next["lastPreviousResponseId"] = previous
            } else {
                next.increment("fullContextRequests")
                next.remove("lastDeltaInputItems")
                next.remove("lastPreviousResponseId")
            }
            current.copy(stats = current.stats + (key.session to JsonObject(next)))
        }
    }

    internal suspend fun use(
        key: CodexSocketKey?, url: String, headers: Map<String, String>, timeout: Long, signal: AbortSignal,
        run: suspend (CodexConnection, Boolean) -> Message,
    ): Message = coroutineScope {
        val lease = Lease(key?.session, coroutineContext.job)
        val cancelled = launch {
            signal.awaitAbort()
            lease.job.cancel()
        }
        val old = change { it.copy(
            idle = if (key == null) it.idle else it.idle - key,
            active = it.active + lease,
        ) }
        val idle = key?.let { old.idle[it] }
        idle?.timer?.cancel()
        var connection = idle?.connection
        var keep = false
        try {
            if (connection != null && (!connection.socket.isOpen || clock() - connection.opened >= MAX_AGE_MS)) {
                connection.close("connection_age_limit")
                connection = null
            }
            val reused = connection != null
            if (connection == null) {
                connection = withTimeoutOrNull(timeout) {
                    val socket = try { factory.connect(url, headers) } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        throw CodexSocketFailure("WebSocket connection failed")
                    }
                    CodexConnection(socket, clock()).also { connection = it }
                } ?: throw CodexSocketFailure("WebSocket connect timeout after ${timeout}ms")
            }
            val active = checkNotNull(connection)
            ensureActive()
            val result = run(active, reused)
            ensureActive()
            if (signal.aborted) throw CancellationException("Request was aborted")
            keep = key != null && active.socket.isOpen && result.stopReason in setOf(StopReason.STOP, StopReason.TOOL_USE)
            if (keep) active.socket.idle()
            result
        } finally {
            cancelled.cancel()
            release(lease, if (keep) key else null, connection)
        }
    }

    private fun release(lease: Lease, key: CodexSocketKey?, connection: CodexConnection?) {
        if (key == null || connection == null) {
            change { it.copy(active = it.active - lease) }
            connection?.close("done")
            return
        }
        val timer = timers.launch(start = CoroutineStart.LAZY) { delay(IDLE_MS) }
        val entry = Idle(connection, timer)
        val old = change { current ->
            val available = lease in current.active && key !in current.idle
            current.copy(
                active = current.active - lease,
                idle = if (available) current.idle + (key to entry) else current.idle,
            )
        }
        if (lease !in old.active || key in old.idle) {
            timer.cancel()
            connection.close("done")
            return
        }
        timer.invokeOnCompletion {
            val old = change { current ->
                if (current.idle[key] !== entry) current
                else current.copy(idle = current.idle - key)
            }
            if (old.idle[key] === entry) connection.close("idle_timeout")
        }
        timer.start()
    }

    private companion object {
        const val MAX_AGE_MS = 45 * 60_000L
        const val IDLE_MS = 5 * 60_000L
        val initialStats = buildJsonObject {
            for (name in listOf(
                "requests", "connectionsCreated", "connectionsReused", "cachedContextRequests", "storeTrueRequests",
                "fullContextRequests", "deltaRequests", "lastInputItems", "websocketFailures", "sseFallbacks",
            )) put(name, 0)
        }
        fun MutableMap<String, JsonElement>.increment(key: String) {
            put(key, JsonPrimitive(getValue(key).jsonPrimitive.int + 1))
        }
    }
}
