package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.coding.session.CURRENT_SESSION_VERSION
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.session.assertValidSessionId
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlin.time.Instant

private fun syncWrite(path: Path, text: String, expectedSize: Long = 0L): Long {
    FileChannel.open(path, WRITE, APPEND, NOFOLLOW_LINKS).use { channel ->
        check(channel.size() == expectedSize) { "Session file changed since last write" }
        val bytes = ByteBuffer.wrap(text.encodeToByteArray(throwOnInvalidSequence = true))
        while (bytes.hasRemaining()) channel.write(bytes)
        channel.force(true)
        return expectedSize + bytes.position()
    }
}

private fun publish(path: Path, value: JsonObject) {
    val temp = Files.createTempFile(path.parent, ".record-", ".partial")
    try {
        syncWrite(temp, value.toString())
        // Publish once. ATOMIC_MOVE may replace an existing intent or result.
        Files.createLink(path, temp)
    } finally {
        Files.deleteIfExists(temp)
    }
}

private data class JournalPrefix(val sha256: String, val repaired: Boolean)

// Hash raw bytes, including the original separators. Pi only terminates a pending final line.
private fun journalPrefix(log: Path, bytes: Long, size: Long): JournalPrefix {
    val digest = MessageDigest.getInstance("SHA-256")
    return Files.newInputStream(log, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = bytes
        var last = -1
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            require(count > 0) { "Journal is shorter than the selected revision" }
            digest.update(buffer, 0, count)
            last = buffer[count - 1].toInt()
            remaining -= count
        }
        val repaired = size - bytes == 1L && last != '\n'.code && input.read() == '\n'.code
        check(Files.size(log) == size) { "Journal changed" }
        JournalPrefix(digest.digest().toHexString(), repaired)
    }
}

private fun saveSelection(path: Path, session: String, bytes: Long, sha256: String, id: String?) {
    val temp = Files.createTempFile(path.parent, ".branch-", ".partial")
    try {
        syncWrite(temp, buildJsonObject {
            put("sessionId", session)
            put("bytes", bytes)
            put("sha256", sha256)
            put("leafId", JsonPrimitive(id))
        }.toString())
        Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}

private fun reader(path: Path): InputStreamReader {
    require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid session file: ${path.fileName}" }
    return InputStreamReader(Files.newInputStream(path, NOFOLLOW_LINKS), Charsets.UTF_8.newDecoder())
}

// The JSON tree reader can retain arbitrary unquoted tokens as primitives.
private val literal = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

private fun validLiterals(value: JsonElement): Boolean = when (value) {
    is JsonPrimitive -> value.isString || literal.matches(value.content)
    is JsonArray -> value.all(::validLiterals)
    is JsonObject -> value.values.all(::validLiterals)
}

private fun parseRecord(text: String) = Json.parseToJsonElement(text).jsonObject.also {
    require(validLiterals(it)) { "Invalid JSON literal in session file" }
}

private fun load(path: Path) = reader(path).use { parseRecord(it.readText()) }

private fun JsonObject.requiredText(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) {
        "Missing or invalid $key"
    }

private fun validateMessage(fields: JsonObject) {
    val role = fields.requiredText("role")
    val content = fields["content"]
    // Host-only messages (e.g. bashExecution) can carry their own payload instead.
    if (content == null && !Message(fields).isModelMessage && role != "custom") return
    if (content is JsonPrimitive && content.isString) return
    require(content is JsonArray) { "Invalid message content" }
    for (block in content) {
        require(block is JsonObject) { "Invalid message block" }
        when (block.requiredText("type")) {
            "text" -> require((block["text"] as? JsonPrimitive)?.isString == true) { "Invalid text block" }
            "toolCall" -> {
                block.requiredText("id")
                block.requiredText("name")
                require(block["arguments"] is JsonObject) { "Invalid tool arguments" }
            }
        }
    }
}

private fun JsonObject.validateEntry(sessionId: String, known: (String) -> Boolean): String {
    val id = requiredText("id")
    require(id != sessionId && !known(id)) { "Duplicate session entry id" }
    // Only parentId is a tree edge. A compaction may retain itself, for example.
    require(this["parentId"] == JsonNull || known(requiredText("parentId"))) { "Invalid session parent" }
    when (requiredText("type")) {
        "session" -> throw IllegalArgumentException("Unexpected session header")
        "message" -> validateMessage(requireNotNull(this["message"] as? JsonObject) { "Invalid message" })
    }
    return id
}

private fun readSession(path: Path, binding: ExecutionBinding) = reader(path).useLines { lines ->
    val ids = mutableSetOf<String>()
    val records = mutableListOf<JsonObject>()
    for (line in lines) {
        if (line.isEmpty()) continue
        val record = parseRecord(line)
        if (records.isEmpty()) {
            require(record.requiredText("type") == "session" && record.requiredText("id") == binding.sessionId &&
                record.requiredText("cwd") == binding.workspace && record["version"] == JsonPrimitive(CURRENT_SESSION_VERSION) &&
                Instant.parseOrNull(record.requiredText("timestamp")) != null) { "Invalid or incompatible session header" }
        } else {
            ids.add(record.validateEntry(binding.sessionId, ids::contains))
        }
        records.add(record)
    }
    require(records.isNotEmpty()) { "Missing session header" }
    records
}

private fun sessionPath(home: Path, binding: ExecutionBinding): Path {
    val workspace = Path.of(binding.workspace).toRealPath()
    val requested = home.toAbsolutePath().normalize()
    require(!requested.startsWith(workspace)) { "Session storage must be outside the execution workspace" }
    // Resolve existing aliases first (including /var on macOS). Never create missing descendants under the workspace.
    var ancestor = requested
    while (Files.notExists(ancestor, NOFOLLOW_LINKS)) ancestor = requireNotNull(ancestor.parent)
    val real = ancestor.toRealPath()
    require(!real.startsWith(workspace) && Files.isDirectory(real, NOFOLLOW_LINKS)) {
        "Invalid session storage path"
    }
    val storage = real.resolve(ancestor.relativize(requested))
    Files.createDirectories(storage)
    require(storage.toRealPath() == storage) { "Session storage changed during creation" }
    return storage.resolve(binding.sessionId)
}

/**
 * The session directory belongs to the trusted host and lives outside the model's file workspace.
 * Hold an exclusive OS lock for the lifetime of its tree and receipt store.
 */
class SessionDirectory private constructor(
    val binding: ExecutionBinding, private val directory: Path, private val channel: FileChannel, created: Boolean
) : AutoCloseable {
    companion object {
        fun open(home: Path, binding: ExecutionBinding, createIfMissing: Boolean = true): SessionDirectory {
            assertValidSessionId(binding.sessionId)
            val dir = sessionPath(home, binding)
            val created = Files.notExists(dir, NOFOLLOW_LINKS)
            if (created) {
                require(createIfMissing) { "Session not found" }
                if ("posix" in dir.fileSystem.supportedFileAttributeViews()) {
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                } else Files.createDirectory(dir)
            } else {
                require(Files.isDirectory(dir, NOFOLLOW_LINKS) && !Files.isSameFile(dir, Path.of(binding.workspace)) &&
                    Files.isRegularFile(dir.resolve("binding.json"), NOFOLLOW_LINKS) &&
                    Files.isRegularFile(dir.resolve("session.jsonl"), NOFOLLOW_LINKS)) { "Invalid session directory" }
            }
            val lock = FileChannel.open(dir.resolve(".writer"), CREATE, WRITE, NOFOLLOW_LINKS)
            try {
                checkNotNull(lock.tryLock()) { "Session already has an active writer" }
                return SessionDirectory(binding, dir.toRealPath(), lock, created)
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
        if (created) publish(scope, expected)
        else require(load(scope) == expected) { "Session belongs to a different principal or execution target" }
        val records = if (created) emptyList() else readSession(log, binding)
        manager = SessionManager.inMemory(binding.workspace, binding.sessionId, records)
        if (created) publish(log, manager.header)
        var logSize = Files.size(log)
        val selection = directory.resolve("selection.json")
        if (!Files.notExists(selection, NOFOLLOW_LINKS)) {
            val selected = load(selection)
            require(selected.requiredText("sessionId") == binding.sessionId) { "Wrong session selection" }
            val savedSize = selected.getValue("bytes").jsonPrimitive.long
            require(savedSize in 1..logSize) { "Journal is shorter than the selected revision" }
            // Legacy selections have no proof of the prefix, so keep their exact-size rule.
            val repaired = if ("sha256" in selected) {
                val prefix = journalPrefix(log, savedSize, logSize)
                require(prefix.sha256 == selected.requiredText("sha256")) { "Selected journal revision changed" }
                prefix.repaired
            } else false
            // Every real append durably records its own parent and supersedes the selection.
            if (savedSize == logSize || repaired) {
                if (selected["leafId"] == JsonNull) manager.resetLeaf()
                else manager.branch(selected.requiredText("leafId"))
            }
        }
        // Prefix records with a newline. Even a valid final record without a trailing newline remains readable.
        manager.attachJournal(select = { leaf ->
            synchronized(channel) {
                check(channel.isOpen && directory.toRealPath() == directory) { "Session closed or moved" }
                check(Files.isRegularFile(log, NOFOLLOW_LINKS) && Files.size(log) == logSize) { "Journal changed" }
                val prefix = journalPrefix(log, logSize, logSize)
                saveSelection(selection, binding.sessionId, logSize, prefix.sha256, leaf)
            }
        }) { entry ->
            synchronized(channel) {
                check(channel.isOpen && directory.toRealPath() == directory) { "Session closed or moved" }
                entry.validateEntry(binding.sessionId) { manager.getEntry(it) != null }
                logSize = syncWrite(log, "\n$entry", logSize)
            }
        }
        receipts = FileReceipts(directory, channel, binding)
    }

    override fun close() = synchronized(channel) { channel.close() }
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
private class FileReceipts(
    private val root: Path, private val owner: FileChannel, private val binding: ExecutionBinding
) : ReceiptStore {
    private fun file(operation: Operation, kind: String) = root.resolve("${operation.key.id()}.$kind.json")

    private fun intentFor(operation: Operation) = buildJsonObject {
        put("attempt", operation.key.attemptId)
        put("call", operation.key.callId)
        put("tool", operation.toolName)
        put("signature", operation.signature())
    }

    private fun previous(operation: Operation): Receipt {
        check(owner.isOpen && root.toRealPath() == root) { "Session closed or moved" }
        require(operation.binding == binding) { "Operation belongs to a different execution scope" }
        val intent = file(operation, "intent")
        val result = file(operation, "result")
        if (Files.notExists(intent, NOFOLLOW_LINKS)) {
            check(Files.notExists(result, NOFOLLOW_LINKS)) { "Receipt is missing its intent" }
            return Receipt.Missing
        }
        if (load(intent) != intentFor(operation)) return Receipt.Conflict
        if (Files.notExists(result, NOFOLLOW_LINKS)) return Receipt.Unknown
        return Receipt.Completed(ToolResult(load(result)))
    }

    override suspend fun lookup(operation: Operation) = withContext(Dispatchers.IO) {
        synchronized(owner) { previous(operation) }
    }

    override suspend fun claim(operation: Operation) = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(owner) {
            val state = previous(operation)
            if (state == Receipt.Missing) publish(file(operation, "intent"), intentFor(operation))
            state
        }
    }

    override suspend fun complete(operation: Operation, result: ToolResult): Unit = withContext(Dispatchers.IO) {
        synchronized(owner) {
            check(previous(operation) == Receipt.Unknown) { "No matching outstanding operation" }
            publish(file(operation, "result"), result.fields)
        }
    }

    override suspend fun release(operation: Operation): Unit = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(owner) {
            check(previous(operation) == Receipt.Unknown) { "No matching outstanding operation" }
            val intent = file(operation, "intent")
            val result = file(operation, "result")
            check(Files.notExists(result, NOFOLLOW_LINKS)) { "No matching outstanding operation" }
            check(Files.isRegularFile(intent, NOFOLLOW_LINKS)) { "No matching outstanding operation" }
            Files.delete(intent)
            check(Files.notExists(intent, NOFOLLOW_LINKS) && Files.notExists(result, NOFOLLOW_LINKS)) {
                "Receipt intent was not released"
            }
        }
    }
}
