package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

enum class Exposure(val value: String) {
    DIRECT("direct"), MODEL_ONLY("model-only"), DEFERRED("deferred"), CODEMODE("codemode"), HIDDEN("hidden");

    companion object {
        fun parse(value: String?) = if (value == null) DIRECT else entries.firstOrNull { it.value == value }
            ?: throw IllegalArgumentException("Unknown tool exposure: $value")
    }
}

data class ToolAccess(val name: String, val exposure: Exposure = Exposure.DIRECT, val defaultActive: Boolean = true) {
    init { require(name.isNotBlank()) }
    val activateOnRegistration get() = defaultActive && exposure in setOf(Exposure.DIRECT, Exposure.MODEL_ONLY)
}

private fun namePatterns(patterns: List<String>) = patterns.map { pattern ->
    Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) })
}

/** A host can narrow its existing registrations. Selection never creates new capabilities. */
class ToolSelection(allowed: List<String>? = null, excluded: List<String> = emptyList()) {
    private val include = allowed?.let(::namePatterns)
    private val exclude = namePatterns(excluded)

    fun allows(name: String) = (include == null || include.any { it.matches(name) }) && exclude.none { it.matches(name) }

    /** Preserve the order of retained entries to avoid sending an unnecessary system prompt patch. */
    fun select(tools: List<ToolAccess>, previous: List<String>, requested: List<String>): List<String> {
        val available = tools.filter { it.exposure != Exposure.HIDDEN && allows(it.name) }.map { it.name }.toSet()
        val names = requested.filterTo(linkedSetOf()) { it in available }
        return previous.filter { it in names } + (names - previous.toSet())
    }

    fun callable(tools: List<ToolAccess>, active: List<String>): List<String> = tools.filter { tool ->
        allows(tool.name) && when (tool.exposure) {
            Exposure.DIRECT -> tool.name in active
            Exposure.DEFERRED, Exposure.CODEMODE -> true
            Exposure.MODEL_ONLY, Exposure.HIDDEN -> false
        }
    }.map { it.name }
}

/** Projection only. Nested tools can use the full registry, and history keeps the original declarations. */
fun hideToolDeclarations(messages: List<Message>, names: Set<String>): List<Message> {
    if (names.isEmpty()) return messages
    return messages.map { message ->
        if (message.role != "system") return@map message
        val fields = message.fields.toMutableMap()
        for (key in listOf("toolsAdded", "toolsRemoved")) {
            if (key !in fields) continue
            val visible = message.fields.objects(key).filterNot { it.string("name") in names }
            if (visible.isEmpty()) fields.remove(key) else fields[key] = JsonArray(visible)
        }
        Message(JsonObject(fields))
    }
}
