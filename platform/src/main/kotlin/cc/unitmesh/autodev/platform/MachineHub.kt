package cc.unitmesh.autodev.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

data class MachineJob(
    val id: String,
    val machineId: String,
    val kind: String,
    val payload: JsonObject,
    val result: CompletableDeferred<JsonObject> = CompletableDeferred(),
)

/**
 * In-memory job queue for outbound daemons. Offline machines fail instead of switching targets.
 * Heartbeats are health evidence only. They never grant session scheduling or lease ownership.
 */
class MachineHub {
    private val online = ConcurrentHashMap<String, Long>()
    private val pending = ConcurrentHashMap<String, ArrayDeque<MachineJob>>()
    private val jobs = ConcurrentHashMap<String, MachineJob>()

    fun heartbeat(machineId: String, now: Long = System.currentTimeMillis()) {
        online[machineId] = now
    }

    fun markOffline(machineId: String) {
        online.remove(machineId)
    }

    fun isOnline(machineId: String, now: Long = System.currentTimeMillis(), ttlMillis: Long = 30_000): Boolean {
        val last = online[machineId] ?: return false
        return now - last <= ttlMillis
    }

    fun enqueue(machineId: String, kind: String, payload: JsonObject): MachineJob {
        check(isOnline(machineId)) { "Machine $machineId is offline" }
        val job = MachineJob(newId("job"), machineId, kind, payload)
        jobs[job.id] = job
        val queue = pending.computeIfAbsent(machineId) { ArrayDeque() }
        synchronized(queue) { queue.addLast(job) }
        return job
    }

    fun poll(machineId: String, now: Long = System.currentTimeMillis()): MachineJob? {
        heartbeat(machineId, now)
        val queue = pending[machineId] ?: return null
        synchronized(queue) { return queue.removeFirstOrNull() }
    }

    /** Take a queued process.cancel without dequeuing unrelated jobs. */
    fun pollCancel(machineId: String, now: Long = System.currentTimeMillis()): MachineJob? {
        heartbeat(machineId, now)
        val queue = pending[machineId] ?: return null
        synchronized(queue) {
            val index = queue.indexOfFirst { it.kind == "process.cancel" }
            if (index < 0) return null
            return queue.removeAt(index)
        }
    }

    fun drop(jobId: String) {
        val job = jobs.remove(jobId) ?: return
        pending[job.machineId]?.let { queue -> synchronized(queue) { queue.remove(job) } }
        job.result.complete(buildJsonObject { put("ok", false); put("error", "Machine call cancelled") })
    }

    fun complete(jobId: String, result: JsonObject, machineId: String? = null) {
        val job = jobs[jobId] ?: return
        if (machineId != null && job.machineId != machineId) throw PlatformException(404, "Job not found")
        jobs.remove(jobId)?.result?.complete(result)
    }

    suspend fun call(machineId: String, kind: String, payload: JsonObject, timeoutMillis: Long = 60_000): JsonObject {
        val job = enqueue(machineId, kind, payload)
        return try {
            withTimeout(timeoutMillis) { job.result.await() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            drop(job.id)
            throw cancelled
        } catch (failure: Exception) {
            drop(job.id)
            throw failure
        }
    }

    fun snapshot(machineId: String) = buildJsonObject {
        put("machine_id", machineId)
        put("connection_state", if (isOnline(machineId)) "online" else "offline")
    }
}
