package cc.unitmesh.autodev.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlin.coroutines.coroutineContext

class Maintenance(
    private val service: PlatformService,
    private val runtime: PlatformRuntime,
    private val http: HttpFetch,
    private val retention: RetentionPolicy = RetentionPolicy(),
    private val cleanupIntervalMillis: Long = retention.cleanupIntervalMillis,
) {
    @Volatile private var lastCleanupAt: Long = 0
    suspend fun run(intervalMillis: Long = 1_000) {
        while (coroutineContext.isActive) {
            try {
                runOnce()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the maintenance loop alive when one tick fails.
            }
            delay(intervalMillis)
        }
    }

    suspend fun runOnce(now: Long = System.currentTimeMillis()) {
        enqueueWebhooks()
        runtime.expireOpenInteractions(now)
        try {
            runtime.publishCompletedAnswers()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep delivery and timeout enforcement running when one publication fails.
        }
        runtime.deliverReadyInputs(now)
        runtime.enforceSubagentTimeouts(now)
        try {
            runtime.publishCompletedAnswers()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A later tick can retry publication without skipping the rest of this pass.
        }
        service.store.list("machine").forEach { machine ->
            if (machine.data.str("source_kind") == "byo" && !service.machines.isOnline(machine.id, now)) {
                service.machines.markOffline(machine.id)
                service.store.update("machine", machine.id) { current ->
                    if (current.data.str("lifecycle_state") == "disabled") current.data
                    else kotlinx.serialization.json.JsonObject(current.data + ("connection_state" to JsonPrimitive("offline")))
                }
            }
        }
        service.store.list("schedule").filter { it.data.str("state") == "scheduled" && (it.data.long("due_at") ?: Long.MAX_VALUE) <= now }
            .forEach { schedule ->
                try {
                    val agent = service.store.get("agent", schedule.data.str("agent_id")!!)
                        ?: throw PlatformException(404, "Agent not found")
                    if (agent.data.str("state") == "stopped") throw PlatformException(409, "Agent is stopped")
                    val principal = Principal("user", agent.data.str("principal")!!, agent.orgId, agent.data.str("principal"), "admin")
                    runtime.submit(principal, agent.projectId!!, agent.id, newId("req"), schedule.data.str("message").orEmpty(), "queued")
                    service.store.put("schedule", schedule.id, kotlinx.serialization.json.JsonObject(schedule.data + ("state" to JsonPrimitive("delivered"))), schedule.orgId, schedule.projectId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val next = schedule.data + ("last_error" to JsonPrimitive(failure.message ?: "Scheduled message failed"))
                    val updated = if (permanentCronFailure(failure) || failure.message.orEmpty().contains("stopped")) {
                        next + ("state" to JsonPrimitive("failed"))
                    } else {
                        // Transient errors such as an offline machine stay scheduled for the next tick.
                        next
                    }
                    service.store.put("schedule", schedule.id, kotlinx.serialization.json.JsonObject(updated), schedule.orgId, schedule.projectId)
                }
            }
        service.store.list("cron").filter { it.data.bool("enabled") != false && (it.data.long("next_run_at") ?: Long.MAX_VALUE) <= now }
            .forEach { cron ->
                val projectId = cron.projectId!!
                try {
                    val principal = Principal("org", cron.orgId!!, cron.orgId, null, "admin")
                    val message = cron.data.str("message").orEmpty()
                    val agentId = cron.data.str("agent_id")?.takeIf { it.isNotBlank() }
                    if (agentId != null) runtime.submit(principal, projectId, agentId, newId("req"), message, "queued")
                    else runtime.launch(principal, projectId, null, cron.data.str("profile_id"), message)
                    service.store.put("cron", cron.id, kotlinx.serialization.json.JsonObject(cron.data + ("next_run_at" to JsonPrimitive(nextCron(cron.data.str("cron")!!, cron.data.str("timezone") ?: "UTC", now)))), cron.orgId, projectId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val next = cron.data + mapOf(
                        "last_error" to JsonPrimitive(failure.message ?: "Cron target is unavailable"),
                    )
                    val updated = if (permanentCronFailure(failure)) {
                        next + ("enabled" to JsonPrimitive(false))
                    } else {
                        // Keep the schedule alive and retry on the next occurrence.
                        next + ("next_run_at" to JsonPrimitive(nextCron(cron.data.str("cron")!!, cron.data.str("timezone") ?: "UTC", now)))
                    }
                    service.store.put("cron", cron.id, kotlinx.serialization.json.JsonObject(updated), cron.orgId, projectId)
                }
            }
        service.store.list("webhook").forEach { webhook ->
            val pending = service.store.list("webhook_delivery").filter {
                it.data.str("webhook_id") == webhook.id && it.data.str("state") == "pending"
            }
            pending.forEach { delivery -> deliver(webhook, delivery) }
        }
        if (now - lastCleanupAt >= cleanupIntervalMillis) {
            cleanupRetention(now)
            lastCleanupAt = now
        }
        service.store.list("webhook").forEach { webhook ->
            val types = webhookEventTypes(webhook)
            service.store.list("agent", projectId = webhook.projectId).forEach { agent ->
                val cursorId = webhookCursorId(webhook.id, agent.id)
                val cursor = service.store.get("event_cursor", cursorId)
                var after = cursor?.data?.long("seq") ?: 0
                while (true) {
                    val page = service.store.events(agent.id, after)
                    if (page.isEmpty()) break
                    page.forEach { (seq, event) ->
                        val kind = event.str("event_kind").orEmpty()
                        if (types.isEmpty() || kind in types) {
                            val id = newId("dlv")
                            service.store.put(
                                "webhook_delivery", id,
                                jsonOf("id" to id, "webhook_id" to webhook.id, "seq" to seq, "payload" to event.toString(), "state" to "pending", "attempts" to 0),
                                webhook.orgId, webhook.projectId,
                            )
                        }
                        after = seq
                        service.store.put(
                            "event_cursor", cursorId,
                            jsonOf("id" to cursorId, "webhook_id" to webhook.id, "agent_id" to agent.id, "seq" to seq),
                            webhook.orgId, webhook.projectId,
                        )
                    }
                    if (page.size < 100) break
                }
            }
        }
    }

    fun enqueueWebhooks() {
        service.store.list("webhook").forEach { webhook ->
            service.store.list("agent", projectId = webhook.projectId).forEach { agent ->
                val cursorId = webhookCursorId(webhook.id, agent.id)
                if (service.store.get("event_cursor", cursorId) == null) {
                    service.store.put(
                        "event_cursor", cursorId,
                        jsonOf("id" to cursorId, "webhook_id" to webhook.id, "agent_id" to agent.id, "seq" to 0),
                        webhook.orgId, webhook.projectId,
                    )
                }
            }
        }
    }

    private fun webhookCursorId(webhookId: String, agentId: String) = "$webhookId/$agentId"

    private fun webhookEventTypes(webhook: Record): Set<String> {
        val raw = webhook.data["event_types"] as? JsonArray ?: return emptySet()
        return raw.mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }.toSet()
    }

    private fun permanentCronFailure(failure: Exception): Boolean {
        val status = (failure as? PlatformException)?.status
        return status in setOf(400, 401, 403, 404)
    }

    private suspend fun deliver(webhook: Record, delivery: Record) {
        val url = webhook.data.str("url") ?: return
        val body = delivery.data.str("payload").orEmpty()
        val secret = webhook.data.str("secret")
        val headers = mutableMapOf("Webhook-Id" to delivery.id)
        if (!secret.isNullOrBlank()) headers["Webhook-Signature"] = hmacSha256Hex(secret, body)
        val attempts = (delivery.data.int("attempts") ?: 0) + 1
        val state = try {
            val (status, _) = http.postJson(url, body, headers, service.allowPrivateNetwork)
            if (status in 200..299) "delivered" else "pending"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "pending"
        }
        coroutineContext.ensureActive()
        service.store.put("webhook_delivery", delivery.id, jsonOf(
            "id" to delivery.id, "webhook_id" to webhook.id, "payload" to body,
            "state" to if (attempts >= 8 && state != "delivered") "gave_up" else state, "attempts" to attempts,
        ), delivery.orgId, delivery.projectId)
    }

    fun cleanupRetention(now: Long = System.currentTimeMillis(), dryRun: Boolean = retention.dryRun): JsonObject {
        if (!retention.enabled) {
            return jsonOf("enabled" to false, "dry_run" to dryRun, "deleted" to 0, "failed" to 0)
        }
        val auditId = newId("rtn")
        var deleted = 0
        var failed = 0
        val items = mutableListOf<JsonObject>()
        fun record(kind: String, id: String, action: String, error: String? = null) {
            items += jsonOf("kind" to kind, "id" to id, "action" to action, "error" to error)
        }
        if (retention.eventTtlMillis > 0) {
            service.store.eventsOlderThan(now - retention.eventTtlMillis).forEach { event ->
                if (!sessionFinished(event.agentId, event.projectId)) return@forEach
                try {
                    if (!dryRun) service.store.deleteEvent(event.seq)
                    deleted++
                    record("event", event.seq.toString(), if (dryRun) "would_delete" else "deleted")
                } catch (failure: Exception) {
                    failed++
                    record("event", event.seq.toString(), "failed", failure.message)
                }
            }
        }
        if (retention.logTtlMillis > 0) {
            val cutoff = now - retention.logTtlMillis
            service.store.list("webhook_delivery").filter {
                it.data.str("state") in setOf("delivered", "gave_up") && it.updatedAt < cutoff
            }.forEach { delivery ->
                try {
                    if (!dryRun) service.store.delete("webhook_delivery", delivery.id)
                    deleted++
                    record("webhook_delivery", delivery.id, if (dryRun) "would_delete" else "deleted")
                } catch (failure: Exception) {
                    failed++
                    record("webhook_delivery", delivery.id, "failed", failure.message)
                }
            }
            runtime.invocations.finishedBefore(cutoff).forEach { invocation ->
                try {
                    if (!dryRun) runtime.invocations.deleteFinished(invocation.invocationId)
                    deleted++
                    record("invocation", invocation.invocationId, if (dryRun) "would_delete" else "deleted")
                } catch (failure: Exception) {
                    failed++
                    record("invocation", invocation.invocationId, "failed", failure.message)
                }
            }
        }
        if (retention.artifactTtlMillis > 0) {
            val cutoff = now - retention.artifactTtlMillis
            service.store.list("artifact").filter { artifact ->
                artifact.updatedAt < cutoff && sessionFinished(artifact.data.str("agent_id"), artifact.projectId)
            }.forEach { artifact ->
                try {
                    if (!dryRun) service.store.delete("artifact", artifact.id)
                    deleted++
                    record("artifact", artifact.id, if (dryRun) "would_delete" else "deleted")
                } catch (failure: Exception) {
                    failed++
                    record("artifact", artifact.id, "failed", failure.message)
                }
            }
        }
        val audit = jsonOf(
            "id" to auditId,
            "dry_run" to dryRun,
            "deleted" to deleted,
            "failed" to failed,
            "checked_at" to now,
            "items" to buildJsonArray { items.forEach { add(it) } },
        )
        if (!dryRun) service.store.put("retention_audit", auditId, audit)
        return audit
    }

    private fun sessionFinished(agentId: String?, projectId: String?): Boolean {
        if (agentId == null) return true
        val agent = service.store.get("agent", agentId) ?: return true
        if (agent.data.str("state") == "stopped") return true
        if (agent.data.str("state") !in setOf("idle", null)) return false
        return service.store.listWhere("input", projectId = projectId ?: agent.projectId, equals = mapOf("agent_id" to agentId))
            .none { input ->
                input.data.str("state") in setOf("queued", "scheduled", "delivered") &&
                    input.data.str("run_status") !in setOf("COMPLETED", "FAILED", "CANCELLED", "DENIED", "TIMED_OUT")
            }
    }
}
