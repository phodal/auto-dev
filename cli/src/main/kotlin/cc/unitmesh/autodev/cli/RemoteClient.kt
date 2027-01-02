package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.string
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlin.concurrent.thread
import kotlinx.serialization.json.*
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

internal class RemoteClient(private val origin: String, private val token: String?) {
    private val deadline = Duration.ofSeconds(15)
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(5)).build()

    private suspend fun request(path: String, body: JsonObject? = null, etag: String? = null): JsonObject? {
        val builder = HttpRequest.newBuilder(URI("$origin/v1$path")).timeout(deadline)
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (etag != null) builder.header("If-None-Match", etag)
        if (body != null) builder.header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        val result = try {
            // JDK 17 can stop its request timer at the headers, before the body has arrived.
            withTimeoutOrNull(deadline.toMillis()) {
                http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)).await()
            }
        } catch (_: IOException) { null } ?: throw IOException(label("remoteNetwork"))
        when (val status = result.statusCode()) {
            304 -> return null
            408, 429, in 500..599 -> throw IOException("${label("remoteHttp")} $status")
            401 -> error(label("remoteAuth"))
            404 -> error(label("remoteNotFound"))
            409 -> error(label("remoteConflict"))
            !in 200..299 -> error("${label("remoteHttp")} $status")
        }
        val text = result.body()
        return when (text) {
            "" -> JsonObject(emptyMap())
            "ACCEPTED", "DUPLICATE" -> buildJsonObject { put("status", text) }
            else -> try { Json.parseToJsonElement(text).jsonObject } catch (_: IllegalArgumentException) {
                error(label("remoteNetwork"))
            }
        }
    }

    suspend fun post(path: String, body: JsonObject = JsonObject(emptyMap())) = checkNotNull(request(path, body))
    suspend fun get(path: String) = checkNotNull(request(path))

    suspend fun attach(cli: RemoteArguments, input: InputStream, out: PrintStream, err: PrintStream) {
        val id = checkNotNull(cli.session)
        val path = "/sessions/$id"
        val submissions = "$path/submissions"
        var history = emptyList<JsonElement>()
        var current: JsonObject? = null
        var revision: String? = null
        var queued = 0
        fun show(view: JsonObject) {
            require(view.string("id") == id)
            val lines = view.getValue("messages").jsonArray
            val shown = if (lines.take(history.size) == history) history.size else 0
            for (entry in lines.drop(shown)) {
                val line = entry.jsonObject
                val speaker = if (line.string("role") == "user") label("remoteYou") else "AutoDev"
                out.println("$speaker  ${terminal(line.string("text").orEmpty())}")
            }
            history = lines
            val next = view["current"] as? JsonObject
            if (next != null && next != current) {
                val status = next.string("status")
                val request = terminal(next.string("requestId").orEmpty())
                if (status == "WAITING") {
                    err.println("${label("remoteWaiting")}  $request\n${terminal(next.string("text").orEmpty())}")
                } else err.println("$request  ${terminal(status.orEmpty())}")
            }
            val count = view.getValue("queued").jsonPrimitive.int
            if (count != queued) err.println("${label("remoteQueued")}  $count")
            queued = count
            current = next
            revision = view.getValue("revision").jsonPrimitive.content
        }
        suspend fun decide(key: String, approved: Boolean): JsonObject {
            requireRemoteRequestId(key)
            return post("$submissions/$key/decision", buildJsonObject {
                put("id", "decision-$key"); put("approved", approved)
            })
        }
        suspend fun send(text: String): JsonObject {
            val key = cli["--request-id"] ?: UUID.randomUUID().toString()
            err.println("${label("remoteRequest")}  $key")
            return post(submissions, buildJsonObject { put("requestId", key); put("text", text) })
        }
        val action = cli.action
        if (action != null) {
            val result = when (action) {
                "--once" -> get(path)
                "--send" -> send(cli[action]!!)
                "--status" -> get("$submissions/${cli[action]}")
                else -> decide(cli[action]!!, action == "--approve")
            }
            if (cli.json) out.println(result)
            else if (action == "--once") show(result)
            else out.println(terminal(listOfNotNull(result.string("requestId"), result.string("status"),
                (result["answer"] as? JsonPrimitive)?.contentOrNull).joinToString("  ")))
            return
        }
        show(get(path))
        err.println(label("remoteInteractive"))
        coroutineScope {
            val subscriber = launch {
                var disconnected = false
                while (isActive) {
                    delay(if (disconnected) 3000 else 1000)
                    try {
                        request(path, etag = revision?.let { "\"$id-$it\"" })?.let(::show)
                        disconnected = false
                    } catch (_: IOException) {
                        if (!disconnected) err.println(label("remoteReconnect"))
                        disconnected = true
                    }
                }
            }
            // A terminal read may ignore thread interruption. An expired device must still exit promptly.
            val lines = Channel<String>(1)
            val reader = thread(isDaemon = true, name = "autodev-remote-input") {
                try {
                    val source = input.bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = source.readLine() ?: break
                        if (lines.trySendBlocking(line).isFailure || line == "/quit") break
                    }
                    lines.close()
                } catch (failure: Exception) { lines.close(failure) }
            }
            try {
                for (line in lines) {
                    if (line == "/quit") break
                    if (line.isBlank()) continue
                    try {
                        when (line.substringBefore(' ')) {
                            "/approve", "/deny" -> decide(line.substringAfter(' ', "").trim(), line.startsWith("/approve"))
                            else -> send(line)
                        }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        err.println(terminal(failure.message.orEmpty()))
                    }
                }
            } finally {
                lines.cancel()
                reader.interrupt()
                subscriber.cancelAndJoin()
            }
        }
    }
}
