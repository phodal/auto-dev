package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.catalog.calculateCost
import cc.unitmesh.autodev.ai.emptyUsage
import kotlin.test.*
import kotlinx.serialization.json.*

class StreamUsageTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private val JsonObject.cost get() = getValue("cost").jsonObject
    private fun JsonObject.assertPrice(key: String, millionths: Double) =
        assertEquals(millionths / 1_000_000, cost.getValue(key).jsonPrimitive.double, 1e-12, key)

    private val model = Model(json(
        """{"cost":{"input":1,"output":2,"cacheRead":0,"cacheWrite":1,"imageOutput":20,"tiers":[
            {"inputTokensAbove":100,"input":10,"output":12,"cacheRead":3,"cacheWrite":9},
            {"inputTokensAbove":50,"input":5,"output":6,"cacheRead":2,"cacheWrite":7}
        ]}}"""
    ))

    @Test
    fun countsBothCachesForStrictTiersAndScalesEachComponent() {
        val boundary = model.usage(80, 10, 10, 10, 4, totalTokens = 123, multiplier = 0.5, imageOutput = 0)
        boundary.assertPrice("input", 200.0)
        boundary.assertPrice("output", 30.0)
        boundary.assertPrice("cacheRead", 10.0)
        boundary.assertPrice("cacheWrite", 35.0)
        boundary.assertPrice("total", 275.0)
        assertEquals(JsonPrimitive(123), boundary["totalTokens"])
        assertFalse("cacheWrite1h" in boundary)
        assertEquals(JsonPrimitive(false), boundary.cost["totalFromProvider"])

        val above = model.usage(81, 10, 10, 10, 4, multiplier = 2.5, cacheWrite1h = 4, imageOutput = 2)
        above.assertPrice("input", 2025.0)
        above.assertPrice("output", 340.0)
        above.assertPrice("cacheRead", 75.0)
        above.assertPrice("cacheWrite", 335.0)
        above.assertPrice("total", 2775.0)
        assertEquals(JsonPrimitive(111), above["totalTokens"])
    }

    @Test
    fun pricesUnsplitImagesAndCapsTheSplitAtOutput() {
        val unsplit = model.usage(0, 5, 0, 0, null)
        assertFalse("imageOutput" in unsplit)
        assertFalse("reasoning" in unsplit)
        unsplit.assertPrice("output", 100.0)
        model.usage(0, 5, 0, 0, null, imageOutput = 8).assertPrice("output", 100.0)
        val unpriced = Model("id", "provider", "api").usage(0, 5, 0, 0, null)
        assertEquals(emptyUsage().cost, unpriced.cost)
    }

    @Test
    fun providerTotalDoesNotScaleOrReplaceComponentsAndRepricingClearsIt() {
        val billed = model.usage(2, 1, 0, 0, null, multiplier = 2.0, reportedTotal = 0.000031)
        billed.assertPrice("input", 4.0)
        billed.assertPrice("output", 40.0)
        billed.assertPrice("total", 31.0)
        assertEquals(JsonPrimitive(true), billed.cost["totalFromProvider"])
        val estimate = calculateCost(model, billed)
        assertEquals(0.000022, estimate.getValue("total").jsonPrimitive.double, 1e-12)
        assertEquals(JsonPrimitive(false), estimate["totalFromProvider"])
    }

    @Test
    fun chatHonorsZeroBillOnlyForOpenRouterAndKeepsTieredComponents() {
        fun readUsage(provider: String): JsonObject {
            val chat = ChatStreamMetadata(Model(JsonObject(model.fields + ("provider" to JsonPrimitive(provider)))))
            chat.read(json(
                """{"usage":{"prompt_tokens":101,"prompt_tokens_details":{"cached_tokens":10,"cache_write_tokens":10},
                    "completion_tokens":1,"cost":0,"is_byok":false}}"""
            ), null)
            return buildJsonObject { chat.write(this) }.getValue("usage").jsonObject
        }

        val billed = readUsage("openrouter")
        billed.assertPrice("input", 810.0)
        billed.assertPrice("total", 0.0)
        assertEquals(JsonPrimitive(true), billed.cost["totalFromProvider"])
        val estimated = readUsage("other")
        estimated.assertPrice("total", 950.0)
        assertEquals(JsonPrimitive(false), estimated.cost["totalFromProvider"])
    }

    @Test
    fun anthropicKeepsFallbackRatesAndCacheSplitAcrossPartialDeltas() {
        val stream = AnthropicUsage(Model(json(
            """{"provider":"openrouter","id":"requested","cost":{"input":100},
                "compat":{"allowedFallbackModels":[{"provider":"openrouter","model":"served",
                "cost":{"input":2,"cacheWrite":3,"cacheRead":1,"output":5}}]}}"""
        )))
        stream.start(json(
            """{"model":"served","usage":{"input_tokens":4,"cache_creation_input_tokens":6,
                "cache_creation":{"ephemeral_1h_input_tokens":2},"cost":9,"is_byok":false}}"""
        ))
        stream.snapshot.assertPrice("total", 28.0)
        stream.update(json(
            """{"output_tokens":3,"output_tokens_details":{"thinking_tokens":1},
                "cost":0.1,"is_byok":true,"cost_details":{"upstream_inference_cost":0.2}}"""
        ))
        val billed = stream.snapshot
        assertEquals(JsonPrimitive(13), billed["totalTokens"])
        assertEquals(JsonPrimitive(2), billed["cacheWrite1h"])
        billed.assertPrice("cacheWrite", 20.0)
        billed.assertPrice("output", 15.0)
        assertEquals(0.3, billed.cost.getValue("total").jsonPrimitive.double, 1e-12)
        assertEquals(JsonPrimitive(true), billed.cost["totalFromProvider"])
        stream.update(json("""{"output_tokens":4,"cost":1,"is_byok":true}"""))
        stream.snapshot.assertPrice("total", 48.0)
        assertEquals(JsonPrimitive(false), stream.snapshot.cost["totalFromProvider"])
    }
}
