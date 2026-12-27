package cc.unitmesh.autodev.ai.catalog

import cc.unitmesh.autodev.ai.Model
import kotlin.test.*
import kotlinx.serialization.json.*

class ModelCatalogTest {
    @Test
    fun keepsModelTypesSeparateWithinAProvider() {
        val chat = Model("shared", "fixture", "chat-api")
        val image = Model(JsonObject(chat.fields + ("type" to JsonPrimitive("image"))))
        val catalog = ModelCatalog(linkedMapOf("fixture" to listOf(image, chat), "empty" to emptyList()))

        assertEquals(listOf("fixture", "empty"), catalog.getProviders())
        assertEquals(listOf(chat), catalog.getModels())
        assertEquals(chat, catalog.getModel("fixture", "shared"))
        assertEquals(image, catalog.getModelOfType("image", "fixture", "shared"))
        assertNull(catalog.getModel("missing", "shared"))
        assertFalse(modelsAreEqual(chat, image))
        assertTrue(modelsAreEqual(chat, Model(JsonObject(chat.fields + ("type" to JsonPrimitive("chat"))))))
    }

    @Test
    fun thinkingLevelsHonorExplicitNullAndClampUpBeforeDown() {
        val model = Model(Json.parseToJsonElement(
            """{"reasoning":true,"thinkingLevelMap":{"off":null,"medium":null,"xhigh":"extra"}}"""
        ).jsonObject)

        assertEquals(listOf("minimal", "low", "high", "xhigh"), getSupportedThinkingLevels(model))
        assertEquals("high", clampThinkingLevel(model, "medium"))
        assertEquals("xhigh", clampThinkingLevel(model, "max"))
        assertTrue(supportsXHigh(model))
    }

    @Test
    fun pricesStrictThresholdsAndSplitTokenCounts() {
        val model = Model(Json.parseToJsonElement(
            """{"cost":{"input":2,"output":4,"imageOutput":20,"cacheRead":1,"cacheWrite":3,"tiers":[
                {"inputTokensAbove":100,"input":10,"output":12,"cacheRead":3,"cacheWrite":9},
                {"inputTokensAbove":50,"input":5,"output":6,"cacheRead":2,"cacheWrite":7}
            ]}}"""
        ).jsonObject)
        val usage = Json.parseToJsonElement(
            """{"input":80,"output":10,"imageOutput":2,"cacheRead":10,"cacheWrite":10,"cacheWrite1h":4,
                "cost":{"totalFromProvider":true}}"""
        ).jsonObject

        val cost = calculateCost(model, usage)
        assertEquals(88.0 / 1_000_000, cost.getValue("output").jsonPrimitive.double, 1e-12)
        assertEquals(82.0 / 1_000_000, cost.getValue("cacheWrite").jsonPrimitive.double, 1e-12)
        assertEquals(590.0 / 1_000_000, cost.getValue("total").jsonPrimitive.double, 1e-12)
        assertEquals(false, cost.getValue("totalFromProvider").jsonPrimitive.boolean)

        val above = calculateCost(model, JsonObject(usage + ("cacheRead" to JsonPrimitive(11))))
        assertEquals(800.0 / 1_000_000, above.getValue("input").jsonPrimitive.double, 1e-12)
    }
}
