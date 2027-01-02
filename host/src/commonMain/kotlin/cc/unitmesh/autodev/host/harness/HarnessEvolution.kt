package cc.unitmesh.autodev.host.harness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Trajectory and deliverable captured from one isolated harness execution. */
data class HarnessRecord(
    val trajectory: String,
    val deliverable: String,
)

/** Frozen experience written only after a task has been adopted. */
data class HarnessEntry(
    val taskId: String,
    val harness: Map<String, String>,
    val cue: String,
    val lesson: String,
    val evidence: List<String>,
)

/** Complete task outcome. Only the caller persists [entry]. */
data class HarnessTaskResult(
    val records: Map<String, HarnessRecord>,
    val trees: Map<String, Map<String, String>>,
    val chosen: String,
    val entry: HarnessEntry?,
    val decisions: JsonObject,
)

/** Optional host check that a candidate tree can be loaded by the original loader. */
fun interface HarnessTreeCheck {
    fun check(tree: Map<String, String>)
}

/**
 * Two-layer harness evolution for one task. Inputs are copied before callbacks.
 * The library snapshot stays frozen for the whole task.
 */
suspend fun runHarnessTask(
    taskId: String,
    task: String,
    base: Map<String, String>,
    library: List<HarnessEntry>,
    execute: suspend (label: String, tree: Map<String, String>) -> HarnessRecord,
    improve: suspend (stage: String, context: JsonObject) -> JsonObject,
    k: Int = 1,
    mode: String = "parallel",
    adopt: (suspend (label: String) -> Unit)? = null,
    checkTree: HarnessTreeCheck? = null,
): HarnessTaskResult {
    if (k !in 1..HARNESS_EVOLUTION_MAX_K || mode !in setOf("parallel", "sequential")) {
        throw IllegalArgumentException("k 必须是 1 到 5 的整数，模式为 parallel 或 sequential")
    }
    val frozenBase = freezeHarnessTree(base)
    checkTree?.let { invokeCheck(it, frozenBase, base = true) }
    val frozenLibrary = library.map { entry ->
        HarnessEntry(entry.taskId, entry.harness.toMap(), entry.cue, entry.lesson, entry.evidence.toList())
    }
    val common = buildJsonObject {
        put("task", task)
        put("library", buildJsonArray { frozenLibrary.forEach { add(it.toJson()) } })
    }
    val records = linkedMapOf<String, HarnessRecord>()
    val trees = linkedMapOf<String, Map<String, String>>()
    val decisions = Decisions()

    suspend fun roll(label: String, tree: Map<String, String>) {
        val snapshot = tree.toMap()
        trees[label] = snapshot
        records[label] = execute(label, snapshot.toMap()).copy()
    }

    suspend fun edit(
        label: String,
        current: Map<String, String>,
        visible: Map<String, HarnessRecord>,
        references: List<String>,
        candidates: Map<String, JsonObject>? = null,
        history: JsonObject? = null,
    ): JsonObject {
        val ctx = buildJsonObject {
            common.forEach { (key, value) -> put(key, value) }
            put("harness", current.toJson())
            put("records", visible.toRecordsJson())
            if (candidates != null) put("candidates", candidates.toJsonObject())
            if (history != null) put("prior", history)
        }
        val parsed = ask(label, ctx, improve, decisions) { raw ->
            parseEdit(raw, visible, current, references, candidates, checkTree)
        }
        val reply = parsed ?: run {
            decisions.fallbacks += label
            buildJsonObject {
                put("patch", JsonObject(emptyMap()))
                put("reason", decisions.retries.last().string("reason"))
                put("evidence", JsonArray(emptyList()))
                put("fallback", true)
            }
        }
        decisions.stages[label] = reply
        return reply
    }

    for (i in 1..k) roll("base$i", frozenBase)
    val bases = records.toMap()
    val wide = mode == "parallel"
    var current = frozenBase
    var history: JsonObject? = null
    val finals = mutableListOf<String>()
    val steps = if (wide) 1 else k
    for (step in 1..steps) {
        val indexes = if (wide) 1..k else step..step
        val references = if (step == 1) bases.keys.toList() else listOf(finals.last())
        // No proposal can see its siblings. Do not start probing until the set is complete.
        val candidates = linkedMapOf<String, JsonObject>()
        for (role in listOf("inv", "dom")) {
            for (index in indexes) {
                val label = "$role$index"
                candidates[label] = edit(label, current, records, references, history = history)
            }
        }
        for ((label, proposal) in candidates) {
            roll(label, current + jsonStringMap(proposal["patch"]))
        }
        val pool = records.toMap()
        for (index in indexes) {
            val label = if (wide) "agg$index" else "c$index"
            val proposal = edit(label, current, pool, references, candidates, history)
            roll(label, current + jsonStringMap(proposal["patch"]))
            finals += label
        }
        if (!wide) {
            current = trees.getValue(finals.last())
            history = buildJsonObject {
                put("label", finals.last())
                put("decisions", decisions.stages.toJsonObject())
            }
        }
    }

    val chosen = blindChoice(taskId, task, finals.associateWith { records.getValue(it) }, improve, decisions)
    adopt?.invoke(chosen)
    if (records.getValue(chosen).deliverable.isBlank()) {
        decisions.missingDeliverable = true
        decisions.reflect = buildJsonObject {
            put("status", "NO_ENTRY")
            put("reason", "未完成交付，跳过反思")
        }
        return HarnessTaskResult(records.toMap(), trees.toMap(), chosen, null, decisions.toJson())
    }
    val reflectCtx = buildJsonObject {
        common.forEach { (key, value) -> put(key, value) }
        put("chosen", chosen)
        put("harness", trees.getValue(chosen).toJson())
        put("initial", frozenBase.toJson())
        put("records", records.toRecordsJson())
        put("candidates", decisions.stages.toJsonObject())
        put("selection", decisions.selection ?: JsonObject(emptyMap()))
    }
    val reflection = ask("reflect", reflectCtx, improve, decisions) { raw -> parseReflect(raw, records) }
    val reason = entryBlock(reflection, chosen, records, trees)
    decisions.reflect = buildJsonObject {
        put("status", if (reason.isEmpty()) "ENTRY" else "NO_ENTRY")
        put("reason", reason)
    }
    val entry = if (reason.isNotEmpty() || reflection == null) {
        null
    } else {
        HarnessEntry(
            taskId = taskId,
            harness = trees.getValue(chosen).toMap(),
            cue = reflection.string("cue"),
            lesson = reflection.string("lesson"),
            evidence = reflection.strings("evidence"),
        )
    }
    return HarnessTaskResult(records.toMap(), trees.toMap(), chosen, entry, decisions.toJson())
}

private class Decisions {
    val stages = linkedMapOf<String, JsonObject>()
    val retries = mutableListOf<JsonObject>()
    val fallbacks = mutableListOf<String>()
    var selection: JsonObject? = null
    var missingDeliverable = false
    var reflect: JsonObject? = null

    fun toJson(): JsonObject = buildJsonObject {
        put("stages", stages.toJsonObject())
        put("retries", buildJsonArray { retries.forEach { add(it) } })
        put("fallbacks", buildJsonArray { fallbacks.forEach { add(JsonPrimitive(it)) } })
        selection?.let { put("selection", it) }
        if (missingDeliverable) put("missing_deliverable", true)
        reflect?.let { put("reflect", it) }
    }
}

private suspend fun ask(
    stage: String,
    ctx: JsonObject,
    improve: suspend (String, JsonObject) -> JsonObject,
    decisions: Decisions,
    parse: (JsonObject) -> JsonObject,
): JsonObject? {
    var last = ""
    for (attempt in 1..2) {
        val payload = buildJsonObject {
            ctx.forEach { (key, value) -> put(key, value) }
            if (stage != "select") {
                put("attempt", attempt)
                if (last.isNotEmpty()) put("rejection", last)
            }
        }
        val raw = improve(stage, payload)
        try {
            return parse(raw)
        } catch (rejected: HarnessReject) {
            last = rejected.message.orEmpty()
            decisions.retries += buildJsonObject {
                put("stage", stage)
                put("reason", last)
            }
        }
    }
    return null
}

private fun parseEdit(
    raw: JsonObject,
    visible: Map<String, HarnessRecord>,
    start: Map<String, String>,
    refs: List<String>,
    cands: Map<String, JsonObject>?,
    checkTree: HarnessTreeCheck?,
): JsonObject {
    requireExactKeys(raw, setOf("patch", "reason", "evidence"))
    val patchElement = raw["patch"]
    val reasonElement = raw["reason"]
    if (patchElement !is JsonObject || reasonElement !is JsonPrimitive || !reasonElement.isString) {
        throw HarnessReject("patch 或 reason 类型无效")
    }
    val patch = jsonStringMap(patchElement)
    val reason = reasonElement.content
    validateHarnessPatch(patch, start)
    val checked = checkEvidence(raw["evidence"], visible)
    if (patch.isNotEmpty()) {
        if (reason.isBlank() || checked.isEmpty()) throw HarnessReject("非空编辑需要非空 reason 与有效证据")
        if (cands != null) {
            val cited = checked.map { it.substringBeforeLast(":") }.toSet()
            val changed = cands.filter { (_, info) -> start + jsonStringMap(info["patch"]) != start }.keys
            if (refs.none { it in cited } || changed.isEmpty() || changed.none { it in cited }) {
                throw HarnessReject("合成非空改动必须引用参考执行和实际改动的候选")
            }
        }
        val merged = start + patch
        checkTree?.let { invokeCheck(it, merged, base = false) }
    }
    return buildJsonObject {
        put("patch", patch.toJson())
        put("reason", reason)
        put("evidence", buildJsonArray { checked.forEach { add(JsonPrimitive(it)) } })
    }
}

private suspend fun blindChoice(
    taskId: String,
    task: String,
    records: Map<String, HarnessRecord>,
    improve: suspend (String, JsonObject) -> JsonObject,
    decisions: Decisions,
): String {
    val finals = records.keys.toList()
    if (finals.size == 1) {
        decisions.selection = buildJsonObject {
            put("skipped", true)
            put("chosen", finals[0])
        }
        return finals[0]
    }
    val pool = finals.filter { records.getValue(it).deliverable.isNotBlank() }
    if (pool.isEmpty()) {
        decisions.selection = buildJsonObject {
            put("skipped", true)
            put("chosen", JsonNull)
            put("error", "没有可选择的交付结果")
        }
        return finals[0]
    }
    val mapping = anonymousLabels(taskId, pool)
    val ctx = buildJsonObject {
        put("task", task)
        put("deliverables", buildJsonObject {
            mapping.forEach { (alias, label) -> put(alias, records.getValue(label).deliverable) }
        })
    }
    val reply = ask("select", ctx, improve, decisions) { raw -> parseSelect(raw, mapping) }
    if (reply == null) {
        decisions.selection = buildJsonObject {
            put("error", "选择失败")
            put("anonymous", mapping.toJson())
        }
        throw IllegalArgumentException("选择失败")
    }
    val choice = reply.string("choice")
    val chosen = mapping.getValue(choice)
    decisions.selection = buildJsonObject {
        put("anonymous", mapping.toJson())
        put("choice", choice)
        put("chosen", chosen)
    }
    return chosen
}

private fun parseSelect(raw: JsonObject, mapping: Map<String, String>): JsonObject {
    requireExactKeys(raw, setOf("choice"))
    val choice = raw["choice"] as? JsonPrimitive
    if (choice == null || !choice.isString || choice.content !in mapping) {
        throw HarnessReject("choice 必须是已提供且有交付的匿名编号")
    }
    return raw
}

private fun parseReflect(raw: JsonObject, records: Map<String, HarnessRecord>): JsonObject {
    if (raw.isEmpty()) return buildJsonObject { put("empty", true) }
    requireExactKeys(raw, setOf("cue", "lesson", "evidence"))
    val cue = raw["cue"] as? JsonPrimitive
    val lesson = raw["lesson"] as? JsonPrimitive
    if (cue == null || lesson == null || !cue.isString || !lesson.isString ||
        cue.content.isBlank() || lesson.content.isBlank()
    ) {
        throw HarnessReject("cue 与 lesson 必须是非空字符串")
    }
    val evidence = checkEvidence(raw["evidence"], records)
    if (evidence.isEmpty()) throw HarnessReject("反思证据不能为空")
    return buildJsonObject {
        put("cue", cue.content)
        put("lesson", lesson.content)
        put("evidence", buildJsonArray { evidence.forEach { add(JsonPrimitive(it)) } })
    }
}

private fun entryBlock(
    reply: JsonObject?,
    chosen: String,
    records: Map<String, HarnessRecord>,
    trees: Map<String, Map<String, String>>,
): String {
    if (reply == null || reply["empty"]?.let { (it as? JsonPrimitive)?.content == "true" } == true) {
        return "没有可迁移的经验"
    }
    if (records.getValue(chosen).deliverable.isBlank()) return "采纳结果缺少交付"
    val cited = reply.strings("evidence").map { it.substringBefore(":") }.toSet()
    if (chosen !in cited) return "反思未引用本次交付"
    val refs: List<String>
    val probes: List<String>
    if (chosen.startsWith("c")) {
        val step = chosen.drop(1).toInt()
        refs = if (step > 1) listOf("c${step - 1}") else records.keys.filter { it.startsWith("base") }
        probes = listOf("inv$step", "dom$step")
    } else {
        refs = records.keys.filter { it.startsWith("base") }
        probes = records.keys.filter { it.startsWith("inv") || it.startsWith("dom") }
    }
    val chosenTree = trees.getValue(chosen)
    for (ref in cited.intersect(refs.toSet())) {
        val retained = chosenTree.filter { (path, value) -> trees.getValue(ref)[path] != value }.keys
        if (retained.isEmpty() || sameBehavior(records.getValue(ref), records.getValue(chosen))) continue
        for (probe in cited.intersect(probes.toSet())) {
            val probeTree = trees.getValue(probe)
            val refTree = trees.getValue(ref)
            if (retained.any { probeTree[it] != refTree[it] } &&
                !sameBehavior(records.getValue(ref), records.getValue(probe))
            ) {
                return ""
            }
        }
    }
    return "缺少与采纳组件相关的参考、探测和交付对照"
}

private fun invokeCheck(check: HarnessTreeCheck, tree: Map<String, String>, base: Boolean) {
    try {
        check.check(tree.toMap())
    } catch (failure: IllegalArgumentException) {
        val message = failure.message ?: "配置树无法装载"
        if (base) throw IllegalArgumentException(message, failure)
        throw HarnessReject(message)
    }
}

private fun HarnessEntry.toJson(): JsonObject = buildJsonObject {
    put("task_id", taskId)
    put("harness", harness.toJson())
    put("cue", cue)
    put("lesson", lesson)
    put("evidence", buildJsonArray { evidence.forEach { add(JsonPrimitive(it)) } })
}

private fun Map<String, String>.toJson(): JsonObject = buildJsonObject {
    forEach { (key, value) -> put(key, value) }
}

private fun Map<String, JsonObject>.toJsonObject(): JsonObject = buildJsonObject {
    forEach { (key, value) -> put(key, value) }
}

private fun Map<String, HarnessRecord>.toRecordsJson(): JsonObject = buildJsonObject {
    forEach { (label, record) ->
        put(label, buildJsonObject {
            put("trajectory", record.trajectory)
            put("deliverable", record.deliverable)
        })
    }
}

private fun JsonObject.string(key: String): String =
    (this[key] as JsonPrimitive).content

private fun JsonObject.strings(key: String): List<String> =
    (this[key] as JsonArray).map { (it as JsonPrimitive).content }
