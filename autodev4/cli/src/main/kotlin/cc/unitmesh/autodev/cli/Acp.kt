@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.StopReason as ModelStop
import cc.unitmesh.autodev.host.jvm.LocalCodingAgent
import com.agentclientprotocol.agent.*
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.acpFail
import com.agentclientprotocol.protocol.jsonRpcInvalidParams
import com.agentclientprotocol.transport.StdioTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/** Plain text plus inert resource references. Never dereference a URI supplied by the client. */
private fun promptText(blocks: List<ContentBlock>): String = blocks.joinToString("\n") {
    when (it) {
        is ContentBlock.Text -> it.text
        is ContentBlock.ResourceLink -> label("acpLink") + " " + it.name + " " + it.uri
        else -> jsonRpcInvalidParams(label("acpPrompt"))
    }
}.takeIf { it.isNotBlank() } ?: jsonRpcInvalidParams(label("acpPrompt"))

private class AcpSession(
    private val local: LocalCodingAgent,
    private val updates: AcpUpdates,
    private val release: (AcpSession) -> Unit
) : AgentSession {
    val host get() = local.runtime
    override val sessionId = SessionId(local.sessionId)
    private val lifecycle = Mutex()
    private var closed = false
    private val running = AtomicReference<Job?>()

    override suspend fun replayHistory() {
        try {
            updates.replay(local.conversation())
        } catch (failure: Throwable) {
            withContext(NonCancellable) { shutdown() }
            throw failure
        }
    }

    override suspend fun prompt(content: List<ContentBlock>, _meta: JsonElement?): Flow<Event> = flow {
        val text = promptText(content)
        val job = currentCoroutineContext().job
        lifecycle.withLock {
            if (closed) acpFail(label("acpClosed"))
            if (!running.compareAndSet(null, job)) acpFail(label("acpBusy"))
        }
        val unsubscribe = local.runtime.subscribe { event, _ -> updates.event(event) }
        try {
            // One session prompt can span several agent_end events, including retries.
            val result = withContext(Dispatchers.IO) { local.prompt(text) }
            val last = result.messages.lastOrNull { it.role == "assistant" }
            val reason = if (result.aborted) StopReason.CANCELLED else when (last?.stopReason) {
                ModelStop.STOP -> StopReason.END_TURN
                ModelStop.LENGTH -> StopReason.MAX_TOKENS
                ModelStop.ABORTED -> StopReason.CANCELLED
                else -> acpFail(label("incomplete"))
            }
            emit(Event.PromptResponseEvent(PromptResponse(reason)))
        } finally {
            unsubscribe()
            updates.reset()
            running.compareAndSet(job, null)
        }
    }

    override suspend fun cancel() {
        // SDK v1 also cancels the prompt job, including an unanswered permission request.
        val observed = local.runtime.attempts.value ?: return
        local.runtime.stop(observed)
    }

    override suspend fun close(_meta: JsonElement?): CloseSessionResponse {
        shutdown()
        return CloseSessionResponse()
    }

    suspend fun shutdown() = withContext(NonCancellable) {
        lifecycle.withLock {
            if (!closed) {
                closed = true
                this@AcpSession.cancel()
                running.get()?.cancelAndJoin()
                try { local.close() } finally { release(this@AcpSession) }
            }
        }
    }
}

private class AcpHost(
    private val cli: Arguments, private val model: Model, private val options: JsonObject,
    private val limits: CompactionLimits,
) : AgentSupport, CliShutdownTarget {
    private val root = cli.root.toRealPath()
    private val initialized = AtomicBoolean(false)
    private val sessions = ConcurrentHashMap<SessionId, AcpSession>()

    override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
        initialized.set(true)
        return AgentInfo(
            capabilities = AgentCapabilities(
                loadSession = true,
                sessionCapabilities = SessionCapabilities(close = SessionCloseCapabilities())
            ),
            implementation = Implementation("autodev3", "3.0.0-SNAPSHOT", "AutoDev 3")
        )
    }

    override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession =
        open(SessionId(Uuid.generateV7().toString()), sessionParameters, create = true)

    override suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession =
        open(sessionId, sessionParameters, create = false)

    private suspend fun open(id: SessionId, params: SessionCreationParameters, create: Boolean): AgentSession {
        if (!initialized.get()) acpFail(label("acpInitialize"))
        if (params.mcpServers.isNotEmpty() || !params.additionalDirectories.isNullOrEmpty() ||
            params.configOptions.isNotEmpty()) jsonRpcInvalidParams(label("acpUnsupported"))
        val requested = runCatching { Path.of(params.cwd).takeIf { it.isAbsolute }?.toRealPath() }.getOrNull()
        if (requested != root) jsonRpcInvalidParams(label("acpWorkspace"))
        if (sessions.containsKey(id)) acpFail(label("acpBusy"))
        val updates = AcpUpdates()
        val local = try {
            cli.openAgent(root, id.value, model, options, authorizer = updates, create = create, limits = limits)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            acpFail(label("acpSession"))
        }
        val session = AcpSession(local, updates) { sessions.remove(id, it) }
        if (sessions.putIfAbsent(id, session) != null) {
            local.close()
            acpFail(label("acpBusy"))
        }
        return session
    }

    suspend fun shutdown() {
        for (session in sessions.values.toList()) session.shutdown()
    }

    override fun liveHosts() = sessions.values.map { it.host }

    override fun closeForShutdown() {
        runBlocking { shutdown() }
    }
}

internal suspend fun serveAcp(
    args: Arguments, model: Model, options: JsonObject, limits: CompactionLimits,
    input: InputStream, out: PrintStream, shutdown: CliShutdown,
) = supervisorScope {
    val host = AcpHost(args, model, options, limits)
    shutdown.hold(host).use {
        val transport = StdioTransport(
            this, Dispatchers.IO,
            input = flow {
                val source = input.bufferedReader(Charsets.UTF_8)
                while (true) emit(source.readLine() ?: break)
            },
            output = { frame ->
                out.write((frame + "\n").encodeToByteArray())
                out.flush()
                check(!out.checkError()) { "ACP output closed" }
            }
        )
        val protocol = Protocol(this, transport)
        Agent(protocol, host)
        try {
            protocol.start()
            transport.state.first { it == Transport.State.CLOSED }
        } finally {
            protocol.close()
            coroutineContext.cancelChildren()
            withContext(NonCancellable) { host.shutdown() }
        }
    }
}
