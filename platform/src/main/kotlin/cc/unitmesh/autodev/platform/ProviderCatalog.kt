package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

data class CatalogProvider(
    val name: String,
    val api: String,
    val baseUrl: String? = null,
    val defaultModel: String? = null,
) {
    fun toJson(): JsonObject = jsonOf(
        *buildList {
            add("name" to name)
            add("api" to api)
            if (baseUrl != null) add("base_url" to baseUrl)
            if (defaultModel != null) add("default_model" to defaultModel)
        }.toTypedArray(),
    )
}

/** Built-in model providers. Hosts still create org records and inject secrets at runtime. */
object ProviderCatalog {
    val entries: List<CatalogProvider> = listOf(
        CatalogProvider("openai", "openai-completions"),
        CatalogProvider("anthropic", "anthropic-messages"),
        CatalogProvider("openrouter", "openai-completions"),
        CatalogProvider("gemini", "google-generative", "https://generativelanguage.googleapis.com/v1beta"),
        CatalogProvider("bedrock", "bedrock-converse"),
        CatalogProvider("ollama", "openai-completions", "http://127.0.0.1:11434/v1"),
        CatalogProvider("litellm", "openai-completions"),
        CatalogProvider(
            name = "deepseek",
            api = "openai-completions",
            baseUrl = "https://api.deepseek.com",
            defaultModel = "deepseek-flash",
        ),
    )

    fun find(name: String): CatalogProvider? =
        entries.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun json(): JsonArray = JsonArray(entries.map { it.toJson() })
}
