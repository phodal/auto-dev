package cc.unitmesh.autodev.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path

suspend fun platformCli(args: List<String>) {
    val home = Path.of(System.getProperty("user.home"), ".autodev4")
    Files.createDirectories(home)
    val config = home.resolve("platform-cli.json")
    val client = HttpClient(CIO)
    try {
        when (args.firstOrNull()) {
            "login" -> {
                val base = args.getOrElse(1) { "http://127.0.0.1:8080" }
                val endpoint = java.net.URI(base)
                val loopback = endpoint.host in setOf("127.0.0.1", "localhost", "[::1]")
                require(endpoint.scheme == "https" || (endpoint.scheme == "http" && loopback)) {
                    "Platform login requires HTTPS except on loopback"
                }
                val email = args.getOrNull(2) ?: run { print("email: "); readln() }
                val password = args.getOrNull(3) ?: run { print("password: "); readln() }
                val response = client.post("$base/api/v1/login") {
                    contentType(ContentType.Application.Json)
                    setBody(platformJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), jsonOf("email" to email, "password" to password)))
                }
                val body = response.bodyAsText()
                require(response.status.value in 200..299) { "Login failed" }
                Files.writeString(config, """{"base":"$base","login":$body}""")
                runCatching {
                    Files.setPosixFilePermissions(config, setOf(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    ))
                }
                println(body)
            }
            "launch" -> {
                val saved = platformJson.parseToJsonElement(Files.readString(config)).jsonObject
                val token = saved.obj("login")!!.str("token")!!
                val org = saved.obj("login")!!.str("org_id")!!
                val base = saved.str("base")!!
                val me = platformJson.parseToJsonElement(client.get("$base/api/v1/me") { header("Authorization", "Bearer $token") }.bodyAsText()).jsonObject
                val project = me.arr("projects").first().jsonObject.str("id")!!
                val source = Files.readString(Path.of(args.getOrElse(1) { "agent.json" }))
                val configBody = client.post("$base/api/v1/orgs/$org/projects/$project/agent-configs") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(source))},"source_format":"json"}""")
                }.bodyAsText()
                val configId = platformJson.parseToJsonElement(configBody).jsonObject.str("id")
                val launched = client.post("$base/api/v1/orgs/$org/projects/$project/agents") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"config":"$configId","message":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(args.getOrElse(2) { "开始" }))}}""")
                }.bodyAsText()
                println(launched)
            }
            "chat" -> {
                val saved = platformJson.parseToJsonElement(Files.readString(config)).jsonObject
                val token = saved.obj("login")!!.str("token")!!
                val org = saved.obj("login")!!.str("org_id")!!
                val base = saved.str("base")!!
                val agent = args.getOrElse(1) { error("agent id required") }
                val me = platformJson.parseToJsonElement(client.get("$base/api/v1/me") { header("Authorization", "Bearer $token") }.bodyAsText()).jsonObject
                val project = me.arr("projects").first().jsonObject.str("id")!!
                println("输入消息，空行退出。")
                while (true) {
                    val line = readlnOrNull() ?: break
                    if (line.isBlank()) break
                    client.post("$base/api/v1/orgs/$org/projects/$project/agents/$agent/inputs") {
                        header("Authorization", "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody("""{"text":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(line))}}""")
                    }
                    println(client.get("$base/api/v1/orgs/$org/projects/$project/agents/$agent/events") {
                        header("Authorization", "Bearer $token")
                    }.bodyAsText())
                }
            }
            else -> println(
                """
                autodev4-platform cli login [baseUrl]
                autodev4-platform cli launch [agent.json] [message]
                autodev4-platform cli chat <agent-id>
                """.trimIndent()
            )
        }
    } finally {
        client.close()
    }
}
