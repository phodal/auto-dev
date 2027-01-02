package cc.unitmesh.autodev.platform

import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
            } catch (_: Exception) {
                // Keep the maintenance loop alive when one tick fails.
            }
            delay(intervalMillis)
        }
    }

    suspend fun runOnce(now: Long = System.currentTimeMillis()) {
        enqueueWebhooks()
        runtime.expireOpenInteractions(now)
        runtime.deliverReadyInputs(now)
        runtime.publishCompletedAnswers()
        service.store.list("machine").forEach { machine ->
            if (machine.data.str("source_kind") == "byo" && !service.machines.isOnline(machine.id, now)) {
                service.machines.markOffline(machine.id)
                service.store.put("machine", machine.id, kotlinx.serialization.json.JsonObject(machine.data + ("connection_state" to JsonPrimitive("offline"))), machine.orgId)
            }
        }
        service.store.list("schedule").filter { it.data.str("state") == "scheduled" && (it.data.long("due_at") ?: Long.MAX_VALUE) <= now }
            .forEach { schedule ->
                val agent = service.store.get("agent", schedule.data.str("agent_id")!!) ?: return@forEach
                val principal = Principal("user", agent.data.str("principal")!!, agent.orgId, agent.data.str("principal"), "admin")
                runtime.submit(principal, agent.projectId!!, agent.id, newId("req"), schedule.data.str("message").orEmpty(), "queued")
                service.store.put("schedule", schedule.id, kotlinx.serialization.json.JsonObject(schedule.data + ("state" to JsonPrimitive("delivered"))), schedule.orgId, schedule.projectId)
            }
        service.store.list("cron").filter { it.data.bool("enabled") != false && (it.data.long("next_run_at") ?: Long.MAX_VALUE) <= now }
            .forEach { cron ->
                val projectId = cron.projectId!!
                try {
                    val principal = Principal("org", cron.orgId!!, cron.orgId, null, "admin")
                    val message = cron.data.str("message").orEmpty()
                    val agentId = cron.data.str("agent_id")
                    if (agentId != null) runtime.submit(principal, projectId, agentId, newId("req"), message, "queued")
                    else runtime.launch(principal, projectId, null, cron.data.str("profile_id"), message)
                    service.store.put("cron", cron.id, kotlinx.serialization.json.JsonObject(cron.data + ("next_run_at" to JsonPrimitive(nextCron(cron.data.str("cron")!!, cron.data.str("timezone") ?: "UTC", now)))), cron.orgId, projectId)
                } catch (_: Exception) {
                    service.store.put("cron", cron.id, kotlinx.serialization.json.JsonObject(cron.data + mapOf(
                        "enabled" to JsonPrimitive(false),
                        "last_error" to JsonPrimitive("Cron target is unavailable"),
                    )), cron.orgId, projectId)
                }
            }
        service.store.list("webhook").forEach { webhook ->
            val pending = service.store.list("webhook_delivery").filter { it.data.str("webhook_id") == webhook.id && it.data.str("state") != "delivered" }
            pending.forEach { delivery -> deliver(webhook, delivery) }
        }
        service.store.list("event_cursor").forEach { cursor ->
            val webhook = service.store.get("webhook", cursor.data.str("webhook_id")!!) ?: return@forEach
            val after = cursor.data.long("seq") ?: 0
            service.store.list("agent", projectId = webhook.projectId).forEach { agent ->
                service.store.events(agent.id, after).forEach { (seq, event) ->
                    val id = newId("dlv")
                    service.store.put("webhook_delivery", id, jsonOf("id" to id, "webhook_id" to webhook.id, "seq" to seq, "payload" to event.toString(), "state" to "pending", "attempts" to 0), webhook.orgId, webhook.projectId)
                    service.store.put("event_cursor", cursor.id, kotlinx.serialization.json.JsonObject(cursor.data + ("seq" to JsonPrimitive(seq))), cursor.orgId, cursor.projectId)
                }
            }
        }
    }

    fun enqueueWebhooks() {
        service.store.list("webhook").forEach { webhook ->
            if (service.store.list("event_cursor").none { it.data.str("webhook_id") == webhook.id }) {
                val id = newId("cur")
                service.store.put("event_cursor", id, jsonOf("id" to id, "webhook_id" to webhook.id, "seq" to 0), webhook.orgId, webhook.projectId)
            }
        }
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
        } catch (_: Exception) {
            "pending"
        }
        service.store.put("webhook_delivery", delivery.id, jsonOf(
            "id" to delivery.id, "webhook_id" to webhook.id, "payload" to body,
            "state" to if (attempts >= 8 && state != "delivered") "gave_up" else state, "attempts" to attempts,
        ), delivery.orgId, delivery.projectId)
    }
}
