package cc.unitmesh.autodev.platform

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.ktor.serialization.kotlinx.json.json
import cc.unitmesh.autodev.gateway.DEFAULT_SSE_QUEUE_CAPACITY
import cc.unitmesh.autodev.gateway.SseQueueOverflow
import cc.unitmesh.autodev.gateway.sendBoundedSink
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

fun Application.platformApi(
    service: PlatformService,
    runtime: PlatformRuntime,
    sseQueueCapacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
    sseKeepaliveMillis: Long = SSE_KEEPALIVE_MILLIS,
) {
    install(ContentNegotiation) { json(platformJson) }
    install(SSE)
    install(io.ktor.server.http.HttpRequestLifecycle) { cancelCallOnClose = true }
    intercept(ApplicationCallPipeline.Monitoring) {
        try {
            proceed()
        } catch (failure: PlatformException) {
            val body = jsonOf("error" to (failure.message ?: "error"))
            call.respond(
                HttpStatusCode.fromValue(failure.status),
                if (failure.details == null) body else JsonObject(body + failure.details),
            )
        } catch (failure: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, jsonOf("error" to (failure.message ?: "bad request")))
        }
    }
    routing {
        get("/healthz") { call.respondText("ok") }
        get("/readyz") { call.respondText("ready") }
        get("/metrics") {
            val agents = service.store.list("agent").size
            call.respondText("autodev_agents $agents\nautodev_machines ${service.store.list("machine").size}\n")
        }
        get("/api/openapi.json") { call.respondText(openApi(), ContentType.Application.Json) }
        get("/") { call.respondText(consoleHtml(), ContentType.Text.Html) }
        get("/console") { call.respondText(consoleHtml(), ContentType.Text.Html) }

        post("/api/v1/bootstrap") {
            val body = call.receive<JsonObject>()
            call.respond(service.bootstrap(body.str("email")!!, body.str("password")!!, body.str("org_name") ?: "default"))
        }
        post("/api/v1/login") {
            val body = call.receive<JsonObject>()
            call.respond(service.login(body.str("email")!!, body.str("password")!!, body.str("org_id")))
        }
        get("/api/v1/me") { call.respond(service.me(service.authenticate(call.request.header(HttpHeaders.Authorization)))) }
        post("/api/v1/me/api-keys") {
            val principal = service.authenticate(call.request.header(HttpHeaders.Authorization))
            val body = call.receive<JsonObject>()
            call.respond(service.issuePersonalKey(principal, body.str("name") ?: "personal", body.str("role"), parseProjectIds(body)))
        }
        get("/api/v1/provider-catalog") {
            call.respond(ProviderCatalog.json())
        }
        post("/api/v1/orgs/{org}/otel-exporters") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.requireOrgAdmin(principal)
            val body = call.receive<JsonObject>()
            val id = newId("otl")
            val data = jsonOf("id" to id, "endpoint" to body.str("endpoint"), "variant" to (body.str("variant") ?: "otel"))
            service.store.put("otel", id, data, principal.orgId)
            call.respond(data)
        }

        post("/api/v1/orgs") {
            val principal = service.authenticate(call.request.header(HttpHeaders.Authorization))
            call.respond(service.createOrg(principal, call.receive<JsonObject>().str("name")!!))
        }
        post("/api/v1/orgs/{org}/projects") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createProject(principal, body.str("name")!!, body.str("source_repo")))
        }
        post("/api/v1/orgs/{org}/projects/{project}/repo") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val updated = service.setProjectRepo(principal, call.parameters["project"]!!, call.receive<JsonObject>().str("source_repo")!!)
            runtime.invalidateWorktrees(call.parameters["project"]!!)
            call.respond(updated)
        }
        get("/api/v1/orgs/{org}/projects") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.requireRead(principal)
            call.respond(JsonArray(service.store.list("project", principal.orgId).map { it.data }.filter { project ->
                principal.allowsProject(project.str("id").orEmpty())
            }))
        }
        post("/api/v1/orgs/{org}/invitations") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.invite(principal, body.str("email")!!, body.str("role") ?: "member"))
        }
        post("/api/v1/invitations/{id}/accept") {
            val principal = service.authenticate(call.request.header(HttpHeaders.Authorization))
            call.respond(service.acceptInvite(principal, call.parameters["id"]!!))
        }
        post("/api/v1/invitations/{id}/redeem") {
            val body = call.receive<JsonObject>()
            call.respond(service.redeemInvite(call.parameters["id"]!!, body.str("password")!!))
        }
        post("/api/v1/orgs/{org}/api-keys") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.issueOrgKey(principal, body.str("name") ?: "service", body.str("role"), parseProjectIds(body)))
        }
        get("/api/v1/orgs/{org}/secrets") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(JsonArray(service.listSecrets(principal)))
        }
        post("/api/v1/orgs/{org}/secrets") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(
                service.createSecret(
                    principal, body.str("name")!!, body.str("value")!!, body.str("kind") ?: "generic",
                    parseAllowedHosts(body),
                ),
            )
        }
        post("/api/v1/orgs/{org}/secrets/{id}") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.updateSecret(principal, call.parameters["id"]!!, parseAllowedHosts(body)))
        }
        post("/api/v1/orgs/{org}/secrets/{id}/rotate") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(service.rotateSecret(principal, call.parameters["id"]!!, call.receive<JsonObject>().str("value")!!))
        }
        post("/api/v1/orgs/{org}/model-providers") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createProvider(principal, body.str("name")!!, body.str("api"), body.str("base_url"), body.str("secret_id")))
        }
        post("/api/v1/orgs/{org}/model-providers/{id}/models") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(service.createModel(principal, call.parameters["id"]!!, call.receive<JsonObject>().str("name")!!))
        }
        post("/api/v1/orgs/{org}/machines") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(service.createMachine(principal, call.receive<JsonObject>().str("name")!!))
        }
        post("/api/v1/orgs/{org}/machines/{id}/disable") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(service.disableMachine(principal, call.parameters["id"]!!))
        }
        get("/api/v1/orgs/{org}/machines") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(JsonArray(service.store.list("machine", principal.orgId).map { machine ->
                JsonObject(machine.data.filterKeys { it != "token_hash" } + mapOf(
                    "connection_state" to JsonPrimitive(if (machineListedOnline(service, machine)) "online" else "offline"),
                    "capabilities" to capabilitiesOf(machine).toJson(),
                    "heartbeat_role" to JsonPrimitive("health_evidence"),
                ))
            }))
        }
        post("/api/v1/orgs/{org}/machine-pools") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createPool(principal, body.str("name")!!, body.str("provider") ?: "local", body.str("workspace_root"), body.str("image"), body.str("network")))
        }
        post("/api/v1/orgs/{org}/projects/{project}/grants") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.grant(principal, body.str("kind")!!, body.str("resource_id")!!, call.parameters["project"]!!))
        }
        post("/api/v1/orgs/{org}/skills") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createSkill(principal, body.str("name")!!, body.str("description") ?: "", body.str("body") ?: "", body.str("project_id")))
        }
        post("/api/v1/orgs/{org}/budgets") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createBudget(principal, body.str("scope") ?: "org", body.str("scope_id") ?: principal.orgId!!, body.str("interval") ?: "month", body.str("amount_usd")!!))
        }

        post("/api/v1/orgs/{org}/projects/{project}/agent-configs") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createConfig(principal, call.parameters["project"]!!, body.str("source")!!, body.str("source_format") ?: "json"))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agent-profiles") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createProfile(principal, call.parameters["project"]!!, body.str("name")!!, body.str("config_id")!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agent-profiles/{profile}/config") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(service.advanceProfile(principal, call.parameters["profile"]!!, call.receive<JsonObject>().str("config_id")!!, call.parameters["project"]!!))
        }
        get("/api/v1/orgs/{org}/members") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(JsonArray(service.store.list("member", principal.orgId).map { it.data }))
        }
        get("/api/v1/orgs/{org}/usage") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(JsonArray(service.store.list("usage", principal.orgId).map { it.data }.filter { usage ->
                val projectId = usage.str("project_id")
                projectId == null || principal.allowsProject(projectId)
            }))
        }
        get("/api/v1/orgs/{org}/skills/{id}/revisions") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.owned(principal, "skill", call.parameters["id"]!!)
            call.respond(JsonArray(service.store.list("skill_revision", principal.orgId).filter { it.data.str("id") == call.parameters["id"] }.map { it.data }))
        }
        post("/api/v1/orgs/{org}/skills/{id}") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.updateSkill(principal, call.parameters["id"]!!, body.str("description"), body.str("body")))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.launch(principal, call.parameters["project"]!!, body.str("config"), body.str("profile"), body.str("message").orEmpty(), body.obj("actor")))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(JsonArray(service.store.list("agent", projectId = call.parameters["project"]).map { it.data }))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.submit(principal, call.parameters["project"]!!, call.parameters["agent"]!!, body.str("request_id") ?: newId("req"), body.str("text") ?: "", body.str("delivery_mode") ?: "queued", body.obj("actor"), body.arr("attachments").map { it.jsonObject }, body.long("deliver_at"), body.obj("required_capabilities")))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/backlog") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(JsonArray(service.store.list("input", projectId = call.parameters["project"]).filter { it.data.str("agent_id") == call.parameters["agent"] && it.data.str("state") == "queued" }.map { it.data }))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/cancel") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(runtime.cancelInput(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["input"]!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/promote_to_steering") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(runtime.promoteInput(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["input"]!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs/{input}/demote_to_queued") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(runtime.demoteInput(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["input"]!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/steer") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.submit(principal, call.parameters["project"]!!, call.parameters["agent"]!!, body.str("request_id") ?: newId("req"), body.str("text")!!, "steer", body.obj("actor")))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/capabilities") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(runtime.environmentCapabilities(principal, call.parameters["project"]!!, call.parameters["agent"]!!))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(runtime.runFacts(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["request"]!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/reconcile") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.reconcileUnknown(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["request"]!!, body.str("outcome") ?: "failed", body.str("note").orEmpty()))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/artifacts") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            val bytes = java.util.Base64.getDecoder().decode(body.str("content_base64") ?: "")
            call.respond(runtime.deliverRunArtifact(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["request"]!!, body.str("name") ?: "artifact", bytes))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/verify") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.verifyRun(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["request"]!!, body))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/config") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(runtime.changeConfig(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.receive<JsonObject>().str("config_id")!!))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(JsonArray(runtime.listInvocations(principal, call.parameters["project"]!!, agentId = call.parameters["agent"]!!).map { it.viewJson() }))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/invocations/{invocation}") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            runtime.requireAgent(principal, call.parameters["project"]!!, call.parameters["agent"]!!)
            call.respond(runtime.getInvocation(principal, call.parameters["project"]!!, call.parameters["invocation"]!!).viewJson())
        }
        get("/api/v1/orgs/{org}/projects/{project}/sessions/{session}/invocations") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(JsonArray(runtime.listInvocations(principal, call.parameters["project"]!!, sessionId = call.parameters["session"]!!).map { it.viewJson() }))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(runtime.workspaceStatus(principal, call.parameters["project"]!!, call.parameters["agent"]!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/enter") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.enterWorkspace(principal, call.parameters["project"]!!, call.parameters["agent"]!!, body.bool("acknowledge_dirty") == true))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/destroy") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = runCatching { call.receive<JsonObject>() }.getOrNull()
            call.respond(runtime.destroyWorkspace(principal, call.parameters["project"]!!, call.parameters["agent"]!!, body?.bool("force") == true))

        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            runtime.requireAgent(principal, call.parameters["project"]!!, call.parameters["agent"]!!)
            val after = call.request.queryParameters["after_offset"]?.toLongOrNull()
                ?: call.request.queryParameters["after_sequence"]?.toLongOrNull()
                ?: 0
            call.respond(JsonArray(service.store.events(call.parameters["agent"]!!, after).map { (seq, event) ->
                JsonObject(event + ("sequence" to JsonPrimitive(seq)))
            }))
        }
        sse("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events/stream") {
            val principal = service.authenticate(call.request.header(HttpHeaders.Authorization) ?: call.request.queryParameters["access_token"]?.let { "Bearer $it" })
            if (principal.orgId != call.parameters["org"]) throw PlatformException(404, "Organization not found")
            runtime.requireAgent(principal, call.parameters["project"]!!, call.parameters["agent"]!!)
            val last = call.request.header("Last-Event-ID") ?: call.request.header(HttpHeaders.LastEventID)
            var after = last?.toLongOrNull()
                ?: call.request.queryParameters["after_offset"]?.toLongOrNull()
                ?: call.request.queryParameters["after_sequence"]?.toLongOrNull()
                ?: 0
            sendBoundedSink(sseQueueCapacity) { sink ->
                var catchingUp = true
                var lastKeepalive = System.currentTimeMillis()
                while (true) {
                    val page = service.store.events(call.parameters["agent"]!!, after)
                    page.forEach { (seq, event) ->
                        val payload = JsonObject(event + ("sequence" to JsonPrimitive(seq)))
                        val frame = ServerSentEvent(data = payload.toString(), id = seq.toString())
                        if (catchingUp) {
                            sink.send(frame)
                        } else if (!sink.offer(frame)) {
                            throw SseQueueOverflow()
                        }
                        after = seq
                    }
                    if (page.isEmpty()) {
                        catchingUp = false
                        val now = System.currentTimeMillis()
                        if (now - lastKeepalive >= sseKeepaliveMillis) {
                            if (!sink.offer(ServerSentEvent(comments = "keepalive"))) throw SseQueueOverflow()
                            lastKeepalive = now
                        }
                    }
                    kotlin.coroutines.coroutineContext.ensureActive()
                    kotlinx.coroutines.delay(50)
                }
            }
            call.coroutineContext[Job]?.cancel()
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/turns/{turn}/trace") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            runtime.requireAgent(principal, call.parameters["project"]!!, call.parameters["agent"]!!)
            call.respond(JsonArray(runtime.trace(call.parameters["agent"]!!)))
        }
        post("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/attachments") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.requireOperate(principal)
            val agent = runtime.requireAgent(principal, call.parameters["project"]!!, call.parameters["agent"]!!)
            val body = call.receive<JsonObject>()
            val bytes = java.util.Base64.getDecoder().decode(body.str("content_base64")!!)
            val id = runtime.putArtifact(agent, body.str("name") ?: "attachment", bytes, body.str("content_type") ?: "application/octet-stream")
            call.respond(jsonOf("artifact_id" to id))
        }
        get("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/artifacts/{artifact}") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            runtime.requireArtifact(principal, call.parameters["project"]!!, call.parameters["agent"]!!, call.parameters["artifact"]!!)
            val blob = service.store.getBlob("artifact", call.parameters["artifact"]!!) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respondBytes(blob.second, ContentType.parse(blob.first))
        }
        get("/api/v1/orgs/{org}/projects/{project}/interactions") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(JsonArray(service.store.list("interaction", projectId = call.parameters["project"]).map { it.data }))
        }
        post("/api/v1/orgs/{org}/projects/{project}/interactions/{id}/resolve") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.resolveInteraction(principal, call.parameters["project"]!!, call.parameters["id"]!!, body.bool("approved"), body.str("answer")))
        }
        get("/api/v1/orgs/{org}/projects/{project}/tool-calls") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            service.project(principal, call.parameters["project"]!!)
            call.respond(JsonArray(service.store.list("tool_call", projectId = call.parameters["project"]).filter { it.data.str("state") == "ready" }.map { it.data }))
        }
        post("/api/v1/orgs/{org}/projects/{project}/tool-calls/{id}/result") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(runtime.completeCustomTool(principal, call.parameters["project"]!!, call.parameters["id"]!!, body.str("result") ?: body.toString()))
        }
        post("/api/v1/orgs/{org}/projects/{project}/memory-stores") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            call.respond(service.createMemoryStore(principal, call.parameters["project"]!!, call.receive<JsonObject>().str("name")!!))
        }
        post("/api/v1/orgs/{org}/projects/{project}/webhooks") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            val eventTypes = body.arr("event_types").map { element ->
                val value = element as? JsonPrimitive ?: throw PlatformException(400, "event_types must be strings")
                require(value.isString) { "event_types must be strings" }
                value.content
            }
            call.respond(service.createWebhook(principal, call.parameters["project"]!!, body.str("url")!!, body.str("secret"), eventTypes))
        }
        post("/api/v1/orgs/{org}/projects/{project}/cron-triggers") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createCron(principal, call.parameters["project"]!!, body.str("cron")!!, body.str("timezone") ?: "UTC", body.str("profile_id"), body.str("agent_id"), body.str("message") ?: ""))
        }
        post("/api/v1/orgs/{org}/projects/{project}/integrations") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createIntegration(principal, call.parameters["project"]!!, body.str("name")!!, body.str("kind")!!, body.obj("settings") ?: JsonObject(emptyMap())))
        }
        post("/api/v1/orgs/{org}/projects/{project}/integrations/{id}/events") {
            val integration = service.store.get("integration", call.parameters["id"]!!) ?: throw PlatformException(404, "Integration not found")
            val raw = call.receiveText()
            val secret = integration.data.obj("settings")?.str("signing_secret")
            if (secret.isNullOrBlank()) throw PlatformException(401, "Integration signing_secret is required")
            val body = platformJson.parseToJsonElement(raw).jsonObject
            val kind = integration.data.str("kind").orEmpty()
            if (kind in setOf("slack_thread", "slack")) {
                val ok = Integrations.verifySlack(secret, call.request.header("X-Slack-Request-Timestamp"), call.request.header("X-Slack-Signature"), raw)
                if (!ok) throw PlatformException(401, "Invalid Slack signature")
            } else if (kind in setOf("discord_thread", "discord")) {
                val ok = Integrations.verifyDiscord(
                    secret,
                    call.request.header("X-Signature-Ed25519"),
                    call.request.header("X-Signature-Timestamp"),
                    raw,
                )
                if (!ok) throw PlatformException(401, "Invalid Discord signature")
            } else {
                val signature = call.request.header("X-Hub-Signature-256")
                val expected = "sha256=" + hmacSha256Hex(secret, raw)
                if (signature != expected && signature != hmacSha256Hex(secret, raw)) throw PlatformException(401, "Invalid integration signature")
            }
            if (body.str("type") == "url_verification") {
                call.respond(jsonOf("challenge" to (body.str("challenge") ?: "")))
                return@post
            }
            val parsed = Integrations.parse(integration.data.str("kind") ?: "custom", body)
            val principal = Principal("org", integration.orgId!!, integration.orgId, null, "admin")
            val launched = runtime.launch(principal, integration.projectId!!, body.str("config"), body.str("profile") ?: integration.data.obj("settings")?.str("profile_id"), parsed.text, parsed.actor)
            call.respond(launched)
        }
        post("/api/v1/orgs/{org}/projects/{project}/actors") {
            val principal = org(service, call.request.header(HttpHeaders.Authorization), call.parameters["org"]!!)
            val body = call.receive<JsonObject>()
            call.respond(service.createActor(principal, call.parameters["project"]!!, body.str("provider")!!, body.str("provider_tenant_id") ?: "", body.str("provider_user_id")!!, body.str("display_name") ?: ""))
        }

        post("/daemon/v1/connect") {
            val machine = service.authenticateMachine(call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ").orEmpty())
            service.machines.heartbeat(machine.id)
            call.respond(jsonOf("machine_id" to machine.id, "poll_seconds" to 1))
        }
        post("/daemon/v1/poll") {
            val machine = service.authenticateMachine(call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ").orEmpty())
            val job = service.machines.poll(machine.id)
            if (job == null) call.respond(HttpStatusCode.NoContent) else call.respond(jsonOf("id" to job.id, "kind" to job.kind, "payload" to job.payload))
        }
        post("/daemon/v1/cancel") {
            val machine = service.authenticateMachine(
                call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ").orEmpty(),
                touch = false,
            )
            val job = service.machines.pollCancel(machine.id)
            if (job == null) call.respond(HttpStatusCode.NoContent) else call.respond(jsonOf("id" to job.id, "kind" to job.kind, "payload" to job.payload))
        }
        post("/daemon/v1/jobs/{id}/result") {
            val machine = service.authenticateMachine(call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ").orEmpty())
            service.machines.complete(call.parameters["id"]!!, call.receive(), machine.id)
            call.respond(HttpStatusCode.NoContent)
        }

        post("/mcp") {
            val principal = service.authenticate(call.request.header(HttpHeaders.Authorization))
            val body = call.receive<JsonObject>()
            val method = body.str("method")
            val id = body["id"] ?: JsonPrimitive(1)
            val result = when (method) {
                "initialize" -> jsonOf(
                    "protocolVersion" to "2025-11-25",
                    "capabilities" to jsonOf("tools" to jsonOf("listChanged" to false)),
                    "serverInfo" to jsonOf("name" to "autodev4", "version" to "4.0.0"),
                )
                "tools/list" -> jsonOf("tools" to listOf(
                    jsonOf(
                        "name" to "launch_agent",
                        "description" to "Launch an agent",
                        "inputSchema" to jsonOf("type" to "object", "properties" to jsonOf(
                            "project_id" to jsonOf("type" to "string"),
                            "config" to jsonOf("type" to "string"),
                            "profile" to jsonOf("type" to "string"),
                            "message" to jsonOf("type" to "string"),
                        )),
                    ),
                    jsonOf(
                        "name" to "list_agents",
                        "description" to "List agents",
                        "inputSchema" to jsonOf("type" to "object", "properties" to jsonOf("project_id" to jsonOf("type" to "string"))),
                    ),
                    jsonOf(
                        "name" to "resolve_interaction",
                        "description" to "Resolve an approval or question",
                        "inputSchema" to jsonOf("type" to "object", "properties" to jsonOf(
                            "project_id" to jsonOf("type" to "string"),
                            "interaction_id" to jsonOf("type" to "string"),
                            "approved" to jsonOf("type" to "boolean"),
                            "answer" to jsonOf("type" to "string"),
                        ), "required" to listOf("interaction_id")),
                    ),
                ))
                "tools/call" -> {
                    val params = body.obj("params") ?: JsonObject(emptyMap())
                    val name = params.str("name")
                    val args = params.obj("arguments") ?: JsonObject(emptyMap())
                    val projectId = args.str("project_id") ?: service.store.list("project", principal.orgId).first().id
                    val payload = when (name) {
                        "launch_agent" -> runtime.launch(principal, projectId, args.str("config"), args.str("profile"), args.str("message").orEmpty())
                        "list_agents" -> {
                            service.project(principal, projectId)
                            jsonOf("agents" to service.store.list("agent", projectId = projectId).map { it.data })
                        }
                        "resolve_interaction" -> runtime.resolveInteraction(principal, projectId, args.str("interaction_id")!!, args.bool("approved"), args.str("answer"))
                        else -> jsonOf("error" to "unknown tool")
                    }
                    jsonOf(
                        "content" to listOf(jsonOf("type" to "text", "text" to payload.toString())),
                        "structuredContent" to payload,
                        "isError" to (payload.str("error") != null),
                    )
                }
                else -> jsonOf("ok" to true)
            }
            call.respond(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) })
        }
    }
}

private fun parseProjectIds(body: JsonObject): List<String> =
    body.arr("project_ids").mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }

private fun org(service: PlatformService, header: String?, orgId: String): Principal {
    val principal = service.authenticate(header)
    if (principal.orgId != orgId) throw PlatformException(404, "Organization not found")
    return principal
}

private fun machineListedOnline(service: PlatformService, machine: Record): Boolean {
    val kind = machine.data.str("source_kind")
    return kind == "local" || kind == "container" || service.machines.isOnline(machine.id)
}

private fun consoleHtml() = """
<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>AutoDev 平台</title>
<style>body{font-family:sans-serif;max-width:960px;margin:2rem auto} textarea,input{width:100%} pre{background:#f4f4f4;padding:1rem;white-space:pre-wrap}</style>
</head><body>
<h1>AutoDev 托管 Agent 平台</h1>
<p>登录后可以创建配置、启动 Agent、查看事件并处理审批。</p>
<label>邮箱 <input id="email" value="owner@example.com"></label>
<label>密码 <input id="password" type="password" value="password"></label>
<button onclick="login()">登录</button>
<button onclick="bootstrap()">首次初始化</button>
<pre id="status"></pre>
<h2>Agent 配置</h2>
<textarea id="config" rows="8">{
  "instruction": "You are a helpful assistant.",
  "model": {"provider_config": "local", "name": "faux-1"}
}</textarea>
<button onclick="launch()">启动 Agent</button>
<h2>事件</h2>
<pre id="events"></pre>
<h2>待处理交互</h2>
<pre id="interactions"></pre>
<button onclick="approve()">批准第一条</button>
<h2>工具调用</h2>
<pre id="tools"></pre>
<h2>机器</h2>
<button onclick="addMachine()">登记本机</button>
<pre id="machines"></pre>
<h2>密钥</h2>
<p>创建或编辑密钥时必须填写 <code>allowed_hosts</code>。未配置允许主机的密钥会失败关闭，出站代理不会注入该密钥。</p>
<input id="secretName" placeholder="名称">
<input id="secretValue" placeholder="值">
<input id="secretAllowedHosts" placeholder="allowed_hosts，逗号分隔，例如 api.example.com,127.0.0.1">
<button onclick="addSecret()">保存密钥</button>
<input id="secretId" placeholder="要编辑的密钥 ID">
<button onclick="editSecret()">更新密钥 allowed_hosts</button>
<pre id="secrets"></pre>
<script>
let token='', org='', project='', agent='', eventCursor=0;
async function api(path, body){
  const res = await fetch(path,{method: body?'POST':'GET', headers:{'content-type':'application/json', ...(token?{authorization:'Bearer '+token}:{})}, body: body?JSON.stringify(body):undefined});
  const text = await res.text();
  try { return JSON.parse(text) } catch { return text }
}
async function bootstrap(){
  const data = await api('/api/v1/bootstrap',{email:email.value,password:password.value,org_name:'default'});
  token=data.token; org=data.org_id; project=data.project_id; status.textContent=JSON.stringify(data,null,2);
}
async function login(){
  const data = await api('/api/v1/login',{email:email.value,password:password.value});
  token=data.token; org=data.org_id;
  const projects = await api('/api/v1/orgs/'+org+'/projects');
  project = projects[0].id; status.textContent=JSON.stringify({data,projects},null,2);
}
async function launch(){
  const cfg = await api('/api/v1/orgs/'+org+'/projects/'+project+'/agent-configs',{source:config.value,source_format:'json'});
  const launched = await api('/api/v1/orgs/'+org+'/projects/'+project+'/agents',{config:cfg.id,message:'你好'});
  agent=launched.id; await refresh();
}
async function refresh(){
  if(org){
    machines.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/machines'),null,2);
    secrets.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/secrets'),null,2);
  }
  if(!agent) return;
  const page = await api('/api/v1/orgs/'+org+'/projects/'+project+'/agents/'+agent+'/events?after_sequence='+eventCursor);
  if(Array.isArray(page) && page.length){ eventCursor = page[page.length-1].sequence || eventCursor; events.textContent += JSON.stringify(page,null,2); }
  interactions.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/projects/'+project+'/interactions'),null,2);
  tools.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/projects/'+project+'/tool-calls'),null,2);
}
async function addMachine(){
  status.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/machines',{name:'console-machine'}),null,2);
  await refresh();
}
function parseAllowedHosts(value){
  return value.split(',').map(item=>item.trim()).filter(Boolean);
}
async function addSecret(){
  status.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/secrets',{name:secretName.value,value:secretValue.value,allowed_hosts:parseAllowedHosts(secretAllowedHosts.value)}),null,2);
  await refresh();
}
async function editSecret(){
  status.textContent=JSON.stringify(await api('/api/v1/orgs/'+org+'/secrets/'+secretId.value,{allowed_hosts:parseAllowedHosts(secretAllowedHosts.value)}),null,2);
  await refresh();
}
async function approve(){
  const items = await api('/api/v1/orgs/'+org+'/projects/'+project+'/interactions');
  const open = items.find(item=>item.state==='open');
  if(open) await api('/api/v1/orgs/'+org+'/projects/'+project+'/interactions/'+open.id+'/resolve',{approved:true,answer:'approved'});
  await refresh();
}
setInterval(refresh, 2000);
</script>
</body></html>
""".trimIndent()

private fun openApi() = """
{"openapi":"3.0.3","info":{"title":"AutoDev Platform API","version":"4.0.0"},
"paths":{
"/api/v1/bootstrap":{"post":{"summary":"Bootstrap the first organization"}},
"/api/v1/login":{"post":{"summary":"Login"}},
"/api/v1/orgs/{org}/projects/{project}/agents":{"post":{"summary":"Launch an agent"}},
"/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs":{"post":{"summary":"Send input"}},
"/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}":{"get":{"summary":"Read run completion, artifact delivery and verification facts"}},
"/api/v1/orgs/{org}/projects/{project}/agents/{agent}/runs/{request}/reconcile":{"post":{"summary":"Audit an UNKNOWN or FAILED head and unblock the queue"}},
"/api/v1/orgs/{org}/projects/{project}/agents/{agent}/config":{"post":{"summary":"Change a running agent config"}},
"/api/v1/orgs/{org}/projects/{project}/interactions/{id}/resolve":{"post":{"summary":"Resolve an interaction"}},
"/api/v1/orgs/{org}/machines":{"post":{"summary":"Register a BYO machine"}},
"/api/v1/orgs/{org}/secrets":{"get":{"summary":"List secrets"},"post":{"summary":"Create a secret"}},
"/api/v1/orgs/{org}/secrets/{id}":{"post":{"summary":"Update secret allowed_hosts"}},
"/api/v1/orgs/{org}/projects/{project}/webhooks":{"post":{"summary":"Create an event webhook"}},
"/mcp":{"post":{"summary":"Platform MCP server"}},
"/daemon/v1/poll":{"post":{"summary":"Machine daemon poll"}}
}}
""".trimIndent()

private const val SSE_KEEPALIVE_MILLIS = 15_000L
