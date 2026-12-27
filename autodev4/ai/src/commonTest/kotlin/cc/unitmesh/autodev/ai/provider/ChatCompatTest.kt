package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ChatCompatTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun model(compat: String = "{}", provider: String = "local") = Model(buildJsonObject {
        put("id", "chat")
        put("api", "openai-completions")
        put("provider", provider)
        put("baseUrl", "https://proxy.invalid/v1")
        put("reasoning", true)
        put("maxTokens", 16384)
        putJsonArray("input") { add("text"); add("image") }
        put("compat", obj(compat))
    })

    private fun request(target: Model, history: List<Message>, options: String = "{}") =
        ModelRequest(target, history, AbortSignal(), sessionId = "s".repeat(72), options = obj(options))

    private fun ModelRequest.payload() = obj(chatRequest().body)
    private fun thought(text: String, signature: String) = buildJsonObject {
        put("type", "thinking")
        put("thinking", text)
        put("thinkingSignature", signature)
    }

    @Test
    fun replayPrefersDetailsAndDropsForeignSignatures() {
        val target = model()
        val details = """[{"type":"reasoning.summary","summary":"summary"},{"type":"reasoning.encrypted","data":"state"}]"""
        val opaque = thought("work", """{"field":"reasoning_text","reasoning_opaque":"opaque"}""")
        val answer = Message.assistant(target, listOf(opaque, thought("", details), textBlock("a"), textBlock("b")))
        fun replay(to: Model) = request(to, listOf(answer)).payload().objects("messages").single()
        val same = replay(target)
        assertEquals(Json.parseToJsonElement(details), same["reasoning_details"])
        assertEquals("ab", same.string("content"))
        assertFalse("reasoning_text" in same || "reasoning_opaque" in same)
        assertEquals(obj("""{"role":"assistant","content":"ab"}"""), replay(model(provider = "other")))
    }

    @Test
    fun opaqueUsesLatestValidFieldAndTextModeKeepsParts() {
        val target = model()
        val answer = Message.assistant(target, listOf(
            thought("a", """{"reasoning_opaque":"old"}"""),
            thought("b", """{"field":"reasoning_text","reasoning_opaque":"new"}"""),
            thought("", """{"field":"content","reasoning_opaque":"invalid"}"""),
            textBlock("answer")
        ))
        fun replay(compat: String) = ChatPrompt(target, listOf(answer), target.chatCompat(obj(compat))).messages().single()
        val normal = replay("{}")
        assertEquals("new", normal.string("reasoning_opaque"))
        assertEquals("a\nb", normal.string("reasoning_text"))
        val parts = replay("""{"requiresThinkingAsText":true}""")
        assertEquals(listOf(textBlock("a\n\nb"), textBlock("answer")), parts.objects("content"))
        assertFalse("reasoning_text" in parts)
    }

    @Test
    fun batchesImagesAndKeepsCallIdsPairedAcrossApis() {
        val target = model("""{"requiresAssistantAfterToolResult":true,"requiresToolResultName":true,
            "requiresToolsWithToolHistory":true}""")
        val ids = listOf("call|item/1", "call|item/2")
        val answer = Message.assistant(Model("other", "other", "openai-responses"),
            ids.map { ToolCall(it, "read", obj("{}")).fields })
        val history = listOf(answer) + ids.map { id ->
            Message(obj("""{"role":"toolResult","toolCallId":"$id","toolName":"read",
                "content":[{"type":"image","mimeType":"image/png","data":"YQ=="}]}"""))
        } + Message.user("next")
        val payload = request(target, history).payload()
        assertEquals(JsonArray(emptyList()), payload["tools"])
        val messages = payload.objects("messages")
        assertEquals(listOf("assistant", "tool", "tool", "assistant", "user", "user"), messages.map { it.string("role") })
        assertEquals("", messages.first().string("content"))
        val calls = messages.first().objects("tool_calls").map { it.string("id") }
        assertEquals(listOf("call_item_1", "call_item_2"), calls)
        assertEquals(calls, messages.subList(1, 3).map { it.string("tool_call_id") })
        assertEquals("read", messages[1].string("name"))
        assertEquals(listOf("text", "image_url", "image_url"), messages[4].objects("content").map { it.string("type") })
    }

    @Test
    fun cacheMarkersAndAffinityRespectRetentionAndHeaderPrecedence() {
        val target = model("""{"cacheControlFormat":"anthropic","sendSessionAffinityHeaders":true}""")
        val head = Transcript.initial("instructions", listOf(ToolDeclaration("read", "read", obj("""{"type":"object"}"""))))!!
        val history = listOf(head, Message.user("query"), Message(obj(
            """{"role":"toolResult","toolCallId":"c","content":[{"type":"text","text":"result"}]}"""
        )))
        val wire = request(target, history, """{"cacheRetention":"long","headers":{"X-Session-Affinity":"override"}}""").chatRequest()
        val payload = obj(wire.body)
        assertEquals("override", wire.headers["x-session-affinity"])
        assertEquals("s".repeat(64), payload.string("prompt_cache_key"))
        assertEquals("24h", payload.string("prompt_cache_retention"))
        val marker = obj("""{"type":"ephemeral","ttl":"1h"}""")
        assertEquals(marker, payload.objects("tools").single()["cache_control"])
        val messages = payload.objects("messages")
        for (i in listOf(0, 2)) assertEquals(marker, messages[i].objects("content").single()["cache_control"])
        assertEquals("query", messages[1].string("content"))
        val disabled = request(target, history, """{"cacheRetention":"none"}""").chatRequest()
        assertFalse("cache" in disabled.body || "session_id" in disabled.headers || "x-session-affinity" in disabled.headers)
    }

    @Test
    fun budgetsReserveAnswerSpaceAndResolveTemplateVariables() {
        val target = model("""{"thinkingFormat":"chat-template","thinkingTokenBudgetField":"thinking_budget",
            "chatTemplateKwargs":{"enabled":{"${'$'}var":"thinking.enabled"},"cap":{"${'$'}var":"thinking.budget"}}}""")
        val request = request(target, emptyList(), """{"maxTokens":4096,"toolChoice":"none"}""")
        val active = request.copy(thinkingLevel = "high").payload()
        assertEquals(obj("""{"enabled":true,"cap":3072}"""), active["chat_template_kwargs"])
        assertEquals(JsonPrimitive(3072), active["thinking_budget"])
        assertEquals("none", active.string("tool_choice"))
        assertFalse("tools" in active || "reasoning_effort" in active)
        assertEquals(obj("""{"enabled":false}"""), request.payload()["chat_template_kwargs"])
    }

    @Test
    fun legacySignatureAndNonNullContentDoNotRequireAnExtraAssistant() {
        val target = model("""{"requiresNonNullAssistantContent":true}""")
        val signature = obj("""{"type":"reasoning.encrypted","id":"c","data":"state"}""")
        val call = ToolCall("c", "run", obj("{}")).fields
        val signed = JsonObject(call + ("thoughtSignature" to JsonPrimitive(signature.toString())))
        val history = listOf(Message.assistant(target, listOf(signed)), Message.user("continue"))
        val body = request(target, history).payload()
        val messages = body.objects("messages")
        assertEquals(listOf("assistant", "tool", "user"), messages.map { it.string("role") })
        assertEquals("", messages.first().string("content"))
        assertEquals(listOf(signature), messages.first().objects("reasoning_details"))
        assertFalse("tools" in body)
    }

    @Test
    fun strictToolsAndInlineAdditionsRequireExplicitSupport() {
        val tool = ToolDeclaration("read", "read", obj("""{"type":"object"}"""),
            obj("""{"type":"json_schema","strict":"require"}"""))
        val history = listOf(Transcript.initial("first", listOf(tool))!!, Message.user("more"),
            Transcript.initial("second", listOf(tool.copy(name = "write")))!!)
        assertFailsWith<IllegalArgumentException> { request(model(), history).chatRequest() }
        val target = model("""{"supportsStrictMode":true,"supportsMidConvoSystemMessages":true,
            "supportsMidConvoToolAdditions":true,"supportsDeveloperRole":true}""")
        val choice = """{"type":"function","function":{"name":"read"}}"""
        val body = request(target, history, """{"toolChoice":$choice}""").payload()
        assertEquals(obj(choice), body["tool_choice"])
        val read = body.objects("tools").single().getValue("function").jsonObject
        assertEquals(JsonPrimitive(true), read["strict"])
        assertEquals("read", read.string("name"))
        val messages = body.objects("messages")
        assertEquals(listOf("developer", "user", "system", "developer"), messages.map { it.string("role") })
        assertEquals("write", messages[2].objects("tools").single().getValue("function").jsonObject.string("name"))
    }

    @Test
    fun customToolReplaysRawGrammarInputOnlyWhenSupported() {
        val tool = ToolDeclaration("edit", "Edit", obj(
            """{"type":"object","required":["patch"],"properties":{"patch":{"type":"string"}}}"""
        ), obj("""{"type":"grammar","variants":{"openai_regex":".+"}}"""))
        val target = model("""{"supportsOpenAIGrammarTools":true}""")
        val call = ToolCall("c", "edit", obj("""{"patch":"raw"}"""))
        val history = listOf(Transcript.initial(null, listOf(tool))!!, Message.assistant(target, listOf(call.fields)))
        val body = request(target, history).payload()
        val custom = body.objects("tools").single().getValue("custom").jsonObject
        assertEquals("grammar", custom.getValue("format").jsonObject.string("type"))
        val sent = body.objects("messages").first().objects("tool_calls").single()
        assertEquals(obj("""{"name":"edit","input":"raw"}"""), sent["custom"])
        val fallback = request(model(), history).payload()
        assertEquals("function", fallback.objects("tools").single().string("type"))
    }

    @Test
    fun resolvesSimpleEffortAndAppliesSamplingPrecedence() {
        val base = model("""{"supportsReasoningEffort":true}""", "zai")
        val target = Model(JsonObject(base.fields + obj("""{
            "thinkingLevelMap":{"medium":null,"high":"high"},
            "samplingParams":{"top_p":0.9},
            "samplingParamsByThinkingLevel":{"high":{"temperature":0.7}}
        }""")))
        val body = request(target, emptyList(), """{"temperature":1,"samplingParams":{"top_p":0.5}}""")
            .copy(thinkingLevel = "medium").payload()
        assertEquals("high", body.string("reasoning_effort"))
        assertEquals(JsonPrimitive(0.7), body["temperature"])
        assertEquals(JsonPrimitive(0.5), body["top_p"])
        assertEquals(JsonPrimitive(16384), body["max_tokens"])
        assertEquals(obj("""{"type":"enabled","clear_thinking":false}"""), body["thinking"])
    }

    @Test
    fun rejectsUnsafeExtensionFieldsAndHeaderInjection() {
        for (key in listOf("model", "messages", "tools", "store", "headers", "apiKey", "authorization", "tool_choice")) {
            assertFailsWith<IllegalArgumentException> {
                request(model(), emptyList(), """{"samplingParams":{"$key":1}}""").chatRequest()
            }
        }
        assertFailsWith<IllegalArgumentException> {
            request(model("""{"thinkingTokenBudgetField":"model"}"""), emptyList()).copy(thinkingLevel = "low").chatRequest()
        }
        assertFailsWith<IllegalArgumentException> {
            request(model(), emptyList(), """{"headers":{"X-Client":"a\r\nb"}}""").chatRequest()
        }
    }
}
