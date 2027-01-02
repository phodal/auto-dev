package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.host.harness.HarnessTreeCheck
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

private val TREE_JSON = Json { prettyPrint = true }

/**
 * Write a complete candidate tree, extend manifest.skills, then validate with the original loader.
 * The destination directory must not already exist.
 */
fun writeHarnessCandidate(
    directory: Path,
    tree: Map<String, String>,
    workspace: Path? = null,
): Map<String, String> {
    val output = directory.toAbsolutePath().normalize()
    require(!Files.exists(output, NOFOLLOW_LINKS)) { "Harness 输出必须是尚不存在的目录" }
    val parent = output.parent ?: throw IllegalArgumentException("Harness 输出需要父目录")
    require(Files.isDirectory(parent, NOFOLLOW_LINKS) && !Files.isSymbolicLink(parent)) { "Harness 输出的父目录无效" }
    val destination = parent.toRealPath().resolve(output.fileName)
    require(!Files.isSymbolicLink(destination)) { "不允许使用符号链接" }
    if (workspace != null) requireOutside(workspace.toRealPath(), destination, "Harness 目录必须位于工作区之外")
    val installed = materializeHarnessTree(tree)
    Files.createDirectory(destination)
    try {
        writeHarnessFiles(destination, installed)
        loadExecutionHarness(destination, workspace)
        return installed
    } catch (failure: Throwable) {
        destination.toFile().deleteRecursively()
        throw failure
    }
}

/** Temporary materialise-and-load check for [cc.unitmesh.autodev.host.harness.runHarnessTask]. */
fun loadableHarnessCheck(workspace: Path? = null): HarnessTreeCheck = HarnessTreeCheck { tree ->
    val scratch = Files.createTempDirectory("autodev-harness-check-")
    try {
        writeHarnessCandidate(scratch.resolve("tree"), tree, workspace)
    } finally {
        scratch.toFile().deleteRecursively()
    }
}

internal fun materializeHarnessTree(tree: Map<String, String>): Map<String, String> {
    val installed = linkedMapOf<String, String>()
    for ((path, content) in tree) {
        require(allowedFile(path)) { "不允许的 Harness 文件路径" }
        require('\u0000' !in content) { "路径或内容非法" }
        installed[path] = content
    }
    val manifestText = installed["manifest.json"] ?: throw IllegalArgumentException("缺少必需的 Harness 文件：manifest.json")
    val manifest = try {
        Json.parseToJsonElement(manifestText).jsonObject
    } catch (_: Exception) {
        throw IllegalArgumentException("Harness 清单不是 JSON 对象")
    }
    val listed = manifest["skills"]?.jsonArray?.map {
        val name = it.jsonPrimitive
        require(name.isString) { "清单中的技能名称无效" }
        name.content
    } ?: throw IllegalArgumentException("Harness 清单缺少 skills 列表")
    val present = installed.keys.filter { it.startsWith("skills/") && it.endsWith("/SKILL.md") }
        .map { it.split("/")[1] }
        .toSet()
    val added = (present - listed.toSet()).sorted()
    if (added.isNotEmpty()) {
        val updated = JsonObject(manifest + ("skills" to buildJsonArray {
            listed.forEach { add(JsonPrimitive(it)) }
            added.forEach { add(JsonPrimitive(it)) }
        }))
        installed["manifest.json"] = TREE_JSON.encodeToString(JsonObject.serializer(), updated) + "\n"
    }
    return installed
}

private fun writeHarnessFiles(destination: Path, tree: Map<String, String>) {
    for (name in listOf("tools", "skills")) Files.createDirectory(destination.resolve(name))
    for ((relative, content) in tree) {
        require(allowedFile(relative)) { "不允许的 Harness 文件路径" }
        val target = destination.resolve(relative).normalize()
        require(target.startsWith(destination) && target != destination) { "路径或内容非法" }
        val parent = target.parent
        if (parent != destination && !Files.exists(parent, NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(parent.parent) && parent.parent.startsWith(destination)) { "路径或内容非法" }
            Files.createDirectory(parent)
        }
        require(!Files.isSymbolicLink(parent) && Files.isDirectory(parent, NOFOLLOW_LINKS)) { "不允许使用符号链接" }
        Files.write(target, content.encodeToByteArray(throwOnInvalidSequence = true), CREATE_NEW, WRITE)
    }
}

internal fun requireLibraryId(value: String, label: String) {
    require(value.length in 1..64 && LIBRARY_ID.matches(value)) { "${label}无效" }
}

internal val LIBRARY_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
