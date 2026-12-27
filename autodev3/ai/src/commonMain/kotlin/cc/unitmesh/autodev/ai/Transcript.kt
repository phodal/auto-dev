package cc.unitmesh.autodev.ai

import kotlinx.serialization.json.*

enum class ToolHistorySupport { NONE, ADDITIONS, CHANGES }
data class ToolProjection(val requestTools: List<JsonObject>, val foldedSystemMessages: Int)
data class ToolChanges(val added: List<JsonObject>, val removed: List<String>)

/** Replays the tool loadout from system messages without serializing executable code. */
object Transcript {
    fun initial(prompt: String?, tools: List<ToolDeclaration>): Message? {
        if (prompt.isNullOrEmpty() && tools.isEmpty()) return null
        return Message(buildJsonObject {
            put("role", "system")
            put("content", prompt.orEmpty())
            if (tools.isNotEmpty()) put("toolsAdded", JsonArray(tools.map { it.toJson() }))
            put("timestamp", 0)
        })
    }

    fun tools(messages: List<Message>): Map<String, JsonObject> {
        val active = linkedMapOf<String, JsonObject>()
        for (message in messages) {
            if (message.role != "system") continue
            for (ref in message.fields.objects("toolsRemoved")) active.remove(ref.string("name"))
            for (tool in message.fields.objects("toolsAdded")) active[tool.getValue("name").jsonPrimitive.content] = tool
        }
        return active
    }

    fun currentSystem(messages: List<Message>): Message? {
        val system = messages.filter { it.role == "system" }
        if (system.isEmpty()) return null
        val sections = linkedMapOf<String, JsonElement>()
        for (message in system) {
            val changes = message.fields["sections"] as? JsonObject ?: continue
            for ((key, value) in changes) {
                if (value == JsonNull) sections.remove(key) else sections[key] = value
            }
        }
        val declarations = tools(system)
        return Message(buildJsonObject {
            put("role", "system")
            put("content", system.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n\n"))
            put("timestamp", system.first().fields["timestamp"] ?: JsonPrimitive(0))
            if (sections.isNotEmpty()) put("sections", JsonObject(sections))
            if (declarations.isNotEmpty()) put("toolsAdded", JsonArray(declarations.values.toList()))
        })
    }

    fun systemPrompt(messages: List<Message>): String {
        val head = currentSystem(messages) ?: return ""
        val sections = (head.fields["sections"] as? JsonObject)?.values.orEmpty()
        return (listOf(head.text) + sections.map { it.jsonPrimitive.content })
            .filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    fun collapse(messages: List<Message>): List<Message> =
        listOfNotNull(currentSystem(messages)) + messages.filter { it.role != "system" }

    /** Replace the prompt for one provider request without modifying the replayable section history. */
    fun withSystemPrompt(messages: List<Message>, prompt: String): List<Message> {
        val current = currentSystem(messages)?.fields
        val head = Message(buildJsonObject {
            put("role", "system")
            put("content", prompt)
            current?.get("toolsAdded")?.let { put("toolsAdded", it) }
            put("timestamp", current?.get("timestamp") ?: JsonPrimitive(nowMs()))
        })
        return listOf(head) + messages.filter { it.role != "system" }
    }

    fun renderUpdate(message: Message): String = buildList {
        if (message.text.isNotEmpty()) add(message.text)
        for ((name, text) in (message.fields["sections"] as? JsonObject).orEmpty()) {
            if (text == JsonNull) add("Removed system prompt section \"$name\".")
            else add("Updated system prompt section \"$name\":\n\n${text.jsonPrimitive.content}")
        }
    }.joinToString("\n\n")

    fun changes(previous: Map<String, JsonObject>, executable: List<ToolDeclaration>): ToolChanges {
        val now = executable.associate { it.name to it.toJson() }
        return ToolChanges(
            now.filter { (name, tool) -> previous[name] != tool }.values.toList(),
            previous.filter { (name, tool) -> now[name] != tool }.keys.toList()
        )
    }

    fun hasRedefinitions(messages: List<Message>): Boolean {
        val seen = mutableMapOf<String, JsonObject>()
        for (message in messages) {
            if (message.role != "system") continue
            for (tool in message.fields.objects("toolsAdded")) {
                val previous = seen.put(requireNotNull(tool.string("name")), tool)
                if (previous != null && previous != tool) return true
            }
        }
        return false
    }

    private fun lastNonAdditive(system: List<Message>): Int {
        val seen = mutableSetOf<String>()
        var last = -1
        for ((i, message) in system.withIndex()) {
            if (message.fields.objects("toolsRemoved").isNotEmpty()) last = i
            for (tool in message.fields.objects("toolsAdded")) {
                if (!seen.add(requireNotNull(tool.string("name")))) last = i
            }
        }
        return last
    }

    fun hasNonAdditiveChanges(messages: List<Message>) = lastNonAdditive(messages.filter { it.role == "system" }) >= 0

    /** Providers supporting only additions need the state through the last removal or redeclaration. */
    fun projectTools(messages: List<Message>, support: ToolHistorySupport): ToolProjection {
        val system = messages.filter { it.role == "system" }
        val count = when (support) {
            ToolHistorySupport.NONE -> system.size
            ToolHistorySupport.ADDITIONS -> maxOf(
                if (messages.firstOrNull()?.role == "system") 1 else 0, lastNonAdditive(system) + 1
            )
            ToolHistorySupport.CHANGES -> 0
        }
        return ToolProjection(tools(system.take(count)).values.toList(), count)
    }

    fun declare(
        previous: List<Message>,
        pending: List<Message>,
        executable: List<ToolDeclaration>
    ): List<Message> {
        val index = pending.indexOfLast { it.role == "system" }
        val base = pending.toMutableList()
        if (index >= 0) {
            val fields = base[index].fields
            if ("toolsAdded" in fields || "toolsRemoved" in fields) {
                base[index] = Message(JsonObject(fields - "toolsAdded" - "toolsRemoved"))
            }
        }
        val (added, removed) = changes(tools(previous + base), executable)
        if (added.isEmpty() && removed.isEmpty()) {
            val fields = pending.getOrNull(index)?.fields
            if (fields == null || (fields.objects("toolsAdded").isEmpty() && fields.objects("toolsRemoved").isEmpty())) {
                return pending
            }
            return base
        }

        val update = Message(buildJsonObject {
            if (index >= 0) base[index].fields.forEach { (key, value) -> put(key, value) }
            else {
                put("role", "system")
                put("content", "")
                put("timestamp", nowMs())
            }
            if (added.isNotEmpty()) put("toolsAdded", JsonArray(added.toList()))
            if (removed.isNotEmpty()) putJsonArray("toolsRemoved") {
                removed.forEach { name -> addJsonObject { put("name", name) } }
            }
        })
        if (index >= 0) base[index] = update else base.add(0, update)
        return base
    }
}
