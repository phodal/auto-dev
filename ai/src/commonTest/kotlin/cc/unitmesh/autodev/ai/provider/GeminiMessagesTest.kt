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
        assertTrue(wire.body.contains("hi"))
        assertTrue(!answer.toString().contains("secret-key"))
    }
}
