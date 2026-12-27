package cc.unitmesh.autodev.coding.models

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class ModelResolverTest {
    private val resolver = ModelResolver()

    private fun model(provider: String, id: String, rank: Double = 0.0) =
        ResolverModel(ModelKey(provider, id), "$provider/$id", rank = rank)

    @Test
    fun qualifiedReferenceHonorsLiteralIdsAndAuth() {
        val direct = model("local/host", "chat:exact")
        val gateway = model("gateway", "local/host/chat:exact")
        val catalog = listOf(direct, gateway)
        val request = ModelReferenceRequest("LOCAL/HOST/chat:exact:high", thinkingSuffix = ThinkingSuffix.STRICT)
        val result = assertIs<ModelReferenceResult.Match<String>>(
            resolver.resolveModelReference(request, catalog) { it == "gateway" }
        )
        assertSame(gateway, result.model)
        assertEquals("high", result.thinkingLevel)
        assertSame(direct, resolver.findExactModelReferenceMatch("local/host/chat:exact", catalog))
    }

    @Test
    fun scopeKeepsFirstThinkingLevelAndReportsAmbiguity() {
        val models = listOf(model("b", "chat[1m]"), model("a", "chat[1m]"), model("a", "nested/test-2"))
        val scope = resolver.resolveModelScopeFromModels(
            listOf("chat[1m]:high", "a/**/test-?:low", "a/chat[1m]:off", "missing"),
            models,
        )
        assertEquals(models, scope.scopedModels.map { it.model })
        assertEquals(listOf("high", "high", "low"), scope.scopedModels.map { it.thinkingLevel })
        assertEquals(listOf("ambiguous", "no-match"), scope.diagnostics.map { it.code })
    }

    @Test
    fun cliCustomIdsUseProviderDefaultsAndExplicitThinking() {
        val first = model("openai", "old")
        val default = model("openai", defaultModelPerProvider.getValue("openai"))
        val catalog = listOf(first, default)
        val options = resolver.resolveCliModel("OPENAI", "openai/custom:high", "low", false, catalog) { false }
        assertSame(default, options.model)
        assertEquals("custom:high", options.customId)
        assertEquals(true, options.enableReasoning)
        assertNull(options.thinkingLevel)
    }

    @Test
    fun initialSelectionUsesHostRefreshOnceAndPerModelThinking() = runTest {
        val recommended = model("custom", "recommended")
        val attempts = mutableListOf<String>()
        val catalog = object : InitialModelCatalog<String> {
            override fun hasConfiguredAuth(provider: String) = provider == "custom"
            override fun getModel(provider: String, id: String): ResolverModel<String>? = null
            override fun availableSnapshot() = if (attempts.isEmpty()) emptyList() else listOf(recommended)
            override fun recommendedModelId(provider: String) = recommended.id
            override fun refreshableProviders() = mapOf("custom" to "Custom")
            override suspend fun refresh(provider: String): CatalogRefresh {
                attempts += provider
                return CatalogRefresh.SUCCESS
            }
        }
        val result = findInitialModel(
            InitialModelOptions(
                sessionModel = ModelKey("custom", "missing"),
                defaultProvider = "custom",
                defaultModelId = "also-missing",
                modelThinkingLevel = { if (it == recommended.value) "high" else null },
            ),
            catalog,
        )
        assertEquals(listOf("custom"), attempts)
        assertSame(recommended, result.model)
        assertEquals("high", result.thinkingLevel)
        assertEquals("Could not restore model custom/missing.", result.fallbackMessage)
    }
}
