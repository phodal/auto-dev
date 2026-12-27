package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.session.assertValidSessionId
import cc.unitmesh.autodev.durable.DEFAULT_LEASE_TTL_MILLIS
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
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

/** Copy a SessionDirectory journal, selection, and receipts into [store]. */
fun importFileSession(home: Path, store: SqliteDurableStore, binding: ExecutionBinding, owner: String) {
    val directory = home.resolve(binding.sessionId)
    require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Session not found" }
    val records = Files.readAllLines(directory.resolve("session.jsonl")).filter { it.isNotBlank() }
        .map { Json.parseToJsonElement(it).jsonObject }
    require(records.isNotEmpty()) { "Missing session header" }
    val header = records.first()
    val entries = records.drop(1)
    val selection = directory.resolve("selection.json")
    val leaf = if (Files.isRegularFile(selection, NOFOLLOW_LINKS)) {
        val selected = Json.parseToJsonElement(Files.readString(selection)).jsonObject
        selected["leafId"]?.let { if (it is JsonPrimitive && it.isString) it.content else null }
    } else entries.lastOrNull()?.get("id")?.jsonPrimitive?.content
    runBlocking {
        val lease = store.acquire(binding.sessionId, owner)
        try {
            store.bind(lease, binding.durable(), header)
            store.commit(lease) {
                for (entry in entries) appendEntry(entry)
                select(leaf)
            }
            Files.newDirectoryStream(directory, "*.intent.json").use { intents ->
                for (intentPath in intents) {
                    val intent = Json.parseToJsonElement(Files.readString(intentPath)).jsonObject
                    val attempt = intent.getValue("attempt").jsonPrimitive.content
                    val call = intent.getValue("call").jsonPrimitive.content
                    val signature = intent.getValue("signature").jsonPrimitive.content
                    store.commit(lease) {
                        putUnknownReceipt(DurableReceipt(attempt, call, signature, intent))
                    }
                    val resultName = intentPath.fileName.toString().removeSuffix(".intent.json") + ".result.json"
                    val resultPath = directory.resolve(resultName)
                    if (Files.isRegularFile(resultPath, NOFOLLOW_LINKS)) {
                        val result = Json.parseToJsonElement(Files.readString(resultPath)).jsonObject
                        store.commit(lease) { completeReceipt(attempt, call, signature, result) }
                    }
                }
            }
        } finally {
            lease.release()
        }
    }
}
