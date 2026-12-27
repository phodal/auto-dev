package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.session.assertValidSessionId
import cc.unitmesh.autodev.durable.DEFAULT_LEASE_TTL_MILLIS
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal fun sqliteDatabase(home: Path, binding: ExecutionBinding): Path {
    val workspace = Path.of(binding.workspace).toRealPath()
    val requested = home.toAbsolutePath().normalize()
    require(!requested.startsWith(workspace)) { "Session storage must be outside the execution workspace" }
    var ancestor = requested
    while (Files.notExists(ancestor, NOFOLLOW_LINKS)) ancestor = requireNotNull(ancestor.parent)
    val real = ancestor.toRealPath()
    require(!real.startsWith(workspace) && Files.isDirectory(real, NOFOLLOW_LINKS)) {
        "Invalid session storage path"
    }
    val storage = real.resolve(ancestor.relativize(requested))
    Files.createDirectories(storage)
    require(storage.toRealPath() == storage) { "Session storage changed during creation" }
    return storage.resolve("autodev.sqlite")
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal fun openSqliteSession(
    home: Path,
    binding: ExecutionBinding,
    createIfMissing: Boolean,
    ttlMillis: Long = DEFAULT_LEASE_TTL_MILLIS,
): Pair<SqliteDurableStore, DurableSession> {
    assertValidSessionId(binding.sessionId)
    val store = SqliteDurableStore.open(sqliteDatabase(home, binding))
    val fileSession = home.resolve(binding.sessionId)
    if (Files.isDirectory(fileSession, NOFOLLOW_LINKS) && runBlocking { store.load(binding.sessionId) } == null) {
        store.close()
        throw IllegalArgumentException("Session already exists in the file backend")
    }
    return try {
        store to DurableSession.open(
            store, binding, createIfMissing,
            owner = "jvm-${Uuid.generateV7()}",
            ttlMillis = ttlMillis,
            heartbeat = { lease -> startLeaseHeartbeat(lease, ttlMillis) },
        )
    } catch (failure: Throwable) {
        store.close()
        throw failure
    }
}

private fun importedLeaf(home: Path, binding: ExecutionBinding, entries: List<JsonObject>): String? {
    val log = home.resolve(binding.sessionId).resolve("session.jsonl")
    val selection = home.resolve(binding.sessionId).resolve("selection.json")
    val last = entries.lastOrNull()?.get("id")?.jsonPrimitive?.content
    if (!Files.isRegularFile(selection, NOFOLLOW_LINKS)) return last
    val selected = Json.parseToJsonElement(Files.readString(selection)).jsonObject
    require(selected["sessionId"]?.jsonPrimitive?.content == binding.sessionId) { "Wrong session selection" }
    val savedSize = selected.getValue("bytes").jsonPrimitive.long
    val logSize = Files.size(log)
    require(savedSize in 1..logSize) { "Journal is shorter than the selected revision" }
    if ("sha256" in selected) {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(log, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = savedSize
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                require(count > 0) { "Journal is shorter than the selected revision" }
                digest.update(buffer, 0, count)
                remaining -= count
            }
        }
        require(digest.digest().toHexString() == selected.getValue("sha256").jsonPrimitive.content) {
            "Selected journal revision changed"
        }
    }
    if (savedSize != logSize) return last
    return if (selected["leafId"] == JsonNull) null
    else selected.getValue("leafId").jsonPrimitive.content
}

/** Copy a SessionDirectory journal, selection, and receipts into [store]. */
fun importFileSession(home: Path, store: SqliteDurableStore, binding: ExecutionBinding, owner: String) {
    val directory = home.resolve(binding.sessionId)
    require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Session not found" }
    val storedBinding = Json.parseToJsonElement(Files.readString(directory.resolve("binding.json"))).jsonObject
    require(
        storedBinding["principal"]?.jsonPrimitive?.content == binding.principal &&
            storedBinding["sessionId"]?.jsonPrimitive?.content == binding.sessionId &&
            storedBinding["target"]?.jsonPrimitive?.content == binding.target &&
            storedBinding["workspace"]?.jsonPrimitive?.content == binding.workspace
    ) { "Session belongs to a different principal or execution target" }
    val records = Files.readAllLines(directory.resolve("session.jsonl")).filter { it.isNotBlank() }
        .map { Json.parseToJsonElement(it).jsonObject }
    require(records.isNotEmpty()) { "Missing session header" }
    val header = records.first()
    val entries = records.drop(1)
    val leaf = importedLeaf(home, binding, entries)
    val receipts = mutableListOf<Pair<DurableReceipt, JsonObject?>>()
    Files.newDirectoryStream(directory, "*.intent.json").use { intents ->
        for (intentPath in intents) {
            val intent = Json.parseToJsonElement(Files.readString(intentPath)).jsonObject
            val attempt = intent.getValue("attempt").jsonPrimitive.content
            val call = intent.getValue("call").jsonPrimitive.content
            val signature = intent.getValue("signature").jsonPrimitive.content
            val resultName = intentPath.fileName.toString().removeSuffix(".intent.json") + ".result.json"
            val resultPath = directory.resolve(resultName)
            val result = if (Files.isRegularFile(resultPath, NOFOLLOW_LINKS)) {
                Json.parseToJsonElement(Files.readString(resultPath)).jsonObject
            } else null
            receipts += DurableReceipt(attempt, call, signature, intent) to result
        }
    }
    runBlocking {
        val existing = store.load(binding.sessionId)
        require(existing == null || existing.entries.isEmpty()) { "SQLite session already exists" }
        val lease = store.acquire(binding.sessionId, owner)
        try {
            store.bind(lease, binding.durable(), header)
            store.commit(lease) {
                for (entry in entries) appendEntry(entry)
                select(leaf)
                for ((receipt, result) in receipts) {
                    putUnknownReceipt(receipt)
                    if (result != null) completeReceipt(receipt.attemptId, receipt.callId, receipt.signature, result)
                }
            }
        } finally {
            lease.release()
        }
    }
}
