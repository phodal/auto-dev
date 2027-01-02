package cc.unitmesh.autodev.context

data class TaskIntent(val history: Boolean, val rules: Boolean) {
    fun mode(): String = when {
        history && !rules -> "why"
        !history && rules -> "should"
        else -> "what"
    }
}

private data class Role(val form: String, val role: String, val kind: String)

/** Compact bilingual cues for auto intent. Independent of Memora's CC BY-SA tables. */
private val ROLES = listOf(
    Role("why", "why", "cue"),
    Role("reason", "why", "noun"),
    Role("reasons", "why", "plural"),
    Role("cause", "why", "noun"),
    Role("causes", "why", "plural"),
    Role("history", "why", "noun"),
    Role("regression", "why", "noun"),
    Role("为什么", "why", "cue"),
    Role("为何", "why", "cue"),
    Role("原因", "why", "noun"),
    Role("理由", "why", "noun"),
    Role("历史", "why", "noun"),
    Role("回归", "why", "noun"),
    Role("should", "should", "cue"),
    Role("must", "should", "cue"),
    Role("rule", "should", "noun"),
    Role("rules", "should", "plural"),
    Role("convention", "should", "noun"),
    Role("policy", "should", "noun"),
    Role("应该", "should", "cue"),
    Role("应当", "should", "cue"),
    Role("必须", "should", "cue"),
    Role("约定", "should", "noun"),
    Role("规则", "should", "noun"),
    Role("规范", "should", "noun"),
)

internal fun resolveIntent(hint: String, query: String): TaskIntent {
    when (hint) {
        "what" -> return TaskIntent(history = false, rules = false)
        "why" -> return TaskIntent(history = true, rules = false)
        "should" -> return TaskIntent(history = false, rules = true)
        "auto" -> Unit
        else -> throw ContextEngineException("intent 须为 auto、what、why 或 should")
    }
    val prose = query.lowercase()
    var history = false
    var rules = false
    for (role in ROLES) {
        var from = 0
        while (true) {
            val start = prose.indexOf(role.form, from)
            if (start < 0) break
            val end = start + role.form.length
            val ascii = role.form.all { it.code < 128 }
            val leftOk = !ascii || start == 0 || !prose[start - 1].isLetterOrDigit()
            val rightOk = !ascii || end == prose.length || !prose[end].isLetterOrDigit()
            if (leftOk && rightOk) {
                val tail = prose.substring(end).trimStart()
                val next = tail.split(Regex("\\s+"), limit = 2).firstOrNull().orEmpty()
                val skipReason = role.role == "why" && role.kind == "noun" &&
                    role.form in setOf("reason", "reasons", "cause", "causes") &&
                    next.isNotEmpty() && next !in setOf("for", "of")
                if (!skipReason) {
                    history = history || role.role == "why"
                    rules = rules || role.role == "should"
                }
            }
            from = start + 1
        }
    }
    return TaskIntent(history, rules)
}
