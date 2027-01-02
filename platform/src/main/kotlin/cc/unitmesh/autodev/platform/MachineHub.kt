package cc.unitmesh.autodev.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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
    val expiresAt: Long = Long.MAX_VALUE,
)

/**
 * Job queue for outbound daemons. Offline machines fail instead of switching targets.
 * Heartbeats are health evidence only. They never grant session scheduling or lease ownership.
 *
 * When a [PlatformStore] is attached, registration, heartbeat and replica leases persist.
 * An expired lease can be taken over; a fenced replica cannot overwrite the new owner.
 */
class MachineHub(
    private val store: PlatformStore? = null,
    val replicaId: String = "local",
    private val leaseTtlMillis: Long = 30_000,
    private val jobTtlMillis: Long = 60_000,
) {
    private val online = ConcurrentHashMap<String, Long>()
    private val pending = ConcurrentHashMap<String, ArrayDeque<MachineJob>>()
    private val jobs = ConcurrentHashMap<String, MachineJob>()

    fun heartbeat(machineId: String, now: Long = System.currentTimeMillis()) {
        online[machineId] = now
        persistHeartbeat(machineId, now)
    }

    fun markOffline(machineId: String) {
        online.remove(machineId)
        val current = leaseRecord(machineId) ?: return
        if (current.data.str("owner_replica_id") != replicaId) return
        casLease(current, JsonObject(current.data + mapOf(
            "connection_state" to kotlinx.serialization.json.JsonPrimitive("offline"),
            "lease_expires_at" to kotlinx.serialization.json.JsonPrimitive(0),
        )))
    }

    fun isOnline(machineId: String, now: Long = System.currentTimeMillis(), ttlMillis: Long = 30_000): Boolean {
        val lease = leaseRecord(machineId)
        if (lease?.data?.str("connection_state") == "offline") return false
        val persisted = lease?.data?.long("last_heartbeat_at")
        val last = persisted ?: online[machineId] ?: return false
        return now - last <= ttlMillis
    }

    fun enqueue(
        machineId: String,
        kind: String,
        payload: JsonObject,
        ttlMillis: Long = jobTtlMillis,
        now: Long = System.currentTimeMillis(),
    ): MachineJob {
        check(isOnline(machineId)) { "Machine $machineId is offline" }
        val job = MachineJob(newId("job"), machineId, kind, payload, expiresAt = now + ttlMillis.coerceAtLeast(1))
        jobs[job.id] = job
        persistJob(job, "queued")
        val queue = pending.computeIfAbsent(machineId) { ArrayDeque() }
        synchronized(queue) { queue.addLast(job) }
        return job
    }

    fun poll(machineId: String, now: Long = System.currentTimeMillis()): MachineJob? {
        heartbeat(machineId, now)
        if (!holdsLease(machineId, now)) return null
        if (store != null) return claimPersistedJob(machineId, cancelOnly = false, now = now)
        val queue = pending[machineId] ?: return null
        synchronized(queue) {
            while (true) {
                val job = queue.removeFirstOrNull() ?: return null
                if (job.expiresAt > now) return job
                expireLocal(job)
            }
        }
    }

    /** Take a queued process.cancel without dequeuing unrelated jobs. */
    fun pollCancel(machineId: String, now: Long = System.currentTimeMillis()): MachineJob? {
        heartbeat(machineId, now)
        if (!holdsLease(machineId, now)) return null
        if (store != null) return claimPersistedJob(machineId, cancelOnly = true, now = now)
        val queue = pending[machineId] ?: return null
        synchronized(queue) {
            val iterator = queue.listIterator()
            while (iterator.hasNext()) {
                val job = iterator.next()
                if (job.expiresAt <= now) {
                    iterator.remove()
                    expireLocal(job)
                    continue
                }
                if (job.kind == "process.cancel") {
                    iterator.remove()
                    return job
                }
            }
            return null
        }
    }

    fun drop(jobId: String) {
        val job = jobs.remove(jobId) ?: loadJob(jobId) ?: return
        pending[job.machineId]?.let { queue -> synchronized(queue) { queue.remove(job) } }
        persistJob(job, "cancelled")
        job.result.complete(buildJsonObject { put("ok", false); put("error", "Machine call cancelled") })
    }

    fun complete(jobId: String, result: JsonObject, machineId: String? = null) {
        val job = jobs[jobId] ?: loadJob(jobId) ?: return
        if (machineId != null && job.machineId != machineId) throw PlatformException(404, "Job not found")
        if (store != null && !holdsLease(job.machineId)) {
            throw PlatformException(409, "Machine lease was taken over by another replica")
        }
        jobs.remove(jobId)
        persistJobResult(job, result)
        job.result.complete(result)
    }

    suspend fun call(machineId: String, kind: String, payload: JsonObject, timeoutMillis: Long = 60_000): JsonObject {
        val job = enqueue(machineId, kind, payload, ttlMillis = timeoutMillis)
        return try {
            withTimeout(timeoutMillis) {
                if (store == null) job.result.await()
                else awaitPersisted(job)
            }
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
        leaseRecord(machineId)?.data?.let { lease ->
            lease.str("owner_replica_id")?.let { put("owner_replica_id", it) }
            lease.long("lease_expires_at")?.let { put("lease_expires_at", it) }
            lease.long("lease_generation")?.let { put("lease_generation", it) }
        }
    }

    fun holdsLease(machineId: String, now: Long = System.currentTimeMillis()): Boolean {
        if (store == null) return true
        val lease = leaseRecord(machineId) ?: return false
        val owner = lease.data.str("owner_replica_id")
        val expires = lease.data.long("lease_expires_at") ?: 0
        return owner == replicaId && expires > now
    }

    fun leaseView(machineId: String): JsonObject? = leaseRecord(machineId)?.data

    /** Test seam: attempt to write a lease as this replica without going through heartbeat. */
    internal fun forceLeaseWrite(machineId: String, generation: Long, expiresAt: Long, now: Long = System.currentTimeMillis()): Boolean {
        val current = leaseRecord(machineId)
        val next = jsonOf(
            "id" to machineId,
            "machine_id" to machineId,
            "owner_replica_id" to replicaId,
            "lease_generation" to generation,
            "lease_expires_at" to expiresAt,
            "last_heartbeat_at" to now,
            "connection_state" to "online",
        )
        return if (current == null) {
            store?.casPut("machine_lease", machineId, null, next) ?: true
        } else {
            store?.casPut("machine_lease", machineId, current.data.toString(), next) ?: true
        }
    }

    private suspend fun awaitPersisted(job: MachineJob): JsonObject {
        while (true) {
            if (job.result.isCompleted) return job.result.await()
            val stored = store?.get("machine_job", job.id)
            val state = stored?.data?.str("state")
            if (state == "completed") {
                return stored.data.obj("result") ?: buildJsonObject { put("ok", true) }
            }
            if (state == "cancelled") {
                return buildJsonObject { put("ok", false); put("error", "Machine call cancelled") }
            }
            if (state == "expired") {
                return buildJsonObject { put("ok", false); put("error", "Machine job expired") }
            }
            delay(20)
        }
    }

    private fun persistHeartbeat(machineId: String, now: Long) {
        val store = store ?: return
        repeat(8) {
            val current = leaseRecord(machineId)
            if (current == null) {
                val created = jsonOf(
                    "id" to machineId,
                    "machine_id" to machineId,
                    "owner_replica_id" to replicaId,
                    "lease_generation" to 1,
                    "lease_expires_at" to now + leaseTtlMillis,
                    "last_heartbeat_at" to now,
                    "connection_state" to "online",
                )
                if (store.casPut("machine_lease", machineId, null, created, now = now)) return
                return@repeat
            }
            val owner = current.data.str("owner_replica_id")
            val expires = current.data.long("lease_expires_at") ?: 0
            val generation = current.data.long("lease_generation") ?: 0
            val takeover = owner != replicaId && expires <= now
            val renew = owner == replicaId
            val next = if (!takeover && !renew) {
                // Another replica still holds a live lease. Heartbeat is health evidence only.
                JsonObject(current.data + mapOf(
                    "last_heartbeat_at" to kotlinx.serialization.json.JsonPrimitive(now),
                    "connection_state" to kotlinx.serialization.json.JsonPrimitive("online"),
                ))
            } else {
                val nextGeneration = if (takeover) generation + 1 else generation.coerceAtLeast(1)
                jsonOf(
                    "id" to machineId,
                    "machine_id" to machineId,
                    "owner_replica_id" to replicaId,
                    "lease_generation" to nextGeneration,
                    "lease_expires_at" to now + leaseTtlMillis,
                    "last_heartbeat_at" to now,
                    "connection_state" to "online",
                )
            }
            if (store.casPut("machine_lease", machineId, current.data.toString(), next, now = now)) return
        }
    }

    private fun casLease(current: Record, next: JsonObject): Boolean =
        store?.casPut("machine_lease", current.id, current.data.toString(), next, current.orgId, current.projectId) ?: true

    private fun leaseRecord(machineId: String): Record? = store?.get("machine_lease", machineId)

    private fun persistJob(job: MachineJob, state: String) {
        store?.put(
            "machine_job", job.id,
            jsonOf(
                "id" to job.id, "machine_id" to job.machineId, "kind" to job.kind,
                "payload" to job.payload, "state" to state, "expires_at" to job.expiresAt,
            ),
        )
    }

    private fun persistJobResult(job: MachineJob, result: JsonObject) {
        store?.put(
            "machine_job", job.id,
            jsonOf(
                "id" to job.id, "machine_id" to job.machineId, "kind" to job.kind,
                "payload" to job.payload, "state" to "completed", "result" to result,
                "expires_at" to job.expiresAt,
            ),
        )
    }

    private fun loadJob(jobId: String): MachineJob? {
        val record = store?.get("machine_job", jobId) ?: return null
        val payload = record.data.obj("payload") ?: return null
        return MachineJob(
            record.id,
            record.data.str("machine_id") ?: return null,
            record.data.str("kind") ?: return null,
            payload,
            expiresAt = record.data.long("expires_at") ?: 0L,
        )
    }

    private fun expireLocal(job: MachineJob) {
        jobs.remove(job.id)
        persistJob(job, "expired")
        job.result.complete(buildJsonObject { put("ok", false); put("error", "Machine job expired") })
    }

    private fun claimPersistedJob(machineId: String, cancelOnly: Boolean, now: Long): MachineJob? {
        val store = store ?: return null
        val queued = store.list("machine_job").filter {
            it.data.str("machine_id") == machineId && it.data.str("state") == "queued" &&
                (!cancelOnly || it.data.str("kind") == "process.cancel")
        }
        for (record in queued) {
            val expiresAt = record.data.long("expires_at")
            if (expiresAt == null || expiresAt <= now) {
                val expired = jsonOf(
                    "id" to record.id,
                    "machine_id" to machineId,
                    "kind" to record.data.str("kind"),
                    "payload" to record.data.obj("payload"),
                    "state" to "expired",
                    "expires_at" to (expiresAt ?: 0L),
                )
                store.casPut("machine_job", record.id, record.data.toString(), expired)
                jobs.remove(record.id)?.result?.complete(
                    buildJsonObject { put("ok", false); put("error", "Machine job expired") },
                )
                continue
            }
            val claimed = jsonOf(
                "id" to record.id,
                "machine_id" to machineId,
                "kind" to record.data.str("kind"),
                "payload" to record.data.obj("payload"),
                "state" to "claimed",
                "claimed_by" to replicaId,
                "expires_at" to expiresAt,
            )
            if (store.casPut("machine_job", record.id, record.data.toString(), claimed)) {
                val job = jobs[record.id] ?: loadJob(record.id) ?: continue
                jobs[job.id] = job
                pending[machineId]?.let { queue -> synchronized(queue) { queue.remove(job) } }
                return job
            }
        }
        return null
    }
}
