package cc.unitmesh.autodev.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.coroutineContext

class Maintenance(
    private val service: PlatformService,
    private val runtime: PlatformRuntime,
    private val http: HttpFetch,
) {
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
}
