package cc.unitmesh.autodev.example

import cc.unitmesh.autodev.gateway.gateway
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.jvm.DurableSession
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.nio.file.Path

private data class Frame(val id: String, val body: JsonObject)

/** Read one complete SSE frame, then disconnect without draining an infinite stream. */
private fun readFrame(port: Int, lastEventId: String? = null): Frame {
    val uri = URI("http://127.0.0.1:$port/sessions/example/watch")
    val connection = uri.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "text/event-stream")
        if (lastEventId != null) connection.setRequestProperty("Last-Event-ID", lastEventId)
        check(connection.responseCode == HttpURLConnection.HTTP_OK)
        check(connection.contentType.startsWith("text/event-stream"))
        return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val data = mutableListOf<String>()
            var id: String? = null
            while (true) {
                val line = reader.readLine() ?: error("Incomplete SSE frame")
                when {
                    line.startsWith("id:") -> id = line.removePrefix("id:").trim()
                    line.startsWith("data:") -> data.add(line.removePrefix("data:").removePrefix(" "))
                    line.isEmpty() && data.isNotEmpty() -> break
                }
            }
            Frame(checkNotNull(id), Json.parseToJsonElement(data.joinToString("\n")).jsonObject)
        }
    } finally {
        connection.disconnect()
    }
}

/** A non-empty cursor lets us detect replaying the old prefix as well as losing a new entry. */
internal suspend fun withReconnect(root: Path, edit: suspend () -> Unit): JsonObject {
    val binding = ExecutionBinding(System.getProperty("user.name"), "example", "local-jvm", root.resolve("repo").toString())
    SqliteDurableStore.open(root.resolve("state/autodev.sqlite")).use { store ->
        DurableSession.open(store, binding, createIfMissing = false, owner = "prepare-watch").use {
            it.manager.appendSessionInfo("recoverable-checks")
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { gateway(store) }
        try {
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            val before = readFrame(port)
            val start = checkNotNull(store.cursor("example"))
            check(start.journalSeq > 0 && before.id == "${start.journalSeq}:${start.seq}")
            check("entries" in before.body && "ops" !in before.body && before.body.text("sessionId") == "example")
            check(before.body.text("seq").toLong() == start.journalSeq && before.body.text("leafId") == start.leafId)
            // Disconnect, change only the selected leaf, then reconnect at the same journal position.
            val lease = store.acquire("example", "selection-only")
            try {
                store.commit(lease) { select(null) }
            } finally {
                lease.release()
            }
            val selectionOnly = readFrame(port, before.id)
            val reset = checkNotNull(store.cursor("example"))
            check(reset.journalSeq == start.journalSeq && reset.seq > start.seq && reset.leafId == null)
            check(selectionOnly.id == "${reset.journalSeq}:${reset.seq}")
            val op = selectionOnly.body.getValue("ops").jsonArray.single().jsonObject
            check(op.text("type") == "selection" && op["leafId"] == JsonNull)
            check(op.text("seq").toLong() == reset.journalSeq && op.text("revision").toLong() == reset.seq)
            edit()
            val after = readFrame(port, selectionOnly.id)
            val cursor = checkNotNull(store.cursor("example"))
            check(after.id == "${cursor.journalSeq}:${cursor.seq}" && after.id != before.id)
            check(after.body.text("seq").toLong() == cursor.journalSeq && after.body.text("revision").toLong() == cursor.seq)
            val ops = after.body.getValue("ops").jsonArray.map { it.jsonObject }
            val fresh = store.readEntries("example", start.journalSeq)
            check(fresh.isNotEmpty() && ops.size == fresh.size + 1)
            check(cursor.journalSeq == start.journalSeq + fresh.size)
            fresh.forEachIndexed { index, row ->
                val item = ops[index]
                check(row.seq == start.journalSeq + index + 1 && item.text("seq").toLong() == row.seq)
                check(item.text("sessionId") == "example" && item["entry"] == row.entry)
            }
            val selection = ops.last()
            check(selection.text("type") == "selection" && selection.text("leafId") == cursor.leafId)
            check(selection["seq"] == after.body["seq"] && selection["revision"] == after.body["revision"])
            return buildJsonObject {
                put("beforeId", before.id)
                put("selectionId", selectionOnly.id)
                put("selectionOnly", selectionOnly.body)
                put("afterId", after.id)
                put("replayed", fresh.size)
                put("snapshot", before.body)
                put("delta", after.body)
            }
        } finally {
            server.stop(0, 1_000)
        }
    }
}
