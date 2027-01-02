package cc.unitmesh.autodev.cli

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW

internal data class EvolutionTask(val name: String, val domain: String, val prompt: String, val source: Map<String, String>)

private val identifier = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

internal fun readEvolutionTasks(file: Path): List<EvolutionTask> {
    require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "任务流必须是普通文件" }
    val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(8_000_001) }
    require(bytes.size <= 8_000_000) { "任务流不得超过 8 MB" }
    val rows = try {
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonArray
    } catch (_: Exception) {
        throw IllegalArgumentException("任务流必须是 UTF-8 JSON 数组")
    }
    val names = mutableSetOf<String>()
    require(rows.isNotEmpty()) { "任务流为空" }
    return rows.map { row ->
        val obj = row.jsonObject
        require(obj.keys == setOf("name", "domain", "prompt", "source")) { "每题只接受 name、domain、prompt 和 source" }
        fun value(item: JsonElement): String {
            val field = item.jsonPrimitive
            require(field.isString && '\u0000' !in field.content) { "任务字段必须为文本" }
            return field.content
        }
        fun id(key: String) = value(obj.getValue(key)).also {
            require(it.length <= 64 && identifier.matches(it)) { "名称只允许小写字母、数字和连字符" }
        }
        val name = id("name")
        require(names.add(name)) { "任务名不能重复" }
        val prompt = value(obj.getValue("prompt"))
        require(prompt.isNotBlank()) { "任务正文为空" }
        val source = obj.getValue("source").jsonObject.mapValues { (path, content) ->
            require(path.none { it.isISOControl() || it in "\\:" } &&
                path.split('/').all { it.isNotBlank() && !it.startsWith('.') && !it.endsWith(' ') }) {
                "源文件必须是普通相对路径，不接受隐藏文件"
            }
            value(content)
        }
        require(source.size in 1..128 && source.values.sumOf { it.encodeToByteArray().size } <= 100_000) {
            "每题需要 1 至 128 个文本文件，合计不超过 100 KB"
        }
        EvolutionTask(name, id("domain"), prompt, source)
    }
}

internal fun writeSources(root: Path, files: Map<String, String>) {
    Files.createDirectory(root)
    for ((name, content) in files) {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, content, CREATE_NEW)
    }
}

// Keep exact file contents, including trailing newlines. A null value represents deletion.
internal fun readSources(root: Path): Map<String, String> {
    val files = linkedMapOf<String, String>()
    var bytes = 0L
    Files.walk(root).use { entries ->
        for (file in entries.sorted()) {
            if (Files.isDirectory(file, NOFOLLOW_LINKS)) continue
            require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "工作区出现特殊文件" }
            bytes += Files.size(file)
            require(bytes <= 2_000_000) { "工作区交付物超过大小上限" }
            val path = root.relativize(file).joinToString("/")
            files[path] = Files.readString(file)
        }
    }
    return files
}

internal fun changedSources(files: Map<String, String>, original: Map<String, String>): JsonObject = buildJsonObject {
    for ((name, content) in files) if (content != original[name]) put(name, content)
    for (name in original.keys - files.keys) put(name, JsonNull)
}
