package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.coding.tools.DirectoryEntry
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.jvm.JvmFileOperations
import cc.unitmesh.autodev.host.jvm.JvmProcessOperations
import cc.unitmesh.autodev.host.jvm.JvmSearchOperations
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.Base64
import java.util.logging.Logger

class LocalMachineEnv(override val target: String, root: Path, allowShell: Boolean) : ExecutionEnv {
    override val files: FileOperations = JvmFileOperations(root)
    override val search: SearchOperations = JvmSearchOperations(root)
    override val process: ProcessOperations? = if (allowShell) JvmProcessOperations(root) else null
    override val capabilities: EnvironmentCapabilities = EnvironmentCapabilities.local
}

class DaemonMachineEnv(
    override val target: String,
    private val machineId: String,
    private val hub: MachineHub,
    allowShell: Boolean,
    private val sessionId: String? = null,
    private val agentId: String? = null,
) : ExecutionEnv {
    override val files = object : FileOperations {
        override suspend fun read(path: String, context: OperationContext) =
            call("files.read", buildJsonObject { put("path", path) }).str("content").orEmpty()
        override suspend fun readBytes(path: String, context: OperationContext) =
            Base64.getDecoder().decode(call("files.readBytes", buildJsonObject { put("path", path) }).str("content").orEmpty())
        override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
            context.checkActive()
            call("files.write", buildJsonObject { put("path", path); put("content", content); expectedContent?.let { put("expected", it) } })
        }
    }
    override val search = object : SearchOperations {
        override suspend fun list(path: String, context: OperationContext) =
            call("search.list", buildJsonObject { put("path", path) })["entries"]!!.jsonArray.map {
                val entry = it.jsonObject
                DirectoryEntry(entry.str("name").orEmpty(), entry.bool("isDirectory") == true || entry.bool("directory") == true)
            }
        override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) =
            call("search.find", buildJsonObject { put("path", path); put("pattern", pattern); put("maxResults", maxResults) })["paths"]!!
                .jsonArray.map { it.jsonPrimitive.content }
        override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext) =
            call("search.grep", buildJsonObject {
                put("path", path); put("pattern", query.pattern); put("maxResults", maxResults)
                query.glob?.let { put("glob", it) }
                put("ignoreCase", query.ignoreCase)
                put("literal", query.literal)
                put("contextLines", query.contextLines)
            })["lines"]!!.jsonArray.map {
                val line = it.jsonObject
                GrepLine(line.str("path").orEmpty(), line.int("lineNumber") ?: line.int("line") ?: 0, line.str("text").orEmpty(), line.bool("isMatch") != false)
            }
    }
    override val capabilities: EnvironmentCapabilities = EnvironmentCapabilities.remote
    override val process = if (!allowShell) null else ProcessOperations { command, timeout, context, emit ->
        val invocationId = newId("prc")
        try {
            val result = call(
                "process.run",
                buildJsonObject {
                    put("command", command)
                    put("callId", context.callId)
                    put("invocationId", invocationId)
                    timeout?.let { put("timeout", it) }
                },
                300_000,
            )
            if (context.signal.aborted) {
                cancelRemoteProcess(invocationId)
            }
            emit(result.str("output").orEmpty())
            result.int("exitCode")
        } catch (cancelled: CancellationException) {
            cancelRemoteProcess(invocationId)
            throw cancelled
        }
    }

    private suspend fun cancelRemoteProcess(invocationId: String) {
        withContext(NonCancellable) {
            try {
                call("process.cancel", buildJsonObject { put("invocationId", invocationId); put("callId", invocationId) }, 5_000)
            } catch (timeout: TimeoutCancellationException) {
                remoteLog.warning("Remote process cancel timed out for $invocationId: ${timeout.message}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                remoteLog.warning("Remote process cancel failed for $invocationId: ${failure.message}")
            }
        }
    }

    private suspend fun call(kind: String, payload: JsonObject, timeout: Long = 60_000): JsonObject {
        if (!hub.isOnline(machineId)) throw IllegalStateException("Machine $machineId is offline")
        val body = buildJsonObject {
            payload.forEach { (key, value) -> put(key, value) }
            sessionId?.let { put("sessionId", it) }
            agentId?.let { put("agentId", it) }
        }
        val result = hub.call(machineId, kind, body, timeout)
        if (result.bool("ok") == false) throw IllegalStateException(result.str("error") ?: "Machine call failed")
        return result
    }

    private companion object {
        val remoteLog: Logger = Logger.getLogger("cc.unitmesh.autodev.platform.DaemonMachineEnv")
    }
}

class LiveMachineEnv(
    override val target: String,
    private val resolve: () -> ExecutionEnv,
) : ExecutionEnv {
    override val files = object : FileOperations {
        override suspend fun read(path: String, context: OperationContext) = resolve().files.read(path, context)
        override suspend fun readBytes(path: String, context: OperationContext) = resolve().files.readBytes(path, context)
        override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) =
            resolve().files.write(path, content, expectedContent, context)
    }
    override val search = object : SearchOperations {
        override suspend fun list(path: String, context: OperationContext) = resolve().search.list(path, context)
        override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) =
            resolve().search.find(path, pattern, maxResults, context)
        override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext) =
            resolve().search.grep(path, query, maxResults, context)
    }
    override val process = resolve().process?.let {
        ProcessOperations { command, timeout, context, emit ->
            val process = resolve().process ?: throw IllegalStateException("Shell is disabled")
            process.run(command, timeout, context, emit)
        }
    }
    override val capabilities: EnvironmentCapabilities get() = resolve().capabilities
}

fun interface MachineEnvFactory {
    suspend fun create(binding: ExecutionBinding, machine: Record, allowShell: Boolean): ExecutionEnv
}
