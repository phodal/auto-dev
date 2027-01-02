package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.catalog.calculateCost
import cc.unitmesh.autodev.ai.estimate.estimateMessageTokens
import cc.unitmesh.autodev.ai.estimate.estimateTextTokens
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.createFindTool
import cc.unitmesh.autodev.coding.tools.createGrepTool
import cc.unitmesh.autodev.coding.tools.createLsTool
import cc.unitmesh.autodev.coding.tools.createReadTool
import cc.unitmesh.autodev.coding.session.isValidSessionId
import cc.unitmesh.autodev.coding.tools.createWriteTool
import cc.unitmesh.autodev.durable.DEFAULT_LEASE_TTL_MILLIS
import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.WorkerInvocation
import cc.unitmesh.autodev.durable.summarizeInvocationText
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import cc.unitmesh.autodev.host.jvm.supervisor.HostCapabilities
import cc.unitmesh.autodev.host.jvm.supervisor.HostFactory
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSupervisor
import cc.unitmesh.autodev.host.jvm.GitWorktreeWorkspace
import cc.unitmesh.autodev.host.jvm.WorkspaceConflict
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import cc.unitmesh.autodev.storage.sqlite.SqliteInvocationStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

class PlatformRuntime(
    private val service: PlatformService,
    private val sessions: SqliteDurableStore,
    private val http: HttpFetch,
    private val streamOverride: ModelStream? = null,
    leaseTtlMillis: Long = DEFAULT_LEASE_TTL_MILLIS,
    private val maxAttempts: Int = 3,
    leaseHeartbeat: Boolean = true,
    private val maxSubagentConcurrency: Int = 4,
    private val subagentTimeoutMillis: Long = 300_000,
) : HostFactory, AutoCloseable {
    val supervisor = SessionSupervisor(sessions, this, leaseTtlMillis, leaseHeartbeat)
    internal val egress = EgressProxy(service, http)
    private val tools by lazy { PlatformTools(service, this, http) }
    private val processes = ProcessHub()
    private val traces = ConcurrentHashMap<String, MutableList<JsonObject>>()
    private val meteredUsage = ConcurrentHashMap<String, MutableList<JsonObject>>()
    private val meterQueues = ConcurrentHashMap<String, ArrayDeque<String>>()
    private val settlementLocks = Array(64) { Any() }
    private val meterAdmissionLocks = ConcurrentHashMap<String, Mutex>()
    /** Test seam: throw while publishing this request so maintenance isolation can be asserted. */
    internal var failPublicationFor: String? = null
    /** Test seam: fail durable submission before the request enters the inbox. */
    internal var failSubmitBeforeAdmission: Boolean = false
    /** Test seam: drop in-memory meter state to simulate a process restart. */
    internal fun resetMeteringForTest() {
        meterQueues.clear()
        meteredUsage.clear()
        meterAdmissionLocks.clear()
    }
    /** Test seam: persist the write, then drop the receipt so recovery must enter UNKNOWN. */
    internal var loseWriteReceipt: Boolean = false
    /** Test seam: crash a later write before any receipt is stored. */
    internal var crashBeforeWriteReceipt: Boolean = false
    internal var writeEntered: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    /** Test seam: fail artifact persistence without exposing a public API switch. */
    internal var persistArtifact: ((Record, String, ByteArray, String) -> String)? = null
    internal val invocations = SqliteInvocationStore.open(service.dataDir.resolve("invocations.db")).also {
        runBlocking { it.recoverInFlight(System.currentTimeMillis()) }
    }
    private val workspaces = ConcurrentHashMap<String, GitWorktreeWorkspace>()
    private val spawnLocks = ConcurrentHashMap<String, Mutex>()
    private val agentAdmissionLocks = ConcurrentHashMap<String, Mutex>()
    internal var containerRunner: () -> ContainerRunner = { CliContainerRunner() }
    private val containers = ContainerEnvRegistry { containerRunner() }
    /** Test seam: override the runtime schema advertised during resume checks. */
    internal var runtimeSchemaVersion: Int = RUNTIME_SCHEMA_VERSION
    /** Test seam: observe the child record after the first persist and before task enqueue. */
    internal var onChildRecordVisible: ((Record) -> Unit)? = null

    fun invalidateWorktrees(projectId: String) {
        workspaces.keys.filter { it == projectId || it.startsWith("$projectId:") }.forEach { workspaces.remove(it) }
    }

    suspend fun launch(
        principal: Principal,
        projectId: String,
        configId: String?,
        profileId: String?,
        message: String,
        actor: JsonObject? = null,
        integrationThread: JsonObject? = null,
        parentAgentId: String? = null,
        spawnDepth: Int = 0,
        spawnedAt: Long? = null,
        timeoutAt: Long? = null,
    ): JsonObject {
        service.requireOperate(principal)
        service.project(principal, projectId)
        val config = resolveConfig(projectId, configId, profileId)
        val compiled = compileAgentConfig(parseConfigSource(config.data.str("source")!!, config.data.str("source_format") ?: "json"))
        enforceBudget(principal.orgId!!, projectId)
        val agentId = newId("agt")
        enforceGrants(principal, projectId, compiled)
        val workspace = bindWorkspace(principal, projectId, agentId, compiled)
        val data = buildJsonObject {
            put("id", agentId)
            put("project_id", projectId)
            put("config_id", config.id)
            put("profile_id", profileId)
            put("principal", principal.userId ?: principal.id)
            put("state", "idle")
            put("workspace", workspace.toString())
            put("instruction", compiled.instruction)
            put("parent_agent_id", parentAgentId)
            put("spawn_depth", spawnDepth)
            spawnedAt?.let { put("spawned_at", it) }
            timeoutAt?.let { put("timeout_at", it) }
            actor?.let { put("actor", it) }
            integrationThread?.let { put("integration_thread", it) }
            snapshotOf(config.id, compiled, runtimeSchemaVersion).toJson().forEach { (key, value) -> put(key, value) }
        }
        val currentMachine = service.store.get("agent", agentId)?.data?.str("current_machine_id")
        service.store.put("agent", agentId, if (currentMachine == null) data else JsonObject(data + ("current_machine_id" to JsonPrimitive(currentMachine))), principal.orgId, projectId)
        service.store.get("agent", agentId)?.let { onChildRecordVisible?.invoke(it) }
        supervisor.provision(
            SessionSpec(
                agentId, principal.userId ?: principal.id, "machine", workspace.toString(), "1",
                compiled.provider, config.id, maxAttempts = maxAttempts,
            )
        )
        val envCaps = currentEnvironment(agentId)
        service.store.put(
            "agent", agentId,
            JsonObject(service.store.get("agent", agentId)!!.data + ("capabilities" to envCaps.toJson())),
            principal.orgId, projectId,
        )
        if (message.isNotBlank()) submit(principal, projectId, agentId, newId("req"), message, "queued")
        event(projectId, agentId, "agent_created", data)
        return service.store.get("agent", agentId)!!.data
    }

    suspend fun submit(
        principal: Principal,
        projectId: String,
        agentId: String,
        requestId: String,
        text: String,
        mode: String,
        actor: JsonObject? = null,
        attachments: List<JsonObject> = emptyList(),
        deliverAt: Long? = null,
        requiredCapabilities: JsonObject? = null,
    ): JsonObject {
        service.requireOperate(principal)
        val admitted = withAgentAdmissionLock(agentId) {
            val agent = agent(principal, projectId, agentId)
            rejectStopped(agent)
            val modeName = normalizeBusyMode(mode)
            requireCapabilities(agent, requiredCapabilities)
            requireRunCompatible(agent)
            enforceBudget(agent.orgId!!, projectId)
            if (requestId.isBlank() || requestId.length > 128 || !isValidSessionId(requestId)) {
                throw PlatformException(400, "request_id is invalid")
            }
            if (text.isBlank() && attachments.isEmpty()) throw PlatformException(400, "text is required")
            service.store.get("input", requestId)?.let { existing ->
                if (existing.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
                return@withAgentAdmissionLock SubmitAdmission(
                    agent = agent,
                    modeName = modeName,
                    scheduled = false,
                    state = existing.data.str("state") ?: "queued",
                    duplicate = jsonOf(
                        "request_id" to requestId,
                        "status" to (supervisor.status(agentId, agent.data.str("principal")!!, requestId)?.status
                            ?: existing.data.str("state")?.uppercase()),
                        "agent_id" to agentId,
                        "duplicate" to true,
                    ),
                )
            }
            val imageNotes = attachments.map { attachment ->
                val bytes = java.util.Base64.getDecoder().decode(attachment.str("content_base64") ?: "")
                val contentType = attachment.str("content_type") ?: "application/octet-stream"
                val id = putArtifact(agent, attachment.str("name") ?: "attachment", bytes, contentType)
                val inline = if (contentType.startsWith("image/") && bytes.size <= 32_768) {
                    " data:${contentType};base64,${attachment.str("content_base64")}"
                } else ""
                "[attachment $id ${attachment.str("name") ?: "file"} $contentType$inline]"
            }
            val spoken = (listOf(text) + imageNotes).filter { it.isNotBlank() }.joinToString("\n")
            val payload = if (actor == null) spoken else "[${actor.str("display_name") ?: actor.str("provider_user_id")}] $spoken"
            val scheduled = deliverAt != null && deliverAt > System.currentTimeMillis()
            val state = if (scheduled) "scheduled" else "queued"
            service.store.put("input", requestId, buildJsonObject {
                put("id", requestId)
                put("agent_id", agentId)
                put("text", payload)
                put("mode", modeName)
                put("state", state)
                put("principal", agent.data.str("principal"))
                put("run_completed", false)
                put("artifact_delivered", false)
                put("verification_passed", false)
                put("capabilities", currentEnvironment(agentId).toJson())
                if (deliverAt != null) put("deliver_at", deliverAt)
                requiredCapabilities?.let { put("required_capabilities", it) }
                actor?.let { put("actor", it) }
                currentSnapshot(agent).toJson().forEach { (key, value) -> put(key, value) }
            }, agent.orgId, projectId)
            event(projectId, agentId, "agent_input", jsonOf("request_id" to requestId, "text" to payload, "mode" to modeName, "actor" to actor, "state" to state))
            SubmitAdmission(agent, modeName, scheduled, state, duplicate = null)
        }
        admitted.duplicate?.let { return it }
        val agent = admitted.agent
        val modeName = admitted.modeName
        val scheduled = admitted.scheduled
        val state = admitted.state
        if (!scheduled && modeName == "cancel") {
            cancelBusyHead(principal, projectId, agent)
        }
        // next_turn is priority delivery for the following turn; it does not interrupt the current turn.
        if (!scheduled && (isNextTurnMode(modeName) || modeName == "cancel" || !busy(agent))) {
            return deliverInput(agent, requestId)
        }
        return jsonOf("request_id" to requestId, "status" to state.uppercase(), "agent_id" to agentId, "mode" to modeName)
    }

    suspend fun cancelInput(
        principal: Principal,
        projectId: String,
        agentId: String,
        requestId: String,
        cascade: Boolean = true,
    ): JsonObject {
        service.requireOperate(principal)
        agent(principal, projectId, agentId)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
        if (input.data.str("state") in setOf("queued", "scheduled")) {
            val data = JsonObject(input.data + ("state" to JsonPrimitive("canceled")))
            service.store.put("input", requestId, data, input.orgId, projectId)
            return jsonOf("id" to requestId, "state" to "canceled")
        }
        if (input.data.str("state") != "delivered") throw PlatformException(409, "Input cannot be canceled")
        val currentAgent = agent(principal, projectId, agentId)
        val executing = inputIsCurrentActiveTurn(currentAgent, input)
        val canceled = supervisor.cancel(agentId, currentAgent.data.str("principal")!!, requestId)
            ?: throw PlatformException(404, "Input not found")
        val terminal = canceled.status == "CANCELLED"
        val data = JsonObject(input.data + mapOf(
            "state" to JsonPrimitive(if (terminal) "canceled" else input.data.str("state") ?: "delivered"),
            "run_status" to JsonPrimitive(canceled.status),
            "cancel_requested" to JsonPrimitive(true),
        ))
        service.store.put("input", requestId, data, input.orgId, projectId)
        if (cascade && executing) cancelActiveSubagentInputs(currentAgent)
        if (terminal) {
            settleUsage(currentAgent, requestId, null)
            releaseMeteredUsage(agentId, requestId)
        }
        return jsonOf("id" to requestId, "state" to data.str("state"), "status" to canceled.status, "cancel_requested" to true)
    }

    suspend fun promoteInput(principal: Principal, projectId: String, agentId: String, requestId: String): JsonObject {
        service.requireOperate(principal)
        val agent = agent(principal, projectId, agentId)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
        if (input.data.str("state") != "queued") throw PlatformException(409, "Only queued inputs can be promoted")
        service.store.put("input", requestId, JsonObject(input.data + ("mode" to JsonPrimitive("next_turn"))), input.orgId, projectId)
        return deliverInput(agent, requestId)
    }

    suspend fun demoteInput(principal: Principal, projectId: String, agentId: String, requestId: String): JsonObject {
        service.requireOperate(principal)
        agent(principal, projectId, agentId)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
        if (input.data.str("state") != "queued") throw PlatformException(409, "Only queued inputs can be demoted")
        val data = JsonObject(input.data + ("mode" to JsonPrimitive("enqueue")))
        service.store.put("input", requestId, data, input.orgId, projectId)
        return jsonOf("id" to requestId, "mode" to "enqueue")
    }

    suspend fun drainOnce(): Int {
        refuseIncompatibleRuns()
        var handled = supervisor.drainOnce()
        publishCompletedAnswers()
        handled += deliverReadyInputs()
        enforceSubagentTimeouts()
        handled += supervisor.drainOnce()
        publishCompletedAnswers()
        return handled
    }

    suspend fun publishCompletedAnswers() {
        service.store.listWhere("input", states = setOf("delivered")).forEach { input ->
            try {
                publishCompletedAnswer(input)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                runtimeLog.warning("Failed to publish completed answer ${input.id}: ${failure.message}")
            }
        }
    }

    private suspend fun publishCompletedAnswer(input: Record) {
        if (failPublicationFor == input.id) error("publication failed for ${input.id}")
        if (input.data.bool("answer_published") == true && input.data.str("run_status") in terminalRunStatuses) return
        val agent = service.store.get("agent", input.data.str("agent_id") ?: return) ?: return
        val principal = agent.data.str("principal") ?: return
        val status = supervisor.status(agent.id, principal, input.id) ?: return
        if (status.status == "COMPLETED") {
            synchronized(settlementLock(input.id)) {
                mergeInput(input.id, mapOf("run_completed" to JsonPrimitive(true), "run_status" to JsonPrimitive(status.status)))
                if (answerAlreadyPublished(agent.id, input.id)) {
                    // Prior assistant_message is the only proof that a legacy input was already published.
                    mergeInput(
                        input.id,
                        mapOf(
                            "answer_published" to JsonPrimitive(true),
                            "usage_settled" to JsonPrimitive(true),
                        ),
                    )
                    releaseMeteredUsage(agent.id, input.id)
                    return
                }
                settleUsage(agent, input.id, status.answer)
                publishAssistantMessage(agent, input.id, status.answer)
            }
            return
        }
        if (status.status in setOf("UNKNOWN", "FAILED", "CANCELLED")) {
            val extra = if (status.status == "CANCELLED") mapOf("state" to JsonPrimitive("canceled")) else emptyMap()
            mergeInput(input.id, extra + ("run_status" to JsonPrimitive(status.status)))
            if (status.status != "UNKNOWN" || inputFinished(agent.id, input.id)) {
                settleUsage(agent, input.id, status.answer)
                releaseMeteredUsage(agent.id, input.id)
            }
        }
    }

    private fun publishAssistantMessage(agent: Record, requestId: String, answer: String?) {
        val latest = service.store.get("input", requestId) ?: return
        if (latest.data.bool("answer_published") == true) return
        if (!answer.isNullOrBlank() && !answerAlreadyPublished(agent.id, requestId)) {
            event(agent.projectId!!, agent.id, "assistant_message", jsonOf("request_id" to requestId, "text" to answer))
        }
        mergeInput(requestId, mapOf("answer_published" to JsonPrimitive(true)))
    }

    private fun answerAlreadyPublished(agentId: String, requestId: String): Boolean {
        var after = 0L
        while (true) {
            val page = service.store.events(agentId, after)
            if (page.isEmpty()) return false
            if (page.any { (_, event) ->
                    event.str("event_kind") == "assistant_message" && event.obj("data")?.str("request_id") == requestId
                }
            ) {
                return true
            }
            after = page.last().first
            if (page.size < 100) return false
        }
    }

    suspend fun deliverReadyInputs(now: Long = System.currentTimeMillis()): Int {
        var handled = 0
        service.store.listWhere("input", states = setOf("scheduled"))
            .filter { (it.data.long("deliver_at") ?: Long.MAX_VALUE) <= now }
            .forEach { input ->
                service.store.put("input", input.id, JsonObject(input.data + ("state" to JsonPrimitive("queued"))), input.orgId, input.projectId)
            }
        service.store.list("agent").forEach { agent ->
            val pending = service.store.listWhere("input", projectId = agent.projectId, equals = mapOf("agent_id" to agent.id), states = setOf("queued"))
                .sortedBy { it.updatedAt }
            val idle = !busy(agent)
            val next = pending.firstOrNull { isNextTurnMode(it.data.str("mode")) }
                ?: pending.firstOrNull { idle && it.data.str("mode") == "follow_up" }
                ?: pending.firstOrNull()?.takeIf { idle }
            if (next != null) {
                try {
                    if (next.data.str("mode") == "cancel") {
                        val principal = Principal("user", agent.data.str("principal")!!, agent.orgId, agent.data.str("principal"), "admin")
                        cancelBusyHead(principal, agent.projectId!!, agent)
                    }
                    deliverInput(agent, next.id)
                    handled++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is PlatformException && failure.status == 409 && isIncompatibleRun(failure) &&
                        service.store.get("input", next.id)?.data?.str("state") == "queued"
                    ) {
                        mergeInput(
                            next.id,
                            mapOf(
                                "state" to JsonPrimitive("failed"),
                                "run_status" to JsonPrimitive("FAILED"),
                                "compatibility_error" to JsonPrimitive(failure.message ?: "incompatible runtime"),
                                "error" to JsonPrimitive(failure.message ?: "Queued input is incompatible with the current runtime"),
                            ) + (failure.details ?: JsonObject(emptyMap())),
                        )
                        handled++
                    } else {
                        // Isolate one agent's delivery failure so later agents and maintenance steps still run.
                        runtimeLog.warning("Deferred delivery for ${agent.id}/${next.id}: ${egress.redact(agent, failure.message.orEmpty())}")
                    }
                }
            }
        }
        return handled
    }

    private suspend fun deliverInput(agent: Record, requestId: String): JsonObject {
        rejectStopped(agent)
        enforceBudget(agent.orgId!!, agent.projectId!!)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("state") == "canceled") throw PlatformException(409, "Input was canceled")
        requireCapabilities(agent, input.data.obj("required_capabilities"))
        requireRunCompatible(agent, input)
        val payload = input.data.str("text").orEmpty()
        if (!isValidSessionId(requestId)) throw PlatformException(400, "request_id is invalid")
        val view = meterAdmissionLocks.computeIfAbsent(agent.id) { Mutex() }.withLock {
            enqueueMeterRequest(agent.id, requestId)
            try {
                if (failSubmitBeforeAdmission) error("submit failed before admission")
                supervisor.submit(agent.id, agent.data.str("principal")!!, requestId, payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val admitted = sessions.inboxEntry(agent.id, requestId) != null
                if (!admitted) abandonUnadmittedRequest(agent.id, requestId)
                throw failure
            }
        } ?: run {
            val admitted = sessions.inboxEntry(agent.id, requestId) != null
            if (!admitted) abandonUnadmittedRequest(agent.id, requestId)
            throw PlatformException(404, "Agent session is not provisioned")
        }
        val estimate = estimateTurnCost(agent, requestId, payload, null, consumeMetered = false)
        service.store.put(
            "input", requestId,
            JsonObject(
                input.data + mapOf(
                    "state" to JsonPrimitive("delivered"),
                    "estimated_cost" to JsonPrimitive(estimate.amount.toString()),
                    "cost_source" to JsonPrimitive(estimate.source),
                ),
            ),
            agent.orgId, agent.projectId,
        )
        exportTrace(agent.id)
        recordUsage(agent.orgId!!, agent.projectId!!, agent.id, estimate.amount, estimate.source, requestId)
        return jsonOf("request_id" to view.requestId, "status" to view.status, "agent_id" to agent.id)
    }

    internal suspend fun busy(agent: Record): Boolean {
        val principal = agent.data.str("principal") ?: return false
        return service.store.listWhere(
            "input", projectId = agent.projectId, equals = mapOf("agent_id" to agent.id), states = setOf("delivered"),
        ).any { input ->
            val known = input.data.str("run_status")
            if (known == "COMPLETED" && input.data.bool("usage_settled") != true) return@any true
            if (known in terminalRunStatuses) return@any false
            val status = supervisor.status(agent.id, principal, input.id)?.status
            if (status == "COMPLETED" && input.data.bool("usage_settled") != true) return@any true
            if (status == null || status in terminalRunStatuses) return@any false
            if (status in setOf("UNKNOWN", "FAILED") && supervisor.audit(agent.id, principal, input.id) != null) return@any false
            true
        }
    }

    suspend fun changeConfig(principal: Principal, projectId: String, agentId: String, configId: String): JsonObject {
        service.requireOperate(principal)
        return withAgentAdmissionLock(agentId) {
            val agent = agent(principal, projectId, agentId)
            service.ownedProject(projectId, "config", configId)
            val config = service.store.get("config", configId) ?: throw PlatformException(404, "Config not found")
            val compiled = compileAgentConfig(parseConfigSource(config.data.str("source")!!, config.data.str("source_format") ?: "json"))
            enforceGrants(principal, projectId, compiled)
            val snapshot = snapshotOf(configId, compiled, runtimeSchemaVersion)
            rejectIncompatibleConfigChange(agent, snapshot)
            val data = JsonObject(agent.data + mapOf(
                "config_id" to JsonPrimitive(configId),
                "instruction" to JsonPrimitive(compiled.instruction),
            ) + snapshot.toJson())
            service.store.put("agent", agentId, data, agent.orgId, projectId)
            event(projectId, agentId, "config_change", jsonOf("config_id" to configId, "instruction" to compiled.instruction, "model" to compiled.model))
            data
        }
    }

    override suspend fun resolve(spec: SessionSpec): HostCapabilities {
        val agent = service.store.get("agent", spec.sessionId) ?: error("Unknown agent ${spec.sessionId}")
        val config = service.store.get("config", agent.data.str("config_id")!!) ?: error("Missing agent config")
        val compiled = compileAgentConfig(parseConfigSource(config.data.str("source")!!, config.data.str("source_format") ?: "json"))
        requireRunCompatible(agent)
        val env = RecordingExecutionEnv(environment(spec, agent, compiled), invocations, spec.sessionId, agent.id)
        val registrations = mutableListOf<Registration>()
        if (toolEnabled(compiled, "read", default = true)) registrations += Registration(createReadTool(env.files), Effect.READ, "1")
        if (toolEnabled(compiled, "ls", default = true)) registrations += Registration(createLsTool(env.search), Effect.READ, "1")
        if (toolEnabled(compiled, "find", default = true)) registrations += Registration(createFindTool(env.search), Effect.READ, "1")
        if (toolEnabled(compiled, "grep", default = true)) registrations += Registration(createGrepTool(env.search), Effect.READ, "1")
        if (compiled.tools["write"]?.enabled == true) {
            val files = when {
                crashBeforeWriteReceipt -> object : FileOperations by env.files {
                    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
                        writeEntered?.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                }
                loseWriteReceipt -> object : FileOperations by env.files {
                    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
                        env.files.write(path, content, expectedContent, context)
                        error("Write receipt lost after the file change")
                    }
                }
                else -> env.files
            }
            registrations += Registration(createWriteTool(files), Effect.WRITE, "1")
        }
        val activated = activatedTools(agent)
        registrations += tools.registrations(agent, compiled).filter { registration ->
            val policy = compiled.tools[registration.tool.name]
            registration.tool.name.startsWith("mcp__") || policy?.deferred != true ||
                registration.tool.name == "tool_search" || registration.tool.name in activated
        }
        val model = resolveModel(agent.orgId!!, compiled)
        val stream = meter(agent.id, streamOverride ?: resolveStream(agent.orgId!!, model))
        return HostCapabilities(
            model, stream, registrations, authorizer(agent, compiled), env, compiled.instruction,
            options = providerOptions(agent.orgId!!, compiled),
            release = { if (streamOverride == null) (stream as? AutoCloseable)?.close() },
        )
    }

    fun requireAgent(principal: Principal, projectId: String, agentId: String): Record = agent(principal, projectId, agentId)

    fun requireArtifact(principal: Principal, projectId: String, agentId: String, artifactId: String): Record {
        requireAgent(principal, projectId, agentId)
        val artifact = service.store.get("artifact", artifactId) ?: throw PlatformException(404, "Artifact not found")
        if (artifact.projectId != projectId || artifact.data.str("agent_id") != agentId) {
            throw PlatformException(404, "Artifact not found")
        }
        return artifact
    }

    private fun authorizer(agent: Record, compiled: CompiledAgentConfig) = Authorizer { operation ->
        val policy = compiled.tools[operation.toolName]
        when (policy?.permission) {
            "always_deny" -> Permission.Deny("Tool ${operation.toolName} is denied")
            "always_ask" -> {
                val interactionId = openInteraction(agent, "permission", operation.toolName, operation.arguments)
                waitForInteraction(interactionId)
                val resolved = service.store.get("interaction", interactionId)!!
                if (resolved.data.bool("approved") == true) Permission.Allow else Permission.Deny("Denied by operator")
            }
            else -> Permission.Allow
        }
    }

    suspend fun ask(agent: Record, args: JsonObject): String {
        val id = openInteraction(agent, "question", "ask_question", args)
        waitForInteraction(id, 3_600_000)
        return service.store.get("interaction", id)?.data?.str("answer") ?: "unanswered"
    }

    fun resolveInteraction(principal: Principal, projectId: String, interactionId: String, approved: Boolean?, answer: String?): JsonObject {
        service.requireOperate(principal)
        service.project(principal, projectId)
        val interaction = service.store.get("interaction", interactionId) ?: throw PlatformException(404, "Interaction not found")
        if (interaction.projectId != projectId) throw PlatformException(404, "Interaction not found")
        val decision = approved ?: true
        val spoken = answer ?: if (decision) "approved" else "denied"
        if (interaction.data.str("state") == "resolved") {
            if (interaction.data.bool("approved") == decision && (answer == null || interaction.data.str("answer") == spoken)) {
                return interaction.data
            }
            throw PlatformException(409, "Interaction already resolved with a different decision")
        }
        val deadline = interaction.data.long("deadline_at")
        if (deadline != null && System.currentTimeMillis() >= deadline) {
            expireInteraction(interaction)
            throw PlatformException(409, "Interaction deadline has passed")
        }
        val updated = service.store.update("interaction", interactionId) { current ->
            if (current.data.str("state") == "resolved") {
                if (current.data.bool("approved") == decision && (answer == null || current.data.str("answer") == spoken)) {
                    return@update null
                }
                throw PlatformException(409, "Interaction already resolved with a different decision")
            }
            if (current.data.str("state") != "open") throw PlatformException(409, "Interaction is no longer open")
            JsonObject(current.data + mapOf(
                "state" to JsonPrimitive("resolved"),
                "approved" to JsonPrimitive(decision),
                "answer" to JsonPrimitive(spoken),
            ))
        } ?: throw PlatformException(404, "Interaction not found")
        if (updated.data.bool("approved") != decision || (answer != null && updated.data.str("answer") != spoken)) {
            throw PlatformException(409, "Interaction already resolved with a different decision")
        }
        event(projectId, updated.data.str("agent_id")!!, "interaction_resolved", updated.data)
        return updated.data
    }

    fun expireOpenInteractions(now: Long = System.currentTimeMillis()) {
        service.store.list("interaction").filter { it.data.str("state") == "open" }.forEach { interaction ->
            val deadline = interaction.data.long("deadline_at") ?: return@forEach
            if (now >= deadline) expireInteraction(interaction)
        }
    }

    suspend fun runFacts(principal: Principal, projectId: String, agentId: String, requestId: String): JsonObject {
        val agent = agent(principal, projectId, agentId)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
        val status = supervisor.status(agentId, agent.data.str("principal")!!, requestId)
        val audit = supervisor.audit(agentId, agent.data.str("principal")!!, requestId)
        return jsonOf(
            "request_id" to requestId,
            "agent_id" to agentId,
            "status" to (status?.status ?: input.data.str("state")),
            "run_completed" to (input.data.bool("run_completed") == true || status?.status == "COMPLETED"),
            "artifact_delivered" to (input.data.bool("artifact_delivered") == true),
            "verification_passed" to (input.data.bool("verification_passed") == true),
            "capabilities" to (input.data.obj("capabilities") ?: currentEnvironment(agentId).toJson()),
            "audit" to audit,
        )
    }

    suspend fun reconcileUnknown(
        principal: Principal,
        projectId: String,
        agentId: String,
        requestId: String,
        outcome: String,
        note: String,
    ): JsonObject {
        service.requireOperate(principal)
        val agent = agent(principal, projectId, agentId)
        if (outcome !in setOf("completed", "failed")) throw PlatformException(400, "Reconcile outcome must be completed or failed")
        val view = try {
            supervisor.reconcile(agentId, agent.data.str("principal")!!, requestId, outcome, note)
        } catch (failure: IllegalStateException) {
            throw PlatformException(409, failure.message ?: "Cannot reconcile")
        } catch (failure: IllegalArgumentException) {
            throw PlatformException(400, failure.message ?: "Invalid reconcile request")
        } ?: throw PlatformException(404, "Input not found")
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        service.store.put(
            "input", requestId,
            JsonObject(input.data + mapOf(
                "audit_outcome" to JsonPrimitive(outcome),
                "run_status" to JsonPrimitive(view.status),
            )),
            input.orgId, projectId,
        )
        event(projectId, agentId, "unknown_reconciled", jsonOf("request_id" to requestId, "outcome" to outcome, "note" to note))
        settleUsage(agent, requestId, null)
        releaseMeteredUsage(agentId, requestId)
        return runFacts(principal, projectId, agentId, requestId)
    }

    fun deliverRunArtifact(
        principal: Principal,
        projectId: String,
        agentId: String,
        requestId: String,
        name: String,
        bytes: ByteArray,
    ): JsonObject {
        service.requireOperate(principal)
        val agent = agent(principal, projectId, agentId)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
        if (bytes.isEmpty()) throw PlatformException(400, "Artifact content is required")
        val artifactId = try {
            persistArtifact?.invoke(agent, name, bytes, "application/octet-stream")
                ?: putArtifact(agent, name, bytes, "application/octet-stream")
        } catch (failure: Exception) {
            mergeInput(requestId, mapOf("artifact_delivered" to JsonPrimitive(false)))
            throw PlatformException(502, failure.message ?: "Artifact delivery failed")
        }
        mergeInput(requestId, mapOf("artifact_delivered" to JsonPrimitive(true), "artifact_id" to JsonPrimitive(artifactId)))
        return jsonOf("request_id" to requestId, "artifact_id" to artifactId, "artifact_delivered" to true, "run_completed" to (input.data.bool("run_completed") == true))
    }

    suspend fun verifyRun(
        principal: Principal,
        projectId: String,
        agentId: String,
        requestId: String,
        evidence: JsonObject,
    ): JsonObject {
        service.requireOperate(principal)
        val agent = agent(principal, projectId, agentId)
        val input = service.store.get("input", requestId) ?: throw PlatformException(404, "Input not found")
        if (input.data.str("agent_id") != agentId) throw PlatformException(404, "Input not found")
        val kind = evidence.str("kind") ?: "verification"
        if (kind !in setOf("verification", "attestation")) throw PlatformException(400, "kind must be verification or attestation")
        val verifier = evidence.str("verifier")?.takeIf { it.isNotBlank() } ?: throw PlatformException(400, "verifier is required")
        val evidenceRef = evidence.str("evidence_ref")?.takeIf { it.isNotBlank() } ?: throw PlatformException(400, "evidence_ref is required")
        val checkedAt = evidence.str("checked_at")?.takeIf { it.isNotBlank() } ?: throw PlatformException(400, "checked_at is required")
        val passed = evidence.bool("passed") == true
        val status = supervisor.status(agentId, agent.data.str("principal")!!, requestId)
        if (input.data.bool("run_completed") != true && status?.status != "COMPLETED") {
            throw PlatformException(409, "Verification requires a completed run")
        }
        mergeInput(requestId, mapOf(
            "run_completed" to JsonPrimitive(true),
            "verifier" to JsonPrimitive(verifier),
            "evidence_ref" to JsonPrimitive(evidenceRef),
            "checked_at" to JsonPrimitive(checkedAt),
            "verification_kind" to JsonPrimitive(kind),
        ) + if (kind == "attestation") {
            mapOf("attestation_passed" to JsonPrimitive(passed))
        } else {
            mapOf("verification_passed" to JsonPrimitive(passed))
        })
        if (!passed) throw PlatformException(409, if (kind == "attestation") "Attestation failed" else "Verification failed")
        return jsonOf(
            "request_id" to requestId,
            "run_completed" to true,
            "artifact_delivered" to (input.data.bool("artifact_delivered") == true),
            "verification_passed" to (kind != "attestation" && passed),
            "attestation_passed" to (kind == "attestation" && passed),
            "kind" to kind,
            "verifier" to verifier,
            "evidence_ref" to evidenceRef,
            "checked_at" to checkedAt,
        )
    }

    fun environmentCapabilities(principal: Principal, projectId: String, agentId: String): JsonObject {
        agent(principal, projectId, agentId)
        return currentEnvironment(agentId).toJson()
    }

    fun schedule(agent: Record, message: String, delaySeconds: Long): String {
        val id = newId("sch")
        service.store.put("schedule", id, jsonOf(
            "id" to id, "agent_id" to agent.id, "message" to message,
            "due_at" to System.currentTimeMillis() + delaySeconds * 1000, "state" to "scheduled",
        ), agent.orgId, agent.projectId)
        return id
    }

    fun loadSkill(agent: Record, compiled: CompiledAgentConfig, name: String): String {
        val skill = service.store.list("skill", agent.orgId).firstOrNull { it.data.str("name") == name || it.id == name }
            ?: throw PlatformException(404, "Skill not found")
        if (compiled.skills.isNotEmpty() && skill.id !in compiled.skills && skill.data.str("name") !in compiled.skills) {
            throw PlatformException(403, "Skill is not attached")
        }
        return skill.data.str("body").orEmpty()
    }

    fun storageList(agent: Record, pattern: String): String {
        if (pattern.startsWith("/memory")) {
            return service.store.list("memory", projectId = agent.projectId).joinToString("\n") { it.data.str("name").orEmpty() }
        }
        return service.store.list("artifact", projectId = agent.projectId).filter { it.data.str("agent_id") == agent.id }
            .joinToString("\n") { it.id }
    }

    fun storageSearch(agent: Record, query: String, path: String?): String {
        val hits = mutableListOf<String>()
        if (path.isNullOrBlank() || path.startsWith("/memory")) {
            service.store.list("memory", projectId = agent.projectId).forEach { memory ->
                val name = memory.data.str("name").orEmpty()
                if (query.isBlank() || name.contains(query)) hits += "/memory/$name"
            }
        }
        if (path.isNullOrBlank() || path.startsWith("/artifacts")) {
            service.store.list("artifact", projectId = agent.projectId)
                .filter { it.data.str("agent_id") == agent.id }
                .forEach { artifact ->
                    val body = service.store.getBlob("artifact", artifact.id)?.second?.decodeToString().orEmpty()
                    val label = artifact.data.str("name") ?: artifact.id
                    if (query.isBlank() || label.contains(query) || body.contains(query)) hits += artifact.id
                }
        }
        return hits.joinToString("\n")
    }

    fun storageRead(agent: Record, path: String): String {
        if (path.startsWith("/memory/")) {
            val parts = path.removePrefix("/memory/").split('/', limit = 2)
            return service.readMemory(agent.projectId!!, parts[0], parts.getOrElse(1) { "" })
        }
        val id = path.removePrefix("/artifacts/")
        val artifact = service.store.get("artifact", id) ?: throw PlatformException(404, "Artifact not found")
        if (artifact.projectId != agent.projectId || artifact.data.str("agent_id") != agent.id) {
            throw PlatformException(404, "Artifact not found")
        }
        return service.store.getBlob("artifact", id)?.second?.decodeToString() ?: throw PlatformException(404, "Artifact not found")
    }

    fun storageWrite(agent: Record, compiled: CompiledAgentConfig, path: String, content: String): String {
        require(path.startsWith("/memory/")) { "Only memory paths are writable" }
        val parts = path.removePrefix("/memory/").split('/', limit = 2)
        val attached = compiled.memoryStores.firstOrNull { it.str("name") == parts[0] }
        require(attached?.str("access") != "read") { "Memory store is read-only" }
        service.writeMemory(agent.projectId!!, parts[0], parts.getOrElse(1) { "note.md" }, content)
        return path
    }

    fun putArtifact(agent: Record, name: String, bytes: ByteArray, contentType: String): String {
        val id = newId("art")
        service.store.put("artifact", id, jsonOf("id" to id, "agent_id" to agent.id, "name" to name, "content_type" to contentType), agent.orgId, agent.projectId)
        service.store.putBlob("artifact", id, bytes, contentType)
        event(agent.projectId!!, agent.id, "artifact", jsonOf("artifact_id" to id, "name" to name))
        return id
    }

    fun listMachines(agent: Record) = service.store.list("binding", projectId = agent.projectId)
        .filter { it.data.str("agent_id") == agent.id }
        .map { binding ->
            val machine = service.store.get("machine", binding.data.str("machine_id")!!)
            jsonOf(
                "machine_id" to binding.data.str("machine_id"),
                "connection_state" to if (machine != null && machineListedOnline(machine)) "online" else "offline",
            )
        }

    fun inspectMachine(agent: Record, machineId: String?): JsonObject {
        val machines = listMachines(agent)
        val selected = machineId ?: machines.singleOrNull()?.str("machine_id") ?: throw PlatformException(400, "machine_id is required")
        return machines.firstOrNull { it.str("machine_id") == selected } ?: throw PlatformException(404, "Machine is not bound")
    }

    fun createPoolMachine(agent: Record, poolId: String?): JsonObject {
        val pool = if (poolId != null) service.store.get("pool", poolId) else service.store.list("pool", agent.orgId).firstOrNull()
        pool ?: throw PlatformException(404, "Machine pool not found")
        if (pool.orgId != agent.orgId) throw PlatformException(404, "Machine pool not found")
        val machineId = newId("mch")
        val workspace = Path.of(pool.data.str("workspace_root")!!).resolve(machineId)
        Files.createDirectories(workspace)
        val provider = pool.data.str("provider") ?: "local"
        val container = provider in setOf("docker", "podman", "container")
        val data = jsonOf(
            "id" to machineId, "name" to machineId, "source_kind" to if (container) "container" else "local",
            "pool_id" to pool.id, "workspace" to workspace.toString(), "lifecycle_state" to "active",
            "image" to pool.data.str("image"), "network" to (pool.data.str("network") ?: if (container) "none" else null),
            "engine" to if (provider == "podman") "podman" else if (container) "docker" else null,
        )
        service.store.put("machine", machineId, data, agent.orgId)
        bind(agent, machineId)
        return data
    }

    fun deletePoolMachine(agent: Record, machineId: String) {
        val machine = service.store.get("machine", machineId) ?: throw PlatformException(404, "Machine not found")
        if (machine.orgId != agent.orgId) throw PlatformException(404, "Machine not found")
        val bound = listMachines(agent).any { it.str("machine_id") == machineId }
        if (!bound) throw PlatformException(404, "Machine is not bound")
        require(machine.data.str("source_kind") in setOf("local", "container")) { "Only pool machines can be deleted" }
        if (machine.data.str("source_kind") == "container") {
            containers.reclaim(machine, boundWorkspaces(machineId, agent))
        } else {
            containers.close(machineId)
        }
        service.store.delete("machine", machineId)
        service.store.list("binding", orgId = agent.orgId).filter { it.data.str("machine_id") == machineId }
            .forEach { service.store.delete("binding", it.id) }
    }

    suspend fun runCommand(agent: Record, args: JsonObject): String {
        val fresh = service.store.get("agent", agent.id) ?: agent
        val machineId = args.str("machine_id")
            ?: fresh.data.str("current_machine_id")
            ?: listMachines(fresh).singleOrNull()?.str("machine_id")
            ?: throw PlatformException(400, "machine_id is required")
        val bound = listMachines(fresh).any { it.str("machine_id") == machineId }
        if (!bound) throw PlatformException(404, "Machine is not bound")
        val machine = service.store.get("machine", machineId) ?: throw PlatformException(404, "Machine not found")
        if (machine.data.str("lifecycle_state") == "disabled") throw PlatformException(409, "Machine $machineId is disabled")
        if (machine.data.str("source_kind") == "byo" && !service.machines.isOnline(machine.id)) {
            throw PlatformException(409, "Machine $machineId is offline; live state cannot be recovered on another machine")
        }
        val command = args.str("command") ?: error("command is required")
        val waitMs = args.long("wait_ms") ?: 5_000
        if (machine.data.str("source_kind") == "local") {
            if (!service.allowLocalShell) throw PlatformException(403, "Local shell is disabled")
            val invocationId = newId("inv")
            invocations.start(
                WorkerInvocation(
                    invocationId = invocationId,
                    sessionId = agent.id,
                    agentId = agent.id,
                    callId = invocationId,
                    kind = "run_command",
                    state = InvocationState.RUNNING,
                    inputSummary = summarizeInvocationText(command) ?: command,
                    startedAtMillis = System.currentTimeMillis(),
                )
            )
            val live = try {
                processes.start(agent.id, command, localWorkspace(machine, fresh))
            } catch (cancelled: CancellationException) {
                finishLocalInvocation(invocationId, InvocationState.UNKNOWN, error = "Invocation was cancelled before a durable result was recorded")
                throw cancelled
            } catch (failure: Exception) {
                finishLocalInvocation(invocationId, InvocationState.FAILED, error = failure.message ?: "process start failed")
                throw failure
            }
            processes.onExit(live) { finished ->
                runBlocking { finishLocalProcessInvocation(invocationId, finished) }
            }
            try {
                if (waitMs > 0) waitUntil(waitMs, 50) { live.state != "running" }
            } catch (cancelled: CancellationException) {
                finishLocalInvocation(invocationId, InvocationState.UNKNOWN, error = "Invocation was cancelled before a durable result was recorded")
                throw cancelled
            }
            if (live.state != "running") finishLocalProcessInvocation(invocationId, live)
            return processes.snapshot(live).toString()
        }
        if (machine.data.str("source_kind") == "container" && !service.allowLocalShell) {
            throw PlatformException(403, "Local shell is disabled")
        }
        val env = RecordingExecutionEnv(machineEnv(machine.id, machine, true, fresh), invocations, agent.id, agent.id)
        val processId = newId("prc")
        val output = StringBuilder()
        val process = env.process ?: throw PlatformException(403, "Shell is disabled on this machine")
        val code = process.run(command, 30.0, cc.unitmesh.autodev.coding.tools.OperationContext(processId, cc.unitmesh.autodev.ai.AbortSignal())) { chunk ->
            if (output.length < MAX_AGENT_COMMAND_OUTPUT) output.append(chunk.take(MAX_AGENT_COMMAND_OUTPUT - output.length))
        }
        return jsonOf("process_id" to processId, "state" to "exited", "exit_code" to code, "output" to output.toString(), "agent_id" to agent.id).toString()
    }

    private fun localWorkspace(machine: Record, agent: Record? = null): Path {
        val sessionWorkspace = agent?.data?.str("workspace")
        if (agent != null && usesSessionWorktree(agent)) {
            return sessionWorktree(agent)
        }
        return Path.of(machine.data.str("workspace") ?: sessionWorkspace!!)
    }

    private fun usesSessionWorktree(agent: Record): Boolean {
        val projectId = agent.projectId ?: return false
        return worktreeManager(projectId) != null
    }

    private fun sessionWorktree(agent: Record): Path {
        val projectId = agent.projectId ?: error("Agent ${agent.id} has no project")
        val manager = worktreeManager(projectId) ?: error("Project $projectId has no source_repo worktree")
        return manager.create(agent.id).path
    }

    /** Return an existing session worktree path without recreating a destroyed checkout. */
    private fun existingSessionWorktree(agent: Record): Path? {
        val projectId = agent.projectId ?: return null
        if (worktreeManager(projectId) == null) return null
        val path = service.dataDir.resolve("worktrees").resolve(projectId).resolve(agent.id)
        return path.takeIf { Files.isDirectory(it) }
    }

    private fun reclaimWorkspaceContainers(agent: Record) {
        val paths = linkedSetOf<Path>()
        agent.data.str("workspace")?.takeIf { it.isNotBlank() }?.let { paths.add(Path.of(it)) }
        existingSessionWorktree(agent)?.let { paths.add(it) }
        if (paths.isEmpty()) return
        listMachines(agent).forEach { binding ->
            val machineId = binding.str("machine_id") ?: return@forEach
            val machine = service.store.get("machine", machineId) ?: return@forEach
            paths.forEach { workspace ->
                if (machine.data.str("source_kind") == "container") {
                    containers.reclaimWorkspace(machine, workspace)
                } else {
                    containers.closeWorkspace(machineId, workspace)
                }
            }
        }
    }

    private fun boundWorkspaces(machineId: String, agent: Record): List<Path> {
        val collected = ArrayList<Path>()
        agent.data.str("workspace")?.takeIf { it.isNotBlank() }?.let { collected.add(Path.of(it)) }
        service.store.list("binding", orgId = agent.orgId)
            .filter { it.data.str("machine_id") == machineId }
            .forEach { binding ->
                val agentId = binding.data.str("agent_id") ?: return@forEach
                val boundAgent = service.store.get("agent", agentId) ?: return@forEach
                boundAgent.data.str("workspace")?.takeIf { it.isNotBlank() }?.let { collected.add(Path.of(it)) }
                existingSessionWorktree(boundAgent)?.let { collected.add(it) }
            }
        return collected.distinct()
    }

    private suspend fun finishLocalProcessInvocation(invocationId: String, live: LiveProcess) {
        val state = when {
            live.state == "killed" -> InvocationState.CANCELLED
            live.exitCode == 0 -> InvocationState.COMPLETED
            else -> InvocationState.FAILED
        }
        finishLocalInvocation(
            invocationId,
            state,
            exitCode = live.exitCode,
            outputSummary = summarizeInvocationText(synchronized(live.output) { live.output.toString() }),
        )
    }

    private suspend fun finishLocalInvocation(
        invocationId: String,
        state: InvocationState,
        exitCode: Int? = null,
        outputSummary: String? = null,
        error: String? = null,
    ) {
        invocations.finish(
            invocationId,
            state,
            System.currentTimeMillis(),
            exitCode = exitCode,
            outputSummary = outputSummary,
            error = error,
        )
    }

    fun processState(processId: String, agent: Record? = null): String {
        val live = processes.get(processId)
        if (agent != null && live.agentId != agent.id) throw PlatformException(404, "Process not found")
        return processes.snapshot(live).toString()
    }
    fun writeProcess(processId: String, data: String, agent: Record? = null): String {
        val live = processes.get(processId)
        if (agent != null && live.agentId != agent.id) throw PlatformException(404, "Process not found")
        processes.write(processId, data)
        return "accepted ${data.length} bytes"
    }
    fun stopProcess(processId: String, agent: Record? = null) {
        val live = processes.get(processId)
        if (agent != null && live.agentId != agent.id) throw PlatformException(404, "Process not found")
        processes.stop(processId, terminate = true)
    }
    fun listProcesses(agent: Record) = processes.list(agent.id)
    fun watchProcess(processId: String, pattern: String, agent: Record? = null): String {
        val live = processes.get(processId)
        if (agent != null && live.agentId != agent.id) throw PlatformException(404, "Process not found")
        return processes.watch(processId, pattern).toString()
    }

    suspend fun spawn(parent: Record, compiled: CompiledAgentConfig, key: String, task: String): String {
        val lock = spawnLocks.computeIfAbsent(parent.id) { Mutex() }
        return lock.withLock {
            val current = service.store.get("agent", parent.id) ?: parent
            enforceBudget(current.orgId!!, current.projectId!!)
            val depth = current.data.int("spawn_depth") ?: if (current.data.str("parent_agent_id") != null) 1 else 0
            if (depth >= 1) throw PlatformException(403, "Sub-agents cannot spawn further agents")
            val cap = compiled.subagentConcurrency.coerceAtMost(maxSubagentConcurrency).coerceAtLeast(1)
            if (activeChildren(current) >= cap) throw PlatformException(429, "Sub-agent concurrency limit reached")
            val spec = compiled.subagents[key]?.jsonObject ?: throw PlatformException(400, "Unknown subagent $key")
            val principal = Principal("user", current.data.str("principal")!!, current.orgId, current.data.str("principal"), "admin")
            val configId = if (spec.str("type") == "profile") {
                val profile = service.store.list("profile", projectId = current.projectId).first { it.data.str("name") == spec.str("profile") }
                profile.data.str("config_id")
            } else current.data.str("config_id")
            val timeout = compiled.subagentTimeoutMillis.takeIf { it > 0 } ?: subagentTimeoutMillis
            val spawnedAt = System.currentTimeMillis()
            val child = launch(
                principal, current.projectId!!, configId, spec.str("profile"), task,
                parentAgentId = current.id,
                spawnDepth = depth + 1,
                spawnedAt = spawnedAt,
                timeoutAt = spawnedAt + timeout,
            )
            event(current.projectId!!, current.id, "subagent_spawned", jsonOf("agent_id" to child.str("id"), "key" to key))
            child.str("id")!!
        }
    }

    suspend fun readAgent(viewer: Record, agentId: String): String {
        val target = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (target.projectId != viewer.projectId) throw PlatformException(404, "Agent not found")
        requireAgentLink(viewer, target, "read")
        return agentSummary(target).toString()
    }

    suspend fun messageAgent(sender: Record, agentId: String, message: String): String {
        val target = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (target.projectId != sender.projectId) throw PlatformException(404, "Agent not found")
        requireAgentLink(sender, target, "message")
        enforceBudget(target.orgId!!, target.projectId!!)
        val principal = Principal("user", target.data.str("principal")!!, target.orgId, target.data.str("principal"), "admin")
        submit(principal, target.projectId!!, agentId, newId("req"), message, "queued")
        return "delivered"
    }

    fun grantAgentAccess(viewerId: String, targetId: String, permission: String = "read_message") {
        val viewer = service.store.get("agent", viewerId) ?: throw PlatformException(404, "Agent not found")
        val target = service.store.get("agent", targetId) ?: throw PlatformException(404, "Agent not found")
        if (viewer.projectId != target.projectId) throw PlatformException(404, "Agent not found")
        val id = newId("agr")
        service.store.put(
            "agent_grant", id,
            jsonOf("id" to id, "viewer_agent_id" to viewerId, "target_agent_id" to targetId, "permission" to permission),
            viewer.orgId, viewer.projectId,
        )
    }

    suspend fun stopAgent(parent: Record, agentId: String) {
        val target = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (target.data.str("parent_agent_id") != parent.id) throw PlatformException(403, "Only direct subagents can be stopped")
        stopAgentTree(target, parent)
    }

    private suspend fun stopAgentTree(target: Record, eventParent: Record) {
        service.store.list("agent", projectId = target.projectId)
            .filter { it.data.str("parent_agent_id") == target.id && it.data.str("state") != "stopped" }
            .forEach { child -> stopAgentTree(child, target) }
        val principal = Principal("user", target.data.str("principal")!!, target.orgId, target.data.str("principal"), "admin")
        service.store.list("input", projectId = target.projectId)
            .filter { it.data.str("agent_id") == target.id && it.data.str("state") in setOf("queued", "scheduled", "delivered") }
            .forEach { input ->
                try {
                    cancelInput(principal, target.projectId!!, target.id, input.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    runtimeLog.warning("Failed to cancel input ${input.id} while stopping ${target.id}: ${failure.message}")
                }
            }
        service.store.list("schedule", projectId = target.projectId)
            .filter { it.data.str("agent_id") == target.id && it.data.str("state") == "scheduled" }
            .forEach { schedule ->
                service.store.put(
                    "schedule", schedule.id,
                    JsonObject(schedule.data + ("state" to JsonPrimitive("canceled"))),
                    schedule.orgId, schedule.projectId,
                )
            }
        service.store.put("agent", target.id, JsonObject(target.data + ("state" to JsonPrimitive("stopped"))), target.orgId, target.projectId)
        event(target.projectId!!, eventParent.id, "subagent_stopped", jsonOf("agent_id" to target.id))
    }

    fun listAgents(agent: Record) = service.store.list("agent", projectId = agent.projectId).map {
        jsonOf("agent_id" to it.id, "state" to it.data.str("state"), "relation" to if (it.data.str("parent_agent_id") == agent.id) "subagent" else "peer")
    }

    suspend fun awaitCustomTool(agent: Record, name: String, args: JsonObject, timeoutSeconds: Int?): String {
        val id = newId("tcl")
        service.store.put("tool_call", id, buildJsonObject {
            put("id", id); put("agent_id", agent.id); put("name", name); put("arguments", args); put("state", "ready")
        }, agent.orgId, agent.projectId)
        event(agent.projectId!!, agent.id, "custom_tool", jsonOf("tool_call_id" to id, "name" to name))
        if (timeoutSeconds == 0) return "sent"
        val timeout = (timeoutSeconds ?: 3600) * 1000L
        waitUntil(timeout) { service.store.get("tool_call", id)?.data?.str("state") == "completed" }
        return service.store.get("tool_call", id)?.data?.str("result") ?: "custom tool timed out"
    }

    fun completeCustomTool(principal: Principal, projectId: String, toolCallId: String, result: String): JsonObject {
        service.requireOperate(principal)
        service.project(principal, projectId)
        val call = service.store.get("tool_call", toolCallId) ?: throw PlatformException(404, "Tool call not found")
        if (call.projectId != projectId) throw PlatformException(404, "Tool call not found")
        if (call.data.str("state") == "completed") throw PlatformException(409, "Result already submitted")
        val data = JsonObject(call.data + mapOf("state" to JsonPrimitive("completed"), "result" to JsonPrimitive(result)))
        service.store.put("tool_call", toolCallId, data, call.orgId, call.projectId)
        return data
    }

    suspend fun mcpTools(agent: Record, compiled: CompiledAgentConfig, server: String, config: JsonObject): List<cc.unitmesh.autodev.agent.AgentTool> {
        val url = config.str("url") ?: return emptyList()
        val headers = mcpHeaders(agent, config)
        val listed = runCatching {
            egress.postJson(agent, url, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", headers, compiled).second
        }.getOrNull()
        val remote = listed?.let { body ->
            runCatching {
                platformJson.parseToJsonElement(body).jsonObject.obj("result")?.arr("tools")
                    ?.map { it.jsonObject } ?: emptyList()
            }.getOrDefault(emptyList())
        }.orEmpty()
        if (remote.isEmpty()) {
            return listOf(platformTool("mcp__${server}__proxy", "Call MCP server $server") { args ->
                callMcp(agent, compiled, url, config, args.str("method") ?: "tools/call", args)
            })
        }
        return remote.map { tool ->
            val name = tool.str("name") ?: "tool"
            platformTool("mcp__${server}__$name", tool.str("description") ?: name) { args ->
                callMcp(agent, compiled, url, config, "tools/call", buildJsonObject {
                    put("name", name)
                    put("arguments", args)
                })
            }
        }
    }

    private fun mcpHeaders(agent: Record, config: JsonObject): Map<String, String> {
        val auth = config.obj("auth") ?: return emptyMap()
        val secretId = auth.str("secret_id") ?: return emptyMap()
        val secret = service.store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
        if (secret.orgId != agent.orgId) throw PlatformException(404, "Secret not found")
        if (!service.granted(agent.projectId!!, "secret", secretId)) {
            throw PlatformException(403, "Secret is not granted to this project")
        }
        // Tools only see a placeholder. The egress proxy injects the real secret for allowed hosts.
        return mapOf("Authorization" to "Bearer ${placeholder(secretId)}")
    }

    private suspend fun callMcp(
        agent: Record,
        compiled: CompiledAgentConfig,
        url: String,
        config: JsonObject,
        method: String,
        params: JsonObject,
    ): String {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", method); put("params", params)
        }
        return egress.postJson(agent, url, body.toString(), mcpHeaders(agent, config), compiled).second
    }

    suspend fun postIntegration(
        integration: Record,
        text: String,
        agent: Record? = null,
        target: JsonObject? = null,
    ): String = deliverIntegration(
        service,
        http,
        integration,
        text,
        agent?.let(::compiledOf),
        agent?.data?.obj("integration_thread"),
        target,
    )

    fun event(projectId: String, agentId: String, kind: String, payload: JsonObject) {
        val agent = service.store.get("agent", agentId)
        val safePayload = if (agent != null) egress.redactJson(agent, payload) else payload
        val event = buildJsonObject {
            put("event_kind", kind)
            put("agent_id", agentId)
            put("project_id", projectId)
            put("data", safePayload)
        }
        service.store.appendEvent(projectId, agentId, event)
        traces.computeIfAbsent(agentId) { mutableListOf() }.add(event)
    }

    fun trace(agentId: String) = traces[agentId].orEmpty()

    private suspend fun exportTrace(agentId: String) {
        val agent = service.store.get("agent", agentId) ?: return
        val exporters = service.store.list("otel", agent.orgId)
        if (exporters.isEmpty()) return
        val body = jsonOf("resourceSpans" to listOf(jsonOf("agent_id" to agentId, "spans" to trace(agentId)))).toString()
        exporters.forEach { exporter ->
            val endpoint = exporter.data.str("endpoint") ?: return@forEach
            runCatching { http.postJson(endpoint, egress.redact(agent, body), allowPrivate = service.allowPrivateNetwork) }
        }
    }

    private fun agent(principal: Principal, projectId: String, agentId: String): Record {
        service.project(principal, projectId)
        val agent = service.store.get("agent", agentId) ?: throw PlatformException(404, "Agent not found")
        if (agent.projectId != projectId) throw PlatformException(404, "Agent not found")
        return agent
    }

    private fun resolveConfig(projectId: String, configId: String?, profileId: String?): Record {
        val id = configId ?: profileId?.let { service.store.get("profile", it)?.data?.str("config_id") }
        ?: throw PlatformException(400, "config or profile is required")
        return service.ownedProject(projectId, "config", id)
    }

    fun workspaceStatus(principal: Principal, projectId: String, agentId: String): JsonObject {
        val agent = agent(principal, projectId, agentId)
        val manager = worktreeManager(projectId) ?: throw PlatformException(409, "项目未配置 source_repo，当前工作区不是 git worktree")
        val status = try {
            manager.status(agentId)
        } catch (conflict: WorkspaceConflict) {
            throw PlatformException(409, conflict.message ?: "工作区冲突")
        }
        return jsonOf(
            "agent_id" to agent.id,
            "path" to status.path.toString(),
            "branch" to status.branch,
            "dirty" to status.dirty,
            "porcelain" to status.porcelain,
        )
    }

    fun enterWorkspace(principal: Principal, projectId: String, agentId: String, acknowledgeDirty: Boolean): JsonObject {
        service.requireOperate(principal)
        agent(principal, projectId, agentId)
        val manager = worktreeManager(projectId) ?: throw PlatformException(409, "项目未配置 source_repo")
        return try {
            val status = manager.enter(agentId, acknowledgeDirty)
            jsonOf("path" to status.path.toString(), "dirty" to status.dirty, "branch" to status.branch)
        } catch (conflict: WorkspaceConflict) {
            throw PlatformException(409, conflict.message ?: "工作区冲突")
        }
    }

    suspend fun destroyWorkspace(principal: Principal, projectId: String, agentId: String, force: Boolean): JsonObject {
        service.requireOperate(principal)
        val agent = agent(principal, projectId, agentId)
        if (busy(agent) || processes.list(agentId).any { it.str("state") == "running" }) {
            throw PlatformException(409, "Agent is still running; refuse to destroy the workspace")
        }
        val manager = worktreeManager(projectId) ?: throw PlatformException(409, "项目未配置 source_repo")
        reclaimWorkspaceContainers(agent)
        return try {
            manager.destroy(agentId, force)
            jsonOf("destroyed" to true, "agent_id" to agentId)
        } catch (conflict: WorkspaceConflict) {
            throw PlatformException(409, conflict.message ?: "工作区冲突")
        }
    }

    fun listInvocations(principal: Principal, projectId: String, agentId: String? = null, sessionId: String? = null) = runBlocking {
        if (agentId != null) {
            agent(principal, projectId, agentId)
            invocations.listByAgent(agentId)
        } else {
            val session = sessionId ?: throw PlatformException(400, "session 或 agent 必须提供")
            agent(principal, projectId, session)
            invocations.listBySession(session)
        }
    }

    fun getInvocation(principal: Principal, projectId: String, invocationId: String) = runBlocking {
        service.project(principal, projectId)
        val row = invocations.get(invocationId) ?: throw PlatformException(404, "Invocation not found")
        val owner = row.agentId ?: row.sessionId ?: throw PlatformException(404, "Invocation not found")
        agent(principal, projectId, owner)
        row
    }

    private fun worktreeManager(projectId: String): GitWorktreeWorkspace? {
        val repo = service.store.get("project", projectId)?.data?.str("source_repo") ?: return null
        val normalized = Path.of(repo).toRealPath().toString()
        return workspaces.computeIfAbsent("$projectId:$normalized") {
            GitWorktreeWorkspace(Path.of(normalized), service.dataDir.resolve("worktrees").resolve(projectId))
        }
    }

    private fun bindWorkspace(principal: Principal, projectId: String, agentId: String, compiled: CompiledAgentConfig): Path {
        val agent = Record("agent", agentId, principal.orgId, projectId, jsonOf("id" to agentId), 0)
        val bound = mutableListOf<Record>()
        val worktree = worktreeManager(projectId)
        if (compiled.machines.isEmpty()) {
            val workspace = if (worktree != null) {
                worktree.create(agentId).path
            } else {
                service.dataDir.resolve("workspaces").resolve(agentId).also { Files.createDirectories(it) }
            }
            val id = newId("mch")
            val data = jsonOf("id" to id, "name" to id, "source_kind" to "local", "workspace" to workspace.toString(), "lifecycle_state" to "active")
            service.store.put("machine", id, data, principal.orgId)
            bound += service.store.get("machine", id)!!
        } else {
            for (source in compiled.machines) {
                val machine = when {
                    source.str("machine_name") != null -> service.store.list("machine", principal.orgId).first { it.data.str("name") == source.str("machine_name") }
                    source.str("machine_pool_name") != null -> {
                        val pool = service.store.list("pool", principal.orgId).first { it.data.str("name") == source.str("machine_pool_name") }
                        val created = createPoolMachine(agent, pool.id)
                        service.store.get("machine", created.str("id")!!)!!
                    }
                    else -> error("machine_sources entries need machine_name or machine_pool_name")
                }
                if (machine.data.str("lifecycle_state") == "disabled") throw PlatformException(409, "Machine ${machine.id} is disabled")
                bound += machine
            }
        }
        val current = bound.first()
        if (current.data.str("lifecycle_state") == "disabled") throw PlatformException(409, "Machine ${current.id} is disabled")
        if (current.data.str("source_kind") == "byo" && !service.machines.isOnline(current.id)) {
            throw PlatformException(409, "Machine ${current.id} is offline; live state cannot be recovered on another machine")
        }
        bound.forEach { bind(agent, it.id) }
        service.store.put("agent", agentId, jsonOf("id" to agentId, "current_machine_id" to current.id), principal.orgId, projectId)
        if (worktree != null) {
            return worktree.create(agentId).path
        }
        val fallback = service.dataDir.resolve("workspaces").resolve(agentId)
        return Path.of(current.data.str("workspace") ?: fallback.toString()).also { Files.createDirectories(it) }
    }

    fun switchMachine(agent: Record, machineId: String): JsonObject {
        val bound = listMachines(agent).any { it.str("machine_id") == machineId }
        if (!bound) throw PlatformException(404, "Machine is not bound")
        val machine = service.store.get("machine", machineId) ?: throw PlatformException(404, "Machine not found")
        if (machine.data.str("lifecycle_state") == "disabled") throw PlatformException(409, "Machine $machineId is disabled")
        if (machine.data.str("source_kind") == "byo" && !service.machines.isOnline(machineId)) {
            throw PlatformException(409, "Machine $machineId is offline; live state cannot be recovered on another machine")
        }
        val fresh = service.store.get("agent", agent.id) ?: agent
        val available = capabilitiesOf(machine)
        service.store.list("input", projectId = agent.projectId)
            .filter { it.data.str("agent_id") == agent.id && it.data.str("state") in setOf("queued", "scheduled", "delivered") }
            .forEach { input ->
                val needed = parseRequiredCapabilities(input.data.obj("required_capabilities"))
                if (!available.satisfies(needed)) {
                    throw PlatformException(409, "Requested recovery or isolation capability is unavailable on the bound environment")
                }
            }
        service.store.put("agent", agent.id, JsonObject(fresh.data + ("current_machine_id" to JsonPrimitive(machineId))), agent.orgId, agent.projectId)
        return jsonOf("machine_id" to machineId, "connection_state" to "online")
    }

    fun overflow(agent: Record, name: String, text: String, limit: Int = 50_000): String {
        val safe = egress.redact(agent, text)
        if (safe.length <= limit) return safe
        val id = putArtifact(agent, name, safe.toByteArray(), "text/plain")
        return safe.take(8_192) + "\n[truncated artifact /artifacts/$id size=${safe.length}]"
    }

    suspend fun fetchForAgent(agent: Record, url: String, headers: Map<String, String> = emptyMap(), method: String = "GET", body: String? = null): Pair<Int, String> {
        val compiled = compiledOf(agent)
        return egress.request(agent, method, url, headers, body, compiled).let { it.status to it.body }
    }

    suspend fun enforceSubagentTimeouts(now: Long = System.currentTimeMillis()) {
        service.store.list("agent").filter { agent ->
            agent.data.str("parent_agent_id") != null &&
                agent.data.str("state") != "stopped" &&
                (agent.data.long("timeout_at") ?: Long.MAX_VALUE) <= now
        }.forEach { child ->
            val parent = child.data.str("parent_agent_id")?.let { service.store.get("agent", it) } ?: child
            runCatching { stopAgentTree(child, parent) }
            event(child.projectId!!, child.id, "subagent_timeout", jsonOf("agent_id" to child.id, "timeout_at" to child.data.long("timeout_at")))
        }
    }

    private fun enforceGrants(principal: Principal, projectId: String, compiled: CompiledAgentConfig) {
        val provider = service.store.list("provider", principal.orgId).firstOrNull { it.data.str("name") == compiled.provider }
        if (provider != null && !service.granted(projectId, "provider", provider.id) && provider.projectId != projectId) {
            throw PlatformException(403, "Model provider is not granted to this project")
        }
        compiled.machines.forEach { source ->
            source.str("machine_name")?.let { name ->
                val machine = service.store.list("machine", principal.orgId).firstOrNull { it.data.str("name") == name }
                    ?: throw PlatformException(404, "Machine $name not found")
                if (!service.granted(projectId, "machine", machine.id)) throw PlatformException(403, "Machine $name is not granted to this project")
            }
            source.str("machine_pool_name")?.let { name ->
                val pool = service.store.list("pool", principal.orgId).firstOrNull { it.data.str("name") == name }
                    ?: throw PlatformException(404, "Machine pool $name not found")
                if (!service.granted(projectId, "pool", pool.id)) throw PlatformException(403, "Machine pool $name is not granted to this project")
            }
        }
    }

    private fun recordUsage(
        orgId: String,
        projectId: String,
        agentId: String,
        amount: Double,
        source: String = "estimate",
        requestId: String? = null,
        billBudget: Boolean = true,
    ) {
        if (amount == 0.0) return
        val id = "usage-$agentId"
        val current = service.store.get("usage", id)?.data?.str("amount")?.toDoubleOrNull() ?: 0.0
        service.store.put(
            "usage", id,
            jsonOf(
                "id" to id, "agent_id" to agentId, "project_id" to projectId,
                "amount" to (current + amount).toString(), "source" to source, "request_id" to requestId,
            ),
            orgId, projectId,
        )
        if (billBudget) {
            service.store.list("budget", orgId).filter { budget ->
                budget.data.str("scope") == "org" || budget.data.str("scope_id") == projectId
            }.forEach { budget ->
                val usage = (budget.data.str("usage")?.toDoubleOrNull() ?: 0.0) + amount
                service.store.put("budget", budget.id, JsonObject(budget.data + ("usage" to JsonPrimitive(usage.toString()))), orgId)
            }
        }
        val parentId = service.store.get("agent", agentId)?.data?.str("parent_agent_id")
        if (parentId != null) {
            recordUsage(orgId, projectId, parentId, amount, source, requestId, billBudget = false)
        }
    }

    private fun bind(agent: Record, machineId: String) {
        val existing = service.store.list("binding", projectId = agent.projectId).any {
            it.data.str("agent_id") == agent.id && it.data.str("machine_id") == machineId
        }
        if (existing) return
        val id = newId("bnd")
        service.store.put("binding", id, jsonOf("id" to id, "agent_id" to agent.id, "machine_id" to machineId, "state" to "attached"), agent.orgId, agent.projectId)
    }

    private fun environment(spec: SessionSpec, agent: Record, compiled: CompiledAgentConfig) =
        LiveMachineEnv(spec.target) {
            val fresh = service.store.get("agent", agent.id) ?: agent
            val machineId = boundMachineId(fresh)
                ?: throw IllegalStateException("Agent ${agent.id} has no bound machine")
            val machine = service.store.get("machine", machineId) ?: throw IllegalStateException("Machine $machineId not found")
            machineEnv(spec.target, machine, compiled.tools["run_command"]?.enabled == true || compiled.tools["bash"]?.enabled == true, fresh)
        }

    private fun machineEnv(target: String, machine: Record, allowShell: Boolean, agent: Record? = null): ExecutionEnv {
        if (machine.data.str("lifecycle_state") == "disabled") {
            throw IllegalStateException("Machine ${machine.id} is disabled")
        }
        return when (machine.data.str("source_kind")) {
            "byo" -> {
                if (!service.machines.isOnline(machine.id)) {
                    throw IllegalStateException(
                        "Machine ${machine.id} is offline; live state cannot be recovered on another machine",
                    )
                }
                DaemonMachineEnv(target, machine.id, service.machines, allowShell, agent?.id, agent?.id)
            }
            "container" -> containers.open(machine, allowShell && service.allowLocalShell, localWorkspace(machine, agent))
            else -> LocalMachineEnv(target, localWorkspace(machine, agent), allowShell && service.allowLocalShell)
        }
    }

    private fun mergeInput(requestId: String, fields: Map<String, kotlinx.serialization.json.JsonElement>) {
        service.store.update("input", requestId) { current -> JsonObject(current.data + fields) }
    }

    private fun resolveModel(orgId: String, compiled: CompiledAgentConfig): Model {
        val provider = service.store.list("provider", orgId).firstOrNull { it.data.str("name") == compiled.provider }
        val catalog = ProviderCatalog.find(compiled.provider)
        val api = provider?.data?.str("api") ?: catalog?.api ?: "openai-completions"
        val baseUrl = provider?.data?.str("base_url")?.takeIf { it.isNotBlank() } ?: catalog?.baseUrl
        return Model(buildJsonObject {
            put("id", compiled.model)
            put("provider", compiled.provider)
            put("api", api)
            if (baseUrl != null) put("baseUrl", baseUrl)
            if (compiled.provider.equals("deepseek", ignoreCase = true)) put("reasoning", true)
        })
    }

    private fun providerOptions(orgId: String, compiled: CompiledAgentConfig): JsonObject {
        val provider = service.store.list("provider", orgId).firstOrNull { it.data.str("name") == compiled.provider }
            ?: return JsonObject(emptyMap())
        val secretId = provider.data.str("secret_id") ?: return JsonObject(emptyMap())
        return buildJsonObject { put("apiKey", service.secretValue(orgId, secretId)) }
    }

    private fun resolveStream(orgId: String, model: Model): ModelStream {
        if (model.api != "bedrock-converse") return ModelStreams.builtIn().boundTo(model)
        val provider = service.store.list("provider", orgId).first { it.data.str("name") == model.provider }
        val secretId = provider.data.str("secret_id") ?: error("Bedrock provider requires an AWS credentials secret")
        val secret = platformJson.parseToJsonElement(service.secretValue(orgId, secretId)).jsonObject
        return BedrockConverse(
            secret.str("access_key") ?: secret.str("accessKey") ?: error("Missing AWS access key"),
            secret.str("secret_key") ?: secret.str("secretKey") ?: error("Missing AWS secret key"),
            secret.str("region") ?: "us-east-1",
            secret.str("session_token") ?: secret.str("sessionToken"),
        )
    }

    private fun openInteraction(agent: Record, kind: String, tool: String, args: JsonObject, timeoutMillis: Long = 3_600_000): String {
        val existing = service.store.list("interaction", projectId = agent.projectId).firstOrNull {
            it.data.str("agent_id") == agent.id && it.data.str("tool") == tool &&
                it.data.obj("arguments") == args && it.data.str("state") == "open"
        }
        if (existing != null) return existing.id
        val id = newId("int")
        service.store.put("interaction", id, buildJsonObject {
            put("id", id); put("agent_id", agent.id); put("kind", kind); put("tool", tool); put("arguments", args)
            put("state", "open"); put("deadline_at", System.currentTimeMillis() + timeoutMillis)
        }, agent.orgId, agent.projectId)
        event(agent.projectId!!, agent.id, "interaction", jsonOf("interaction_id" to id, "kind" to kind))
        return id
    }

    private suspend fun waitForInteraction(id: String, timeoutMillis: Long = 3_600_000) {
        waitUntil(timeoutMillis, 50) {
            val state = service.store.get("interaction", id)?.data?.str("state")
            state == "resolved" || state == "expired"
        }
    }

    private fun expireInteraction(interaction: Record) {
        val data = JsonObject(interaction.data + mapOf(
            "state" to JsonPrimitive("expired"),
            "approved" to JsonPrimitive(false),
            "answer" to JsonPrimitive("deadline exceeded"),
        ))
        service.store.put("interaction", interaction.id, data, interaction.orgId, interaction.projectId)
    }

    private fun currentEnvironment(agentId: String): EnvironmentCapabilities {
        val agent = service.store.get("agent", agentId) ?: return EnvironmentCapabilities.local
        val machineId = boundMachineId(agent)
            ?: return EnvironmentCapabilities.local
        val machine = service.store.get("machine", machineId) ?: return EnvironmentCapabilities.local
        return capabilitiesOf(machine)
    }

    private fun requireCapabilities(agent: Record, required: JsonObject?) {
        val needed = parseRequiredCapabilities(required)
        val available = currentEnvironment(agent.id)
        if (!available.satisfies(needed)) {
            throw PlatformException(409, "Requested recovery or isolation capability is unavailable on the bound environment")
        }
        val machineId = boundMachineId(agent)
        val machine = machineId?.let { service.store.get("machine", it) }
        if (machine?.data?.str("source_kind") == "byo" && !service.machines.isOnline(machine.id)) {
            throw PlatformException(409, "Machine ${machine.id} is offline; live state cannot be recovered on another machine")
        }
    }

    private fun boundMachineId(agent: Record): String? =
        agent.data.str("current_machine_id")
            ?: service.store.list("binding", projectId = agent.projectId).firstOrNull { it.data.str("agent_id") == agent.id }?.data?.str("machine_id")

    private suspend fun cancelBusyHead(principal: Principal, projectId: String, agent: Record) {
        val delivered = service.store.list("input", projectId = projectId)
            .filter { it.data.str("agent_id") == agent.id && it.data.str("state") == "delivered" }
            .sortedBy { it.updatedAt }
        delivered.forEach { input ->
            val status = supervisor.status(agent.id, agent.data.str("principal")!!, input.id)?.status
            if (status != null && status !in setOf("COMPLETED", "FAILED", "CANCELLED", "DENIED", "TIMED_OUT", "UNKNOWN")) {
                cancelInput(principal, projectId, agent.id, input.id, cascade = false)
            }
        }
        cancelActiveSubagentInputs(agent)
    }

    private fun rejectStopped(agent: Record) {
        if (agent.data.str("state") == "stopped") throw PlatformException(409, "Agent is stopped")
    }

    private suspend fun inputNeedsCancel(agent: Record, input: Record): Boolean {
        val state = input.data.str("state")
        if (state in setOf("queued", "scheduled")) return true
        return inputIsActivelyExecuting(agent, input)
    }

    private suspend fun inputIsActivelyExecuting(agent: Record, input: Record): Boolean {
        if (input.data.str("state") != "delivered") return false
        val status = supervisor.status(agent.id, agent.data.str("principal") ?: return false, input.id)?.status
        if (status == null) return true
        if (status in setOf("COMPLETED", "FAILED", "CANCELLED", "DENIED", "TIMED_OUT")) return false
        if (status in setOf("UNKNOWN", "FAILED") && supervisor.audit(agent.id, agent.data.str("principal")!!, input.id) != null) {
            return false
        }
        return true
    }

    /** Cascade only when this delivered input is the agent's current turn, not a later steer still waiting. */
    private suspend fun inputIsCurrentActiveTurn(agent: Record, input: Record): Boolean {
        if (!inputIsActivelyExecuting(agent, input)) return false
        val principal = agent.data.str("principal") ?: return false
        val delivered = service.store.list("input", projectId = agent.projectId)
            .filter { it.data.str("agent_id") == agent.id && it.data.str("state") == "delivered" }
        val running = delivered.firstOrNull { candidate ->
            supervisor.status(agent.id, principal, candidate.id)?.status in setOf("RUNNING", "VERIFYING", "WAITING")
        }
        if (running != null) return running.id == input.id
        val head = delivered
            .filter { inputIsActivelyExecuting(agent, it) }
            .minByOrNull { sessions.inboxEntry(agent.id, it.id)?.position ?: Long.MAX_VALUE }
        return head?.id == input.id
    }

    private suspend fun cancelActiveSubagentInputs(parent: Record) {
        val principal = Principal("user", parent.data.str("principal")!!, parent.orgId, parent.data.str("principal"), "admin")
        service.store.list("agent", projectId = parent.projectId)
            .filter { it.data.str("parent_agent_id") == parent.id && it.data.str("state") != "stopped" }
            .forEach { child ->
                service.store.list("input", projectId = child.projectId)
                    .filter { it.data.str("agent_id") == child.id && inputNeedsCancel(child, it) }
                    .forEach { input ->
                        try {
                            cancelInput(principal, child.projectId!!, child.id, input.id, cascade = false)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            runtimeLog.warning("Failed to cancel subagent input ${input.id} on ${child.id}: ${failure.message}")
                        }
                    }
                cancelActiveSubagentInputs(child)
            }
    }

    private fun enforceBudget(orgId: String, projectId: String) {
        service.store.list("budget", orgId)
            .filter { it.data.str("scope") == "org" || it.data.str("scope_id") == projectId }
            .forEach { budget ->
                val amount = budget.data.str("amount_usd")?.toDoubleOrNull() ?: return@forEach
                val usage = budget.data.str("usage")?.toDoubleOrNull() ?: 0.0
                if (usage >= amount) throw PlatformException(402, "Budget exhausted")
            }
    }

    private fun toolEnabled(compiled: CompiledAgentConfig, name: String, default: Boolean): Boolean =
        compiled.tools[name]?.enabled ?: default

    private fun activatedTools(agent: Record): Set<String> =
        service.store.get("agent", agent.id)?.data?.arr("activated_tools")?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet()
            ?: emptySet()

    internal fun activateDeferredTools(agent: Record, names: Collection<String>) {
        if (names.isEmpty()) return
        val current = service.store.get("agent", agent.id) ?: return
        val merged = (activatedTools(current) + names).distinct()
        service.store.put(
            "agent", agent.id,
            JsonObject(current.data + ("activated_tools" to kotlinx.serialization.json.JsonArray(merged.map { JsonPrimitive(it) }))),
            current.orgId, current.projectId,
        )
    }

    private fun compiledOf(agent: Record): CompiledAgentConfig? {
        val configId = agent.data.str("config_id") ?: return null
        val config = service.store.get("config", configId) ?: return null
        return compileAgentConfig(parseConfigSource(config.data.str("source")!!, config.data.str("source_format") ?: "json"))
    }

    private fun requireAgentLink(viewer: Record, target: Record, action: String) {
        if (viewer.id == target.id) return
        if (target.data.str("parent_agent_id") == viewer.id) return
        if (viewer.data.str("parent_agent_id") == target.id) return
        val granted = service.store.listWhere(
            "agent_grant", projectId = viewer.projectId,
            equals = mapOf("viewer_agent_id" to viewer.id, "target_agent_id" to target.id),
        ).any { grant ->
            val permission = grant.data.str("permission") ?: "read_message"
            permission == "read_message" || permission == action || (action == "read" && permission == "read") ||
                (action == "message" && permission == "message")
        }
        if (!granted) throw PlatformException(403, "Only the parent-child chain or an explicit grant may $action another agent")
    }

    private suspend fun agentSummary(target: Record): JsonObject {
        val inputs = service.store.listWhere("input", projectId = target.projectId, equals = mapOf("agent_id" to target.id))
        val latest = inputs.maxByOrNull { it.updatedAt }
        val principal = target.data.str("principal")
        val status = if (latest != null && principal != null) supervisor.status(target.id, principal, latest.id) else null
        val started = target.data.long("spawned_at") ?: target.updatedAt
        val artifacts = service.store.listWhere("artifact", projectId = target.projectId, equals = mapOf("agent_id" to target.id))
            .map { jsonOf("artifact_id" to it.id, "name" to it.data.str("name")) }
        val usage = service.store.get("usage", "usage-${target.id}")?.data?.str("amount")?.toDoubleOrNull() ?: 0.0
        val error = latest?.data?.str("run_status")?.takeIf { it in setOf("FAILED", "UNKNOWN", "CANCELLED", "TIMED_OUT") }
        return jsonOf(
            "agent_id" to target.id,
            "status" to (status?.status ?: target.data.str("state") ?: latest?.data?.str("state")),
            "output" to status?.answer,
            "error" to error,
            "artifacts" to artifacts,
            "duration_ms" to (System.currentTimeMillis() - started),
            "cost" to usage,
        )
    }

    private suspend fun activeChildren(parent: Record): Int {
        val children = service.store.listWhere("agent", projectId = parent.projectId, equals = mapOf("parent_agent_id" to parent.id))
            .filter { it.data.str("state") != "stopped" }
        var active = 0
        for (child in children) {
            if (busy(child)) active++
            else {
                val unfinished = service.store.listWhere(
                    "input", projectId = child.projectId, equals = mapOf("agent_id" to child.id),
                    states = setOf("queued", "scheduled", "delivered"),
                ).any { input ->
                    val run = input.data.str("run_status")
                    input.data.str("state") != "delivered" || run == null || run !in terminalRunStatuses
                }
                if (unfinished) active++
            }
        }
        return active
    }

    private fun meter(agentId: String, stream: ModelStream): ModelStream = ModelStream { request, emit ->
        val reply = stream.stream(request, emit)
        val usage = reply.fields["usage"] as? JsonObject
        val key = meterKey(agentId, currentMeterRequest(agentId, request.sessionId))
        if (usage != null) meteredUsage.computeIfAbsent(key) { mutableListOf() }.add(usageWithEstimate(request, reply, usage))
        else meteredUsage.computeIfAbsent(key) { mutableListOf() }.add(usageWithEstimate(request, reply, null))
        reply
    }

    private fun meterKey(agentId: String, requestId: String) = "$agentId\u0000$requestId"

    private suspend fun currentMeterRequest(agentId: String, sessionId: String?): String {
        val queue = meterQueue(agentId)
        dropFinishedInboxHeads(agentId, queue)
        synchronized(queue) {
            pruneMeterQueue(agentId, queue)
        }
        val needsRebuild = synchronized(queue) { queue.isEmpty() }
        if (needsRebuild) {
            val rebuilt = rebuildMeterQueue(agentId)
            synchronized(queue) {
                if (queue.isEmpty()) rebuilt.forEach { requestId -> if (requestId !in queue) queue.addLast(requestId) }
            }
        }
        return synchronized(queue) { queue.firstOrNull() } ?: sessionId ?: agentId
    }

    private suspend fun dropFinishedInboxHeads(agentId: String, queue: ArrayDeque<String>) {
        val snapshot = synchronized(queue) { queue.toList() }
        val finished = snapshot.filter { requestId ->
            sessions.inboxEntry(agentId, requestId)?.finished == true
        }.toSet()
        if (finished.isEmpty()) return
        synchronized(queue) {
            queue.removeAll { it in finished }
        }
    }

    private fun abandonUnadmittedRequest(agentId: String, requestId: String) {
        dequeueMeterRequest(agentId, requestId)
    }

    private suspend fun enqueueMeterRequest(agentId: String, requestId: String) {
        val queue = meterQueue(agentId)
        val seeded = synchronized(queue) { queue.isEmpty() }
        if (seeded) {
            val rebuilt = rebuildMeterQueue(agentId)
            synchronized(queue) {
                rebuilt.forEach { existing -> if (existing !in queue) queue.addLast(existing) }
            }
        }
        synchronized(queue) {
            pruneMeterQueue(agentId, queue)
            if (requestId !in queue) queue.addLast(requestId)
        }
    }

    private fun dequeueMeterRequest(agentId: String, requestId: String) {
        val queue = meterQueues[agentId] ?: return
        synchronized(queue) {
            queue.remove(requestId)
            pruneMeterQueue(agentId, queue)
        }
    }

    private fun releaseMeteredUsage(agentId: String, requestId: String) {
        meteredUsage.remove(meterKey(agentId, requestId))
        dequeueMeterRequest(agentId, requestId)
    }

    private fun meterQueue(agentId: String): ArrayDeque<String> =
        meterQueues.computeIfAbsent(agentId) { ArrayDeque() }

    private fun pruneMeterQueue(agentId: String, queue: ArrayDeque<String>) {
        queue.removeAll { requestId ->
            val input = service.store.get("input", requestId)
            input == null || meterRequestFinished(input)
        }
    }

    private fun meterRequestFinished(input: Record): Boolean {
        if (input.data.bool("usage_settled") == true) return true
        if (input.data.str("state") == "canceled") return true
        if (input.data.str("run_status") in terminalRunStatuses) return true
        if (input.data.str("audit_outcome") != null) return true
        return false
    }

    private suspend fun inputFinished(agentId: String, requestId: String): Boolean {
        val input = service.store.get("input", requestId) ?: return true
        if (meterRequestFinished(input)) return true
        return sessions.inboxEntry(agentId, requestId)?.finished == true
    }

    private suspend fun rebuildMeterQueue(agentId: String): List<String> {
        val pending = service.store.listWhere(
            "input", equals = mapOf("agent_id" to agentId), states = setOf("delivered", "queued"),
        ).filter { input ->
            !meterRequestFinished(input) && sessions.inboxEntry(agentId, input.id)?.let { !it.finished } == true
        }
        return pending.map { input ->
            input.id to (sessions.inboxEntry(agentId, input.id)?.position ?: input.updatedAt)
        }.sortedBy { it.second }.map { it.first }
    }

    private fun usageWithEstimate(request: ModelRequest, reply: cc.unitmesh.autodev.ai.Message, usage: JsonObject?): JsonObject {
        val reportedTokens = usage?.str("totalTokens")?.toLongOrNull() ?: 0L
        val reportedCost = usage?.obj("cost")?.str("total")?.toDoubleOrNull() ?: 0.0
        if (reportedTokens > 0 || reportedCost > 0) return usage ?: jsonOf("totalTokens" to reportedTokens)
        val tokens = request.messages.sumOf { estimateMessageTokens(it) } + estimateTextTokens(reply.text)
        return jsonOf("input" to tokens, "output" to estimateTextTokens(reply.text), "totalTokens" to tokens, "estimated" to true)
    }

    private fun estimateTurnCost(
        agent: Record,
        requestId: String,
        prompt: String,
        answer: String?,
        consumeMetered: Boolean = true,
    ): CostEstimate {
        val compiled = compiledOf(agent)
        val model = compiled?.let { resolveModel(agent.orgId!!, it) }
        val key = meterKey(agent.id, requestId)
        val calls = if (consumeMetered) meteredUsage.remove(key).orEmpty().toList() else emptyList()
        val measured = calls.takeIf { it.isNotEmpty() }?.let(::aggregateUsage)
        val tokens = measured?.str("totalTokens")?.toIntOrNull()
            ?: (estimateTextTokens(prompt) + estimateTextTokens(answer.orEmpty()))
        val usage = measured ?: jsonOf("input" to tokens, "output" to 0, "totalTokens" to tokens)
        val catalog = model?.let { calculateCost(it, usage).str("total")?.toDoubleOrNull() } ?: 0.0
        if (catalog > 0.0) return CostEstimate(catalog, if (measured?.bool("estimated") == true) "estimate" else "catalog")
        val fallback = tokens / 1_000_000.0 * FALLBACK_USD_PER_MILLION
        return CostEstimate(fallback.coerceAtLeast(MIN_AUDITABLE_USD), "estimate")
    }

    private fun aggregateUsage(calls: List<JsonObject>): JsonObject {
        var input = 0.0
        var output = 0.0
        var cacheRead = 0.0
        var cacheWrite = 0.0
        var totalTokens = 0L
        var costTotal = 0.0
        var estimated = false
        calls.forEach { call ->
            input += call.str("input")?.toDoubleOrNull() ?: 0.0
            output += call.str("output")?.toDoubleOrNull() ?: 0.0
            cacheRead += call.str("cacheRead")?.toDoubleOrNull() ?: 0.0
            cacheWrite += call.str("cacheWrite")?.toDoubleOrNull() ?: 0.0
            totalTokens += call.str("totalTokens")?.toLongOrNull() ?: 0L
            costTotal += call.obj("cost")?.str("total")?.toDoubleOrNull() ?: 0.0
            if (call.bool("estimated") == true) estimated = true
        }
        if (totalTokens <= 0L) totalTokens = (input + output + cacheRead + cacheWrite).toLong()
        return jsonOf(
            "input" to input,
            "output" to output,
            "cacheRead" to cacheRead,
            "cacheWrite" to cacheWrite,
            "totalTokens" to totalTokens,
            "estimated" to estimated,
            "cost" to jsonOf("total" to costTotal),
        )
    }

    private fun settlementLock(requestId: String): Any =
        settlementLocks[(requestId.hashCode() and Int.MAX_VALUE) % settlementLocks.size]

    private fun settleUsage(agent: Record, requestId: String, answer: String?) {
        val lock = settlementLock(requestId)
        synchronized(lock) {
            val input = service.store.get("input", requestId) ?: return
            if (input.data.bool("usage_settled") == true) return
            val estimated = input.data.str("estimated_cost")?.toDoubleOrNull() ?: 0.0
            val actual = estimateTurnCost(agent, requestId, input.data.str("text").orEmpty(), answer)
            val delta = actual.amount - estimated
            if (delta != 0.0) recordUsage(agent.orgId!!, agent.projectId!!, agent.id, delta, actual.source, requestId)
            mergeInput(requestId, mapOf(
                "usage_settled" to JsonPrimitive(true),
                "actual_cost" to JsonPrimitive(actual.amount.toString()),
                "cost_source" to JsonPrimitive(actual.source),
            ))
            dequeueMeterRequest(agent.id, requestId)
        }
    }

    private data class CostEstimate(val amount: Double, val source: String)

    internal fun currentSnapshot(agent: Record): RunSnapshot {
        val compiled = compiledOf(agent) ?: return snapshotOf(agent.data.str("config_id").orEmpty(), CompiledAgentConfig(
            instruction = "unknown", provider = "local", model = "unknown", tools = emptyMap(),
            mcp = JsonObject(emptyMap()), machines = emptyList(), skills = emptyList(),
            memoryStores = emptyList(), subagents = JsonObject(emptyMap()), customTools = emptyMap(),
            source = JsonObject(emptyMap()),
        ), runtimeSchemaVersion)
        return snapshotOf(agent.data.str("config_id").orEmpty(), compiled, runtimeSchemaVersion)
    }

    private suspend fun rejectIncompatibleConfigChange(agent: Record, next: RunSnapshot) {
        val pending = pendingRunSnapshots(agent)
        if (pending.isEmpty()) return
        pending.forEach { expected ->
            try {
                requireCompatible(expected, next)
            } catch (failure: PlatformException) {
                throw PlatformException(
                    409,
                    "Cannot change to an incompatible config while a run is in flight or inputs are queued or scheduled",
                    failure.details,
                )
            }
        }
    }

    private suspend fun pendingRunSnapshots(agent: Record): List<RunSnapshot> {
        val snapshots = ArrayList<RunSnapshot>()
        val inputs = service.store.listWhere(
            "input", projectId = agent.projectId, equals = mapOf("agent_id" to agent.id),
        )
        var pending = busy(agent)
        inputs.forEach { input ->
            if (!inputBlocksConfigChange(agent, input)) return@forEach
            pending = true
            RunSnapshot.from(input.data)?.let { snapshots += it }
        }
        if (pending) RunSnapshot.from(agent.data)?.let { snapshots += it }
        return snapshots.distinct()
    }

    /**
     * Queued and scheduled inputs stay pending. A delivered input is pending only while
     * it is still in flight: reconciled UNKNOWN/FAILED heads and terminal supervisor
     * states such as DENIED or TIMED_OUT must not keep blocking changeConfig.
     */
    private suspend fun inputBlocksConfigChange(agent: Record, input: Record): Boolean {
        val state = input.data.str("state")
        if (state == "queued" || state == "scheduled") return true
        if (state != "delivered") return false
        if (inputWasReconciled(agent, input)) return false
        val live = supervisorRunStatus(agent, input)
        val persisted = input.data.str("run_status")
        // Prefer the supervisor checkpoint when it exists; the persisted snapshot can lag.
        val status = live ?: persisted
        return status !in terminalRunStatuses
    }

    private suspend fun supervisorRunStatus(agent: Record, input: Record): String? {
        val principal = agent.data.str("principal") ?: return null
        return supervisor.status(agent.id, principal, input.id)?.status
    }

    private suspend fun inputWasReconciled(agent: Record, input: Record): Boolean {
        if (input.data.str("audit_outcome") != null) return true
        val principal = agent.data.str("principal") ?: return false
        return supervisor.audit(agent.id, principal, input.id) != null
    }

    internal fun requireRunCompatible(agent: Record, input: Record? = null) {
        val current = currentSnapshot(agent)
        val expected = input?.let { RunSnapshot.from(it.data) } ?: RunSnapshot.from(agent.data)
        if (expected == null) {
            // Legacy sessions created before snapshots are backfilled once, then checked on later resumes.
            service.store.update("agent", agent.id) { record -> JsonObject(record.data + current.toJson()) }
            return
        }
        requireCompatible(expected, current)
    }

    private fun machineListedOnline(machine: Record): Boolean {
        val kind = machine.data.str("source_kind")
        return kind == "local" || kind == "container" || service.machines.isOnline(machine.id)
    }

    private fun isIncompatibleRun(failure: PlatformException): Boolean =
        failure.details?.containsKey("expected_runtime_schema_version") == true ||
            failure.message.orEmpty().contains("incompatible", ignoreCase = true)

    private suspend fun refuseIncompatibleRuns() {
        service.store.listWhere("input", states = setOf("delivered")).forEach { input ->
            if (input.data.str("run_status") in terminalRunStatuses) return@forEach
            val agent = service.store.get("agent", input.data.str("agent_id") ?: return@forEach) ?: return@forEach
            val principal = agent.data.str("principal") ?: return@forEach
            val status = supervisor.status(agent.id, principal, input.id)?.status
            if (status in terminalRunStatuses) return@forEach
            try {
                requireRunCompatible(agent, input)
            } catch (failure: PlatformException) {
                if (failure.status != 409) throw failure
                mergeInput(input.id, mapOf(
                    "compatibility_error" to JsonPrimitive(failure.message ?: "incompatible runtime"),
                    "run_status" to JsonPrimitive("FAILED"),
                    "state" to JsonPrimitive("failed"),
                ) + (failure.details ?: JsonObject(emptyMap())))
                runCatching { supervisor.cancel(agent.id, agent.data.str("principal") ?: return@forEach, input.id) }
            }
        }
    }

    override fun close() {
        containers.close()
        sessions.close()
        invocations.close()
    }

    private suspend fun <T> withAgentAdmissionLock(agentId: String, block: suspend () -> T): T =
        agentAdmissionLocks.computeIfAbsent(agentId) { Mutex() }.withLock { block() }

    private data class SubmitAdmission(
        val agent: Record,
        val modeName: String,
        val scheduled: Boolean,
        val state: String,
        val duplicate: JsonObject?,
    )

    private companion object {
        val runtimeLog: Logger = Logger.getLogger("cc.unitmesh.autodev.platform.PlatformRuntime")
        const val MAX_AGENT_COMMAND_OUTPUT = 16_384
        const val FALLBACK_USD_PER_MILLION = 1.0
        const val MIN_AUDITABLE_USD = 0.000001
        val terminalRunStatuses = setOf("COMPLETED", "FAILED", "CANCELLED", "DENIED", "TIMED_OUT")
    }
}
