package cc.unitmesh.autodev.codemode

import kotlinx.serialization.json.*

/** Progressive discovery over the tools the current session may call from guest code. */
class CodeModeDiscovery(private val tools: () -> List<GuestToolSpec>) {
    fun answer(name: String, args: JsonElement): JsonElement = when (name) {
        "searchTools" -> JsonPrimitive(searchTools(queryOf(args), limitOf(args)))
        "describeTool" -> JsonPrimitive(describeTool(nameOf(args)))
        "describeNamespace" -> JsonPrimitive(describeNamespace(nameOf(args)))
        "api" -> JsonPrimitive(api(args))
        else -> throw IllegalArgumentException("Unknown discovery helper: $name")
    }

    fun searchTools(query: String, limit: Int = 8): String {
        val ranked = rank(query).take(limit.coerceIn(1, 20))
        if (ranked.isEmpty()) return "No tools matched \"$query\"."
        return ranked.joinToString("\n") { tool ->
            val summary = tool.description.lineSequence().firstOrNull().orEmpty()
            if (summary.isBlank()) tool.name else "${tool.name}: $summary"
        }
    }

    fun describeTool(name: String): String {
        val tool = find(name) ?: return "Tool $name is not available in this session."
        return buildString {
            append(tool.name)
            if (tool.description.isNotBlank()) append(": ").append(tool.description)
            if (tool.parameters.isNotEmpty()) {
                append("\nparameters: ")
                append(tool.parameters)
            }
        }
    }

    fun describeNamespace(name: String): String {
        val prefix = normalize(namespaceOf(name).ifEmpty { name })
        val members = tools().filter { tool ->
            val namespace = namespaceOf(tool.name)
            namespace.isNotEmpty() && normalize(namespace) == prefix
        }
        if (members.isEmpty()) return "Namespace $name is not available in this session."
        return members.joinToString("\n") { "${it.name}: ${it.description.lineSequence().firstOrNull().orEmpty()}" }
    }

    fun api(args: JsonElement): String {
        val items = when (args) {
            is JsonArray -> args
            is JsonObject -> JsonArray(listOf(args))
            else -> JsonArray(listOf(args))
        }
        if (items.isEmpty()) {
            val catalog = tools()
            if (catalog.isEmpty()) return "No tools are available in this session."
            return catalog.joinToString("\n") { it.name }
        }
        return items.joinToString("\n\n") { item ->
            when (item) {
                is JsonObject -> {
                    val query = item.string("query")
                    val tool = item.string("name") ?: item.string("tool")
                    val namespace = item.string("namespace")
                    when {
                        query != null -> searchTools(query, item["limit"]?.jsonPrimitive?.intOrNull ?: 8)
                        tool != null -> describeTool(tool)
                        namespace != null -> describeNamespace(namespace)
                        else -> "Unsupported api() request."
                    }
                }
                is JsonPrimitive -> {
                    val text = item.content
                    find(text)?.let { describeTool(it.name) }
                        ?: describeNamespace(text).takeIf { !it.startsWith("Namespace ") }
                        ?: searchTools(text)
                }
                else -> "Unsupported api() request."
            }
        }
    }

    private fun rank(query: String): List<GuestToolSpec> {
        val needle = normalize(query)
        if (needle.isEmpty()) return tools()
        return tools().map { tool ->
            val hay = normalize(tool.name + " " + tool.description)
            val score = when {
                normalize(tool.name) == needle -> 3
                normalize(tool.name).contains(needle) -> 2
                hay.contains(needle) -> 1
                else -> 0
            }
            tool to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
    }

    private fun find(name: String): GuestToolSpec? {
        tools().firstOrNull { it.name == name }?.let { return it }
        val needle = normalize(name)
        return tools().firstOrNull { normalize(it.name) == needle }
            ?: tools().firstOrNull { tool ->
                val shortName = tool.name.substringAfter("__", missingDelimiterValue = tool.name)
                normalize(shortName) == needle
            }
    }

    private fun queryOf(args: JsonElement) = when (args) {
        is JsonArray -> args.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
        is JsonObject -> args.string("query").orEmpty()
        is JsonPrimitive -> args.content
        JsonNull -> ""
    }

    private fun limitOf(args: JsonElement) = when (args) {
        is JsonArray -> args.getOrNull(1)?.jsonPrimitive?.intOrNull ?: 8
        is JsonObject -> args["limit"]?.jsonPrimitive?.intOrNull ?: 8
        is JsonPrimitive, JsonNull -> 8
    }

    private fun nameOf(args: JsonElement) = when (args) {
        is JsonArray -> args.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
        is JsonObject -> args.string("name") ?: args.string("tool") ?: args.string("namespace").orEmpty()
        is JsonPrimitive -> args.content
        JsonNull -> ""
    }
}

internal fun namespaceOf(name: String) = name.substringBefore("__", missingDelimiterValue = "")

internal fun normalize(value: String) = value.lowercase().filter { it.isLetterOrDigit() }

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
