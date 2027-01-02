package cc.unitmesh.autodev.host.harness

import cc.unitmesh.autodev.coding.resources.parseFrontmatter
import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val HARNESS_EVOLUTION_MAX_K = 5
internal const val HARNESS_EVOLUTION_MAX_FILE_BYTES = 65536
internal const val HARNESS_EVOLUTION_MAX_SKILLS = 64
internal const val HARNESS_EVOLUTION_MAX_TREE_BYTES = 4 * 1024 * 1024

private val FIXED_FILES = setOf("manifest.json", "preamble.md", "addendum.md", "guardrails.md", "memory.md")
private val TOOL_PATH = Regex("^tools/[a-z][a-z0-9_-]*\\.md$")
private val SKILL_PATH = Regex("^skills/([a-z0-9]+(?:-[a-z0-9]+)*)/SKILL\\.md$")
private val EVIDENCE_REF = Regex("([a-z]+[0-9]+):([LD])([1-9][0-9]{0,7})")
private val UUID = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")

/** Format or validation failure that may be retried once. */
internal class HarnessReject(message: String) : IllegalArgumentException(message)

internal fun freezeHarnessTree(tree: Map<String, String>): Map<String, String> {
    val frozen = linkedMapOf<String, String>()
    for ((path, content) in tree) {
        checkHarnessText(path, content, base = true)
        if (!allowedHarnessPath(path)) throw IllegalArgumentException("不允许的路径: $path")
        frozen[path] = content
    }
    return frozen
}

internal fun allowedHarnessPath(path: String): Boolean =
    path in FIXED_FILES || TOOL_PATH.matches(path) || SKILL_PATH.matches(path)

internal fun checkHarnessText(path: String, content: String, base: Boolean) {
    fun fail(message: String): Nothing =
        if (base) throw IllegalArgumentException(message) else throw HarnessReject(message)
    if ('\u0000' in path || '\u0000' in content || path.startsWith("/") || ".." in path.split("/")) {
        fail("路径或内容非法")
    }
    val size = utf8Size(content) ?: fail("文件内容无法编码为 UTF-8")
    if (size > HARNESS_EVOLUTION_MAX_FILE_BYTES) fail("修改超过字节限制")
}

internal fun utf8Size(text: String): Int? = try {
    text.encodeToByteArray(throwOnInvalidSequence = true).size
} catch (_: Exception) {
    null
}

/** Editors can replace existing text components or add skills. The host owns the manifest. */
fun validateHarnessPatch(patch: Map<String, String>, start: Map<String, String>) {
    for ((path, content) in patch) {
        checkHarnessText(path, content, base = false)
        if (path == "manifest.json") throw HarnessReject("manifest.json 只读")
        if (path in start) {
            if (!allowedHarnessPath(path)) throw HarnessReject("不能修改路径: $path")
        } else if (!SKILL_PATH.matches(path)) {
            throw HarnessReject("只能修改已有文件或新增安全技能路径: $path")
        }
        if (path.endsWith("/SKILL.md")) checkSkillDocument(path, content)
    }
    val names = start.keys + patch.keys
    if (names.count { it.startsWith("skills/") } > HARNESS_EVOLUTION_MAX_SKILLS) {
        throw HarnessReject("技能数量超过上限")
    }
    val merged = start + patch
    val total = merged.values.sumOf { utf8Size(it) ?: throw HarnessReject("文件内容无法编码为 UTF-8") }
    if (total + 8192 > HARNESS_EVOLUTION_MAX_TREE_BYTES) throw HarnessReject("配置树过大，请缩小改动")
}

private fun checkSkillDocument(path: String, content: String) {
    val name = path.split('/')[1]
    val skill = try {
        parseFrontmatter(content)
    } catch (_: IllegalArgumentException) {
        throw HarnessReject("技能头部无法解析，请核对 name 和 description")
    }
    fun field(key: String) = (skill.frontmatter[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val description = field("description").orEmpty()
    if (name.length > 64 || field("name") != name || description.isBlank() || description.length > 1024 ||
        skill.body.isBlank() || skill.frontmatter.keys != setOf("name", "description")
    ) {
        throw HarnessReject("技能需包含与目录一致的 name、简短 description 和非空正文，不能增加其他字段")
    }
}

internal fun checkEvidence(evidence: JsonElement?, records: Map<String, HarnessRecord>): List<String> {
    val array = evidence as? JsonArray ?: throw HarnessReject("evidence 必须是字符串列表")
    val checked = mutableListOf<String>()
    for (item in array) {
        val primitive = item as? JsonPrimitive
        if (primitive == null || !primitive.isString) throw HarnessReject("evidence 必须是字符串列表")
        resolveHarnessEvidence(records, primitive.content)
        checked += primitive.content
    }
    return checked
}

/** Resolve a visible evidence address to the original non-blank line. */
fun resolveHarnessEvidence(records: Map<String, HarnessRecord>, evidence: String): String {
    val match = EVIDENCE_REF.matchEntire(evidence) ?: throw HarnessReject("证据格式无效: $evidence")
    val record = records[match.groupValues[1]] ?: throw HarnessReject("证据不可见或不存在: $evidence")
    val text = if (match.groupValues[2] == "L") record.trajectory else record.deliverable
    return text.lineSequence().elementAtOrNull(match.groupValues[3].toInt() - 1)?.takeIf { it.isNotBlank() }
        ?: throw HarnessReject("证据行号无效或为空行: $evidence")
}

internal fun requireExactKeys(raw: JsonObject, keys: Set<String>): JsonObject {
    if (raw.keys != keys) throw HarnessReject("回复字段必须精确匹配")
    return raw
}

internal fun jsonStringMap(raw: JsonElement?): Map<String, String> {
    val obj = raw as? JsonObject ?: throw HarnessReject("patch 或 reason 类型无效")
    val patch = linkedMapOf<String, String>()
    for ((path, value) in obj) {
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) throw HarnessReject("路径和内容必须是字符串")
        patch[path] = primitive.content
    }
    return patch
}

internal fun sameBehavior(left: HarnessRecord, right: HarnessRecord): Boolean =
    behavior(left) == behavior(right)

private fun behavior(record: HarnessRecord): Any {
    val events = record.trajectory.lines().map { UUID.replace(it, "") }
    val actions = events.filter { it.startsWith("[ACTION]") }
    if (actions.isEmpty()) return events
    val errors = events.filter { it.startsWith("[ERROR]") }.sorted()
    return actions to errors
}

internal fun anonymousLabels(taskId: String, labels: List<String>): Map<String, String> {
    val order = labels.shuffled(Random(taskId.hashCode()))
    return order.mapIndexed { index, label -> ('A' + index).toString() to label }.toMap()
}
