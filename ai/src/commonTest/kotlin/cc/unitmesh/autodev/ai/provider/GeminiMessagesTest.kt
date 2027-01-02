package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.StopReason
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GeminiMessagesTest {
    @Test fun generateContentMapsTextAndKeepsKeyOffLogs() = runTest {
        lateinit var wire: ChatHttpRequest
        val stream = GeminiMessages(ChatHttpTransport { request, receive ->
            wire = request
            receive(200, flowOf("""{"candidates":[{"content":{"parts":[{"text":"hello gemini"}]}}]}""".encodeToByteArray()))
        })
        val model = Model(buildJsonObject {
            put("id", "gemini-flash")
            put("provider", "google")
            put("api", "google-generative")
            put("baseUrl", "https://generativelanguage.googleapis.com/v1beta")
        })
        val answer = stream.stream(
            ModelRequest(model, listOf(Message.user("hi")), AbortSignal(), options = buildJsonObject { put("apiKey", "secret-key") }),
        ) {}
        assertEquals(StopReason.STOP, answer.stopReason)
        assertEquals("hello gemini", answer.text)
        assertTrue(wire.url.contains("gemini-flash:generateContent"))
        assertTrue(!wire.url.contains("secret-key"))
        assertEquals("secret-key", wire.headers["x-goog-api-key"])
        assertTrue(wire.body.contains("hi"))
        assertTrue(!answer.toString().contains("secret-key"))
    }

    @Test fun generateContentSendsSystemToolsImagesAndUsage() = runTest {
        lateinit var wire: ChatHttpRequest
        val stream = GeminiMessages(ChatHttpTransport { request, receive ->
            wire = request
            receive(
                200,
                flowOf(
                    """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"functionCall":{"name":"read","args":{"path":"A"}}}]}}],"usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":5,"totalTokenCount":8}}""".encodeToByteArray(),
                ),
            )
        })
        val model = Model(buildJsonObject {
            put("id", "gemini-flash")
            put("provider", "google")
            put("api", "google-generative")
            put("baseUrl", "https://generativelanguage.googleapis.com/v1beta")
        })
        val image = buildJsonObject {
            put("type", "image")
            put("mimeType", "image/png")
            put("data", "abcd")
        }
        val answer = stream.stream(
            ModelRequest(
                model,
                listOf(
                    Message(buildJsonObject {
                        put("role", "system")
                        put("content", "be brief")
                        put("toolsAdded", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                            put("name", "read")
                            put("description", "read a file")
                            put("parameters", buildJsonObject { put("type", "object") })
                        })))
                    }),
                    Message.user("look", listOf(image)),
                ),
                AbortSignal(),
                options = buildJsonObject { put("apiKey", "secret-key"); put("maxTokens", "32") },
            ),
        ) {}
        assertEquals(StopReason.TOOL_USE, answer.stopReason)
        assertTrue(answer.calls.single().id.startsWith("gemini-read-"))
        assertTrue(wire.body.contains("systemInstruction"))
        assertTrue(wire.body.contains("be brief"))
        assertTrue(wire.body.contains("functionDeclarations"))
        assertTrue(wire.body.contains("inlineData"))
        assertTrue(wire.body.contains("maxOutputTokens"))
        assertEquals("8", answer.fields["usage"]?.let { (it as kotlinx.serialization.json.JsonObject)["totalTokens"] }?.toString()?.trim('"'))
    }
}
