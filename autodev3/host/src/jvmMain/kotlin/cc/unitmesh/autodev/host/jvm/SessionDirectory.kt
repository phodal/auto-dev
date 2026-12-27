package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.session.CURRENT_SESSION_VERSION
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.session.assertValidSessionId
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest

private fun syncWrite(path: Path, text: String) {
    FileChannel.open(path, CREATE, WRITE, APPEND, NOFOLLOW_LINKS).use { channel ->
        val bytes = ByteBuffer.wrap(text.encodeToByteArray())
        while (bytes.hasRemaining()) channel.write(bytes)
        channel.force(true)
    }
}

private fun publish(path: Path, value: JsonObject) {
    val temp = Files.createTempFile(path.parent, ".record-", ".partial")
    try {
        syncWrite(temp, value.toString())
        Files.move(temp, path, ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(temp)
    }
}

private fun load(path: Path): JsonObject = Files.newInputStream(path, NOFOLLOW_LINKS).use {
    Json.parseToJsonElement(it.readBytes().decodeToString(throwOnInvalidSequence = true)).jsonObject
}

/**
 * The session directory belongs to the trusted host and lives outside the model's file workspace.
 * Hold an exclusive OS lock for the lifetime of its tree and receipt store.
 */
class SessionDirectory private constructor(
    val binding: ExecutionBinding, private val directory: Path, private val channel: FileChannel
) : AutoCloseable {
    companion object {
        fun open(home: Path, binding: ExecutionBinding): SessionDirectory {
            assertValidSessionId(binding.sessionId)
            val workspace = Path.of(binding.workspace).toRealPath()
            require(!home.toAbsolutePath().normalize().startsWith(workspace)) {
                "Session storage must be outside the execution workspace"
            }
            val storage = Files.createDirectories(home).toRealPath()
            require(!storage.startsWith(workspace)) { "Session storage must be outside the execution workspace" }
            val dir = storage.resolve(binding.sessionId)
            val created = Files.notExists(dir, NOFOLLOW_LINKS)
            if (created) Files.createDirectory(dir)
            require(Files.isDirectory(dir, NOFOLLOW_LINKS) && (created ||
                Files.isRegularFile(dir.resolve("binding.json"), NOFOLLOW_LINKS))) { "Invalid session directory" }
            if (created && "posix" in dir.fileSystem.supportedFileAttributeViews()) {
                Files.setPosixFilePermissions(dir, setOf(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE
                ))
            }
            val lock = FileChannel.open(dir.resolve(".writer"), CREATE, WRITE, NOFOLLOW_LINKS)
            try {
                checkNotNull(lock.tryLock()) { "Session already has an active writer" }
                return SessionDirectory(binding, dir, lock)
            } catch (e: Throwable) {
                lock.close()
                throw e
            }
        }
    }

    private val log = directory.resolve("session.jsonl")
    val manager: SessionManager
    val receipts: ReceiptStore

    init {
        val scope = directory.resolve("binding.json")
        val expected = buildJsonObject {
            put("principal", binding.principal)
            put("sessionId", binding.sessionId)
            put("target", binding.target)
            put("workspace", binding.workspace)
        }
        if (Files.notExists(scope, NOFOLLOW_LINKS)) {
            check(Files.notExists(log, NOFOLLOW_LINKS)) { "Existing session has no binding" }
            publish(scope, expected)
        }
        require(load(scope) == expected) { "Session belongs to a different principal or execution target" }
        val records = if (Files.exists(log, NOFOLLOW_LINKS)) {
            Files.newInputStream(log, NOFOLLOW_LINKS).bufferedReader().useLines { lines ->
                lines.filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }.toList()
            }.also {
                val header = it.firstOrNull()
                require(header?.string("type") == "session" && header.string("id") == binding.sessionId &&
                    header.string("cwd") == binding.workspace && header.string("version") == CURRENT_SESSION_VERSION.toString()) {
                    "Invalid or incompatible session header"
                }
                require(it.map { entry -> entry.string("id") }.toSet().size == it.size) { "Duplicate session entry id" }
            }
        } else emptyList()
        manager = SessionManager.inMemory(binding.workspace, binding.sessionId, records)
        if (records.isEmpty()) publish(log, manager.header)
        // Prefix records with a newline. Even a valid final record without a trailing newline remains readable.
        manager.attachJournal { entry ->
            check(channel.isOpen) { "Session is closed" }
            syncWrite(log, "\n$entry")
        }
        receipts = FileReceipts(directory, channel)
    }

    override fun close() = channel.close()
}

private fun fingerprint(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString()

private fun canonical(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(value.map(::canonical))
    else -> value
}

private fun OperationKey.id() = fingerprint(JsonArray(listOf(session, attemptId, callId).map(::JsonPrimitive)).toString())

private fun Operation.signature() = fingerprint(buildJsonObject {
    put("id", key.id())
    put("principal", binding.principal)
    put("target", binding.target)
    put("workspace", binding.workspace)
    put("tool", toolName)
    put("version", version)
    put("effect", effect.name)
    put("arguments", canonical(arguments))
}.toString())

/** Write intent and completion separately. A crash in between is observable after restart. */
private class FileReceipts(private val root: Path, private val owner: FileChannel) : ReceiptStore {
    private fun file(operation: Operation, kind: String) = root.resolve("${operation.key.id()}.$kind.json")

    private fun previous(operation: Operation): Receipt {
        check(owner.isOpen) { "Session is closed" }
        val intent = file(operation, "intent")
        val result = file(operation, "result")
        if (Files.notExists(intent, NOFOLLOW_LINKS)) {
            check(Files.notExists(result, NOFOLLOW_LINKS)) { "Receipt is missing its intent" }
            return Receipt.Missing
        }
        if (load(intent).string("signature") != operation.signature()) return Receipt.Conflict
        if (Files.notExists(result, NOFOLLOW_LINKS)) return Receipt.Unknown
        return Receipt.Completed(ToolResult(load(result)))
    }

    override suspend fun lookup(operation: Operation) = withContext(Dispatchers.IO) {
        synchronized(this@FileReceipts) { previous(operation) }
    }

    override suspend fun claim(operation: Operation) = withContext(Dispatchers.IO) {
        synchronized(this@FileReceipts) {
            val state = previous(operation)
            if (state == Receipt.Missing) publish(file(operation, "intent"), buildJsonObject {
                put("attempt", operation.key.attemptId)
                put("call", operation.key.callId)
                put("tool", operation.toolName)
                put("signature", operation.signature())
            })
            state
        }
    }

    override suspend fun complete(operation: Operation, result: ToolResult): Unit = withContext(Dispatchers.IO) {
        synchronized(this@FileReceipts) {
            check(previous(operation) == Receipt.Unknown) { "No matching outstanding operation" }
            publish(file(operation, "result"), result.fields)
        }
    }
}
