package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ModelStreamsTest {
    private fun model(api: String, provider: String = "fixture", url: String = "https://example.invalid/v1") =
        Model(buildJsonObject {
            put("id", "test")
            put("api", api)
            put("provider", provider)
            put("baseUrl", url)
        })

    private fun request(model: Model) = ModelRequest(
        model, listOf(Message.user("test")), AbortSignal(),
        options = buildJsonObject { put("apiKey", "local-test"); put("accountId", "routing") }
    )

    @Test fun resolvesAtRequestTimeAndDoesNotShareRegistrationChanges() = runTest {
        fun route(name: String) = ModelStream { request, emit ->
            val answer = Message.assistant(request.model, listOf(textBlock(name)))
            emit(AssistantFrame("start", answer))
            answer
        }
        val routes = mutableMapOf("a" to route("one"), "b" to route("two"))
        val stream = ModelStreams(routes)
        routes.clear()
        val deltas = mutableListOf<String>()
        for (api in listOf("b", "a", "b")) stream.stream(request(model(api))) { deltas.add(it.partial.text) }
        assertEquals(listOf("two", "one", "two"), deltas)
        assertFailsWith<IllegalArgumentException> { stream.stream(request(model("unknown"))) {} }
    }

    @Test fun aFixedKeyCannotBeForwardedToAReplacementRoute() = runTest {
        var calls = 0
        val stream = ModelStreams.builtIn(ChatHttpTransport { _, _ -> calls++ }).boundTo(model("pi-messages"))
        val replacement = model("pi-messages")
        for (changed in listOf(
            model("openai-responses"), model("pi-messages", provider = "changed"),
            model("pi-messages", url = "https://changed.invalid"),
            Model(JsonObject(replacement.fields + ("headers" to buildJsonObject { put("extra", "value") }))),
        )) {
            val error = assertFailsWith<IllegalArgumentException> { stream.stream(request(changed)) {} }
            assertEquals("Model target changed", error.message)
        }
        assertEquals(0, calls)
    }

    @Test fun builtinsDispatchAllSupportedWireFormatsToTheHostsTransport() = runTest {
        val paths = mutableListOf<String>()
        val streams = ModelStreams.builtIn(ChatHttpTransport { http, _ ->
            paths += http.url.substringAfter(".invalid/v1")
            error("offline")
        })
        val expected = mapOf(
            "openai-completions" to "/chat/completions", "openai-responses" to "/responses",
            "anthropic-messages" to "/messages", "mistral-conversations" to "/chat/completions",
            "pi-messages" to "/messages", "openai-codex-responses" to "/codex/responses",
            "google-generative" to "/models/test:generateContent?key=local-test",
        )
        assertEquals(expected.keys, ModelProtocol.entries.map { it.api }.toSet())
        for ((api, path) in expected) {
            val result = streams.stream(request(model(api))) {}
            assertEquals(StopReason.ERROR, result.stopReason)
            assertEquals(path, paths.singleOrNull(), api)
            paths.clear()
        }
    }
}
