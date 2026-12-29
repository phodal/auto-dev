package cc.unitmesh.autodev.ai.estimate

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ContextTokensTest {
    private fun fields(json: String) = Json.parseToJsonElement(json).jsonObject
    private val model = Model(fields("""{"contextWindow":10000,"maxTokens":8000}"""))

    private fun user(time: Long, text: String) = Message(buildJsonObject {
        put("role", "user")
        put("content", text)
        put("timestamp", time)
    })

    private fun reply(time: Long, tokens: Int, reason: StopReason = StopReason.STOP) = Message(buildJsonObject {
        put("role", "assistant")
        putJsonArray("content") { add(textBlock("kept")) }
        putJsonObject("usage") { put("totalTokens", tokens) }
        put("stopReason", reason.wire)
        put("timestamp", time)
    })

    @Test
    fun usageCoversOnlyItsOriginalPrefix() {
        val messages = listOf(reply(100, 2000), user(200, "x".repeat(3500)))
        assertEquals(ContextUsageEstimate(3000, 2000, 1000, 0), estimateContextTokens(messages))
        assertEquals(JsonPrimitive(2904), buildBaseOptions(model, messages)["maxTokens"])

        val summary = user(200, "summary")
        val stale = listOf(
            Transcript.initial("system", emptyList())!!, summary, reply(100, 9500), user(300, "x".repeat(4000)),
        )
        assertEquals(ContextUsageEstimate(1149, 0, 1149, null), estimateContextTokens(stale))
        assertEquals(JsonPrimitive(4755), buildBaseOptions(model, stale)["maxTokens"])
        val recovered = stale + reply(300, 2000) + user(500, "tail")
        assertEquals(ContextUsageEstimate(2002, 2000, 2, 4), estimateContextTokens(recovered))
    }

    @Test
    fun invalidUsageDoesNotReplaceAnEarlierAnchor() {
        val usage = fields("""{"totalTokens":0,"input":10,"output":2,"cacheRead":4,"cacheWrite":6}""")
        assertEquals(22, calculateContextTokens(usage))
        assertEquals(7, calculateContextTokens(fields("""{"totalTokens":7,"input":99}""")))
        val messages = listOf(
            reply(1, 30), reply(4, 80, StopReason.ERROR), reply(5, 70, StopReason.ABORTED),
            reply(2, 100), reply(3, 90), reply(6, 0),
        )
        assertEquals(ContextUsageEstimate(40, 30, 10, 0), estimateContextTokens(messages))
        assertEquals(ContextUsageEstimate(0, 0, 0, null), estimateContextTokens(emptyList()))
    }

    @Test
    fun countsContentTogetherButRoundsSystemToolListsSeparately() {
        assertEquals(2, estimateTextTokens("ab\uD83D\uDE00"))
        val blocks = buildJsonArray {
            add(textBlock("ab"))
            addJsonObject { put("type", "image"); put("data", "ignored") }
        }
        for (role in listOf("user", "toolResult")) {
            assertEquals(1372, estimateMessageTokens(Message(buildJsonObject {
                put("role", role)
                put("content", blocks)
            })))
        }
        val assistant = Message.assistant(model, listOf(
            textBlock("a"), fields("""{"type":"thinking","thinking":"b"}"""),
            ToolCall("id", "c", fields("""{"n":1}""")).fields,
        ))
        assertEquals(3, estimateMessageTokens(assistant))
        val system = Message(fields("""{
            "role":"system","content":"ab","sections":{"one":"c","two":null},
            "toolsAdded":[{"name":"xx"}],"toolsRemoved":[{"name":"yy"}]
        }"""))
        assertEquals(12, estimateMessageTokens(system))
    }

    @Test
    fun reservesProportionalOrFixedRoomWithoutExceedingTheRequest() {
        fun limit(input: Int, window: Int = 1_048_576, cap: Int = 943_718) = clampMaxTokensToContext(
            Model(buildJsonObject { put("contextWindow", window) }), listOf(reply(1, input)), cap,
        )
        assertEquals(1_048_576 - 220_815 - 33_123, limit(220_815))
        assertEquals(1_048_576 - 10_000 - 4096, limit(10_000, cap = 1_048_576))
        assertEquals(64_000, limit(100_000, cap = 64_000))
        assertEquals(32_768, limit(912_000))
        assertEquals(14_480, limit(1_030_000))
        assertEquals(8672, limit(20_000, window = 32_768))
        assertEquals(1, limit(1_050_000))
        assertEquals(1, limit(Int.MAX_VALUE, window = 1))
        assertEquals(73, limit(80, window = 0, cap = 73))
        assertEquals(1, limit(80, window = -1, cap = 0))
    }

    @Test
    fun baseOptionsMergeSamplingAtTheSupportedLevelAndPreserveCallerLimits() {
        val configured = Model(fields("""{
            "reasoning":true,"thinkingLevelMap":{"low":null},
            "samplingParams":{"a":1,"b":1},"samplingParamsByThinkingLevel":{"medium":{"b":2,"c":2},"high":{"a":3}},
            "contextWindow":10000,"maxTokens":1000
        }"""))
        val options = fields("""{
            "apiKey":"fallback","samplingParams":{"c":3},"temperature":0,"maxTokens":2000,"toolChoice":"auto"
        }""")
        val request = ModelRequest(configured, emptyList(), AbortSignal(), "low", "session", options)
        val base = request.buildBaseOptions("override")
        assertEquals(fields("""{"a":1,"b":2,"c":3}"""), base["samplingParams"])
        assertEquals(JsonPrimitive(2000), base["maxTokens"])
        assertEquals(JsonPrimitive(0), base["temperature"])
        assertEquals("session", base.string("sessionId"))
        assertEquals("override", base.string("apiKey"))
        assertEquals("fallback", request.buildBaseOptions("").string("apiKey"))
        assertFalse("toolChoice" in base)
        assertEquals(fields("""{"a":3,"b":1}"""), resolveSamplingParams(configured, "max"))
        assertFalse("maxTokens" in buildBaseOptions(Model("id", "provider", "api"), emptyList()))
    }
}
