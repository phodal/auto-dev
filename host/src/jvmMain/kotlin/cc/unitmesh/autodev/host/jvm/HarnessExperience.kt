package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.host.harness.HarnessEntry
import cc.unitmesh.autodev.host.harness.HarnessRecord
import cc.unitmesh.autodev.host.harness.resolveHarnessEvidence
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

// File locks coordinate processes. Threads in one JVM would otherwise get OverlappingFileLockException.
private val libraryWriter = Any()
private val STORE_JSON = Json { prettyPrint = true }

/**
 * Domain-isolated experience library. `index.json` is the publication boundary.
 * Incomplete directories stay invisible.
 */
class HarnessExperienceLibrary(root: Path) {
    private val root: Path = prepareLibraryRoot(root)

    fun domains(): List<String> {
        rejectLibrarySymlink(this.root)
        return Files.list(this.root).use { stream ->
            stream.filter { Files.isDirectory(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
                .map { it.fileName.toString() }
                .filter { LIBRARY_ID.matches(it) && it.length <= 64 }
                .sorted()
                .toList()
        }
    }

    fun list(domain: String): List<String> = domainDir(domain, create = false)?.let(::readIndex).orEmpty()

    fun load(domain: String): List<HarnessEntry> {
        val folder = domainDir(domain, create = false) ?: return emptyList()
        return readIndex(folder).map { taskId -> readEntry(checkedEntry(folder, taskId), taskId) }
    }

    fun append(
        domain: String,
        entry: HarnessEntry,
        records: Map<String, HarnessRecord>,
    ) {
        requireLibraryId(domain, "领域名")
        requireLibraryId(entry.taskId, "任务名")
        require(entry.cue.isNotBlank() && entry.lesson.isNotBlank() && entry.evidence.isNotEmpty()) { "经验需要适用情境、教训和证据" }
        synchronized(libraryWriter) {
            rejectLibrarySymlink(root)
            FileChannel.open(root.resolve(".writer.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                channel.lock().use { publish(domainDir(domain, create = true)!!, entry, records) }
            }
        }
    }

    private fun publish(folder: Path, entry: HarnessEntry, records: Map<String, HarnessRecord>) {
        val published = readIndex(folder)
        require(entry.taskId !in published) { "经验库条目已存在" }
        val destination = folder.resolve(entry.taskId)
        require(!Files.exists(destination, NOFOLLOW_LINKS)) { "经验库条目已存在" }
        val pending = folder.resolve(".pending-${UUID.randomUUID()}")
        Files.createDirectory(pending)
        try {
            val installed = writeHarnessCandidate(pending.resolve("harness"), entry.harness)
            writeNewFile(pending.resolve("entry.json"), STORE_JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("task_id", entry.taskId)
                put("cue", entry.cue)
                put("lesson", entry.lesson)
                put("evidence", buildJsonArray { entry.evidence.forEach { add(JsonPrimitive(it)) } })
                put("digest", treeDigest(installed))
            }) + "\n")
            writeNewFile(
                pending.resolve("EXPERIENCE.md"),
                "# ${entry.taskId}\n\n${entry.cue}\n\n${entry.lesson}\n\n证据 ${entry.evidence.joinToString("、")}\n",
            )
            writeNewFile(
                pending.resolve("evidence.json"),
                STORE_JSON.encodeToString(JsonObject.serializer(), snapshotEvidence(entry, records)) + "\n",
            )
            Files.move(pending, destination, ATOMIC_MOVE)
        } catch (failure: Throwable) {
            pending.toFile().deleteRecursively()
            throw failure
        }
        try {
            publishIndex(folder, published + entry.taskId)
        } catch (failure: Throwable) {
            // Only remove the directory just installed by this writer, never a pre-existing entry.
            destination.toFile().deleteRecursively()
            throw failure
        }
    }

    fun experience(domain: String, taskId: String): String =
        readPublishedFile(publishedDir(domain, taskId).resolve("EXPERIENCE.md"))

    fun harness(domain: String, taskId: String): Map<String, String> =
        readEntry(publishedDir(domain, taskId), taskId).harness

    fun evidenceRefs(domain: String, taskId: String): List<String> =
        readJson(publishedDir(domain, taskId).resolve("evidence.json"))
            .getValue("refs").jsonArray.map { it.jsonPrimitive.content }

    fun evidenceLine(domain: String, taskId: String, ref: String): String {
        val lines = readJson(publishedDir(domain, taskId).resolve("evidence.json"))["lines"]?.jsonObject
            ?: throw IllegalArgumentException("证据行尚未保存")
        return lines[ref]?.jsonPrimitive?.content ?: throw IllegalArgumentException("证据不可见或不存在: $ref")
    }

    private fun readEntry(directory: Path, taskId: String): HarnessEntry {
        val data = readJson(directory.resolve("entry.json"))
        val tree = readHarnessTree(directory.resolve("harness"))
        val storedId = data["task_id"]?.jsonPrimitive?.content
        val digest = data["digest"]?.jsonPrimitive?.content
        require(storedId == taskId && digest == treeDigest(tree)) { "经验库与采纳的配置不匹配" }
        return HarnessEntry(
            taskId = taskId,
            harness = tree,
            cue = data.getValue("cue").jsonPrimitive.content,
            lesson = data.getValue("lesson").jsonPrimitive.content,
            evidence = data.getValue("evidence").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    private fun publishedDir(domain: String, taskId: String): Path {
        requireLibraryId(taskId, "任务名")
        val folder = domainDir(domain, create = false) ?: throw IllegalArgumentException("找不到经验库条目")
        require(taskId in readIndex(folder)) { "找不到经验库条目" }
        return checkedEntry(folder, taskId)
    }

    private fun checkedEntry(folder: Path, taskId: String): Path {
        val directory = folder.resolve(taskId)
        rejectLibrarySymlink(directory)
        require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "经验库条目必须是目录" }
        require(directory.toRealPath().startsWith(root)) { "路径越界" }
        return directory
    }

    private fun domainDir(domain: String, create: Boolean): Path? {
        requireLibraryId(domain, "领域名")
        rejectLibrarySymlink(root)
        val directory = root.resolve(domain)
        if (!Files.exists(directory, NOFOLLOW_LINKS)) {
            if (!create) return null
            Files.createDirectory(directory)
        }
        rejectLibrarySymlink(directory)
        require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "领域目录无效" }
        require(directory.toRealPath().startsWith(root)) { "路径越界" }
        return directory
    }

    private fun readIndex(folder: Path): List<String> {
        val index = folder.resolve("index.json")
        if (!Files.exists(index, NOFOLLOW_LINKS)) return emptyList()
        rejectLibrarySymlink(index)
        require(Files.isRegularFile(index, NOFOLLOW_LINKS)) { "经验库索引无效" }
        val ids = Json.parseToJsonElement(Files.readString(index)).jsonArray.map { it.jsonPrimitive.content }
        require(ids.distinct().size == ids.size) { "经验库索引存在重复条目" }
        for (name in ids) requireLibraryId(name, "经验库条目")
        return ids
    }

    private fun publishIndex(folder: Path, ids: List<String>) {
        val temp = Files.createTempFile(folder, ".index-", ".tmp")
        try {
            Files.writeString(temp, JsonArray(ids.map { JsonPrimitive(it) }).toString() + "\n")
            Files.move(temp, folder.resolve("index.json"), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

private fun snapshotEvidence(entry: HarnessEntry, records: Map<String, HarnessRecord>): JsonObject = buildJsonObject {
    put("refs", buildJsonArray { entry.evidence.forEach { add(JsonPrimitive(it)) } })
    put("lines", buildJsonObject {
        for (ref in entry.evidence) put(ref, resolveHarnessEvidence(records, ref))
    })
}

private fun prepareLibraryRoot(root: Path): Path {
    val absolute = root.toAbsolutePath().normalize()
    if (!Files.exists(absolute, NOFOLLOW_LINKS)) {
        val parent = absolute.parent ?: throw IllegalArgumentException("经验库需要父目录")
        require(Files.isDirectory(parent, NOFOLLOW_LINKS) && !Files.isSymbolicLink(parent)) { "经验库父目录无效" }
        Files.createDirectories(absolute)
    }
    rejectLibrarySymlink(absolute)
    require(Files.isDirectory(absolute, NOFOLLOW_LINKS)) { "经验库必须是目录" }
    return absolute.toRealPath()
}

private fun rejectLibrarySymlink(path: Path) {
    require(!Files.isSymbolicLink(path)) { "不允许使用符号链接" }
}

private fun readJson(path: Path): JsonObject {
    rejectLibrarySymlink(path)
    require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "经验库文件无效" }
    return Json.parseToJsonElement(Files.readString(path)).jsonObject
}

private fun readPublishedFile(path: Path): String {
    rejectLibrarySymlink(path)
    require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "经验库文件无效" }
    return Files.readString(path)
}

private fun writeNewFile(path: Path, content: String) {
    Files.write(path, content.encodeToByteArray(throwOnInvalidSequence = true), CREATE_NEW, WRITE)
}

internal fun treeDigest(tree: Map<String, String>): String {
    val canonical = buildJsonObject {
        tree.keys.sorted().forEach { key -> put(key, tree.getValue(key)) }
    }.toString()
    return MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray()).toHexString()
}
