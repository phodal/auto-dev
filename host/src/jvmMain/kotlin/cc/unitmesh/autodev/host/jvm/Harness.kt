package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentState
import cc.unitmesh.autodev.coding.prompt.SystemPromptPresentation
import cc.unitmesh.autodev.coding.resources.ResourceLoader
import cc.unitmesh.autodev.coding.resources.ResourceSource
import cc.unitmesh.autodev.coding.resources.Skill
import cc.unitmesh.autodev.coding.resources.SourceInfo
import cc.unitmesh.autodev.coding.resources.parseFrontmatter
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.builtinContributions
import cc.unitmesh.autodev.codemode.CODEMODE_TOOL
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionEnv
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal const val HARNESS_SCHEMA_VERSION = 1
internal const val HARNESS_VIRTUAL_ROOT = "/autodev-harness"
internal const val HARNESS_MAX_FILE_BYTES = 256 * 1024
internal const val HARNESS_MAX_MANIFEST_BYTES = 16 * 1024
internal const val HARNESS_MAX_TOTAL_BYTES = 4 * 1024 * 1024
internal const val HARNESS_MAX_SKILLS = 64
internal const val HARNESS_MAX_TOOLS = 64

private val TOOL_FILE = Regex("[a-z][a-z0-9_-]*\\.md")
private val SKILL_NAME = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
private val RUNTIME_TOKEN = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
private val MANIFEST_KEYS = setOf("version", "mode", "runtime", "skills")
private val REQUIRED_FILES = listOf("manifest.json", "preamble.md", "addendum.md", "guardrails.md", "memory.md")
private val DEFAULT_PREAMBLE = SystemPromptPresentation().preamble
private val JSON = Json { prettyPrint = true }

enum class HarnessMode { DEFAULT, CUSTOM }

/** In-memory harness loaded from a strictly validated directory. */
class ExecutionHarness internal constructor(
    val mode: HarnessMode,
    val runtime: String?,
    val preamble: String,
    val addendum: String,
    val guardrails: String,
    val memory: String,
    val toolGuidelines: Map<String, List<String>>,
    val skills: List<Skill>,
    internal val skillFiles: Map<String, String>,
) {
    val customPrompt: String? get() = preamble.takeIf { mode == HarnessMode.CUSTOM }

    fun presentation(): SystemPromptPresentation =
        if (mode == HarnessMode.DEFAULT) SystemPromptPresentation(preamble = preamble.ifEmpty { DEFAULT_PREAMBLE })
        else SystemPromptPresentation()

    fun guidelinesFor(tool: String, fallback: List<String>): List<String> =
        toolGuidelines[tool] ?: fallback
}

data class HarnessExportRequest(
    val workspace: Path,
    val output: Path,
    val effects: Set<Effect> = setOf(Effect.READ),
    val loadProjectResources: Boolean = true,
    val loadProjectContext: Boolean = false,
    val codeMode: Boolean = false,
    val systemPrompt: String? = null,
    val runtime: String? = null,
)

/** Offline H0 export. Does not open a session, load a model, or contact the network. */
fun exportExecutionHarness(request: HarnessExportRequest) {
    val root = request.workspace.toRealPath()
    require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "工作区必须是目录" }
    val output = request.output.toAbsolutePath().normalize()
    require(!Files.exists(output, NOFOLLOW_LINKS)) { "Harness 输出必须是尚不存在的目录" }
    val parent = output.parent ?: throw IllegalArgumentException("Harness 输出需要父目录")
    require(Files.isDirectory(parent, NOFOLLOW_LINKS) && !Files.isSymbolicLink(parent)) { "Harness 输出的父目录无效" }
    val destination = parent.toRealPath().resolve(output.fileName)
    requireOutside(root, destination, "Harness 输出必须位于工作区之外")
    request.runtime?.let { require(RUNTIME_TOKEN.matches(it)) { "Harness runtime 无效" } }
    val tree = assembleH0(root, request)
    Files.createDirectory(destination)
    try {
        writeTree(destination, tree, request.runtime)
        loadExecutionHarness(destination, root)
    } catch (failure: Throwable) {
        destination.toFile().deleteRecursively()
        throw failure
    }
}

fun loadExecutionHarness(directory: Path, workspace: Path? = null): ExecutionHarness =
    parseHarness(directory, workspace).first

/** Return the exact bytes decoded by the loader, without a second filesystem walk. */
fun readHarnessTree(directory: Path, workspace: Path? = null): Map<String, String> =
    parseHarness(directory, workspace).second

private fun parseHarness(directory: Path, workspace: Path?): Pair<ExecutionHarness, Map<String, String>> {
    val input = directory.toAbsolutePath().normalize()
    require(Files.exists(input, NOFOLLOW_LINKS)) { "找不到 Harness 目录" }
    require(!Files.isSymbolicLink(input)) { "不允许使用符号链接" }
    require(Files.isDirectory(input, NOFOLLOW_LINKS)) { "Harness 路径必须是目录" }
    val root = input.toRealPath()
    if (workspace != null) requireOutside(workspace.toRealPath(), root, "Harness 目录必须位于工作区之外")
    val files = linkedMapOf<String, String>()
    val skillDirectories = mutableSetOf<String>()
    var total = 0
    var sawTools = false
    var sawSkills = false
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            require(!attrs.isSymbolicLink && !Files.isSymbolicLink(dir)) { "不允许使用符号链接" }
            require(dir.startsWith(root)) { "Harness 路径越出挂载目录" }
            val relative = relativeUnix(root, dir)
            if (relative.isNotEmpty()) require(allowedDirectory(relative)) { "存在未知的 Harness 目录：$relative" }
            if (relative.startsWith("skills/")) {
                skillDirectories += relative.substringAfter('/')
                require(skillDirectories.size <= HARNESS_MAX_SKILLS) { "Harness 技能数量超过上限" }
            }
            if (relative == "tools") sawTools = true
            if (relative == "skills") sawSkills = true
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            require(!attrs.isSymbolicLink && !Files.isSymbolicLink(file)) { "不允许使用符号链接" }
            require(attrs.isRegularFile && Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Harness 条目必须是普通文件" }
            require(file.startsWith(root)) { "Harness 路径越出挂载目录" }
            val relative = relativeUnix(root, file)
            require(allowedFile(relative)) { "存在未知的 Harness 文件：$relative" }
            val limit = if (relative == "manifest.json") HARNESS_MAX_MANIFEST_BYTES else HARNESS_MAX_FILE_BYTES
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            require(bytes.size <= limit) { "Harness 文件超过大小上限：$relative" }
            require(0.toByte() !in bytes) { "Harness 文件不能包含 NUL 或二进制内容：$relative" }
            require(files.size < REQUIRED_FILES.size + HARNESS_MAX_TOOLS + HARNESS_MAX_SKILLS) {
                "Harness 文件数量超过上限"
            }
            total += bytes.size
            require(total <= HARNESS_MAX_TOTAL_BYTES) { "Harness 超过总大小上限" }
            files[relative] = decodeUtf8(bytes, relative)
            return FileVisitResult.CONTINUE
        }
    })
    for (name in REQUIRED_FILES) require(name in files) { "缺少必需的 Harness 文件：$name" }
    require(sawTools && sawSkills) { "缺少必需的 Harness 目录：tools 或 skills" }
    val manifest = parseManifest(files.getValue("manifest.json"))
    val toolGuidelines = linkedMapOf<String, List<String>>()
    val loadedSkills = linkedMapOf<String, Pair<Skill, String>>()
    for ((relative, text) in files) {
        when {
            relative.startsWith("tools/") -> {
                require(toolGuidelines.size < HARNESS_MAX_TOOLS) { "Harness 工具文件过多" }
                val name = relative.removePrefix("tools/").removeSuffix(".md")
                toolGuidelines[name] = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            }
            relative.startsWith("skills/") -> {
                require(loadedSkills.size < HARNESS_MAX_SKILLS) { "Harness 技能数量超过上限" }
                val skill = parseSkill(relative, text)
                loadedSkills[skill.name] = skill to text
            }
        }
    }
    require(manifest.skills.toSet() == skillDirectories && skillDirectories == loadedSkills.keys &&
        manifest.skills.size == loadedSkills.size) {
        "清单中的技能列表与 skills 目录不一致"
    }
    val skills = manifest.skills.map { name -> loadedSkills.getValue(name).first }
    val skillFiles = skills.associate { it.filePath to loadedSkills.getValue(it.name).second }
    return ExecutionHarness(
        mode = manifest.mode,
        runtime = manifest.runtime,
        preamble = files.getValue("preamble.md"),
        addendum = files.getValue("addendum.md"),
        guardrails = files.getValue("guardrails.md"),
        memory = files.getValue("memory.md"),
        toolGuidelines = toolGuidelines,
        skills = skills,
        skillFiles = skillFiles,
    ).also {
        if (it.mode == HarnessMode.CUSTOM) require(it.preamble.isNotEmpty()) { "自定义模式需要非空的 preamble.md" }
    } to files
}

internal fun buildHarnessSnapshot(
    state: AgentState,
    sections: JsonObject,
    skills: List<Skill>,
    mode: HarnessMode,
    harness: ExecutionHarness?,
    skillText: (Skill) -> String,
): JsonObject = buildJsonObject {
    put("version", HARNESS_SCHEMA_VERSION)
    put("mounted", harness != null)
    harness?.runtime?.let { put("exportRuntime", it) }
    put("mode", mode.name.lowercase())
    put("sections", buildJsonArray { sections.keys.forEach { add(JsonPrimitive(it)) } })
    put("tools", buildJsonArray { state.tools.map { it.name }.forEach { add(JsonPrimitive(it)) } })
    put("skills", buildJsonArray {
        for (skill in skills) {
            add(buildJsonObject {
                put("name", skill.name)
                put("sha256", sha256(skillText(skill)))
            })
        }
    })
    put("digests", buildJsonObject {
        for ((name, value) in sections) put(name, sha256(value.jsonPrimitive.content))
    })
}

internal fun skillVirtualPath(name: String) = "$HARNESS_VIRTUAL_ROOT/skills/$name/SKILL.md"

internal class HarnessFileOperations(
    private val delegate: FileOperations,
    private val files: Map<String, String>,
) : FileOperations {
    override suspend fun read(path: String, context: OperationContext): String {
        context.checkActive()
        virtualContent(path, files)?.let { return it }
        return delegate.read(path, context)
    }

    override suspend fun readBytes(path: String, context: OperationContext): ByteArray {
        context.checkActive()
        virtualContent(path, files)?.let { return it.encodeToByteArray() }
        return delegate.readBytes(path, context)
    }

    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
        context.checkActive()
        require(!isVirtual(path)) { "Harness 文件只读" }
        delegate.write(path, content, expectedContent, context)
    }
}

internal class HarnessResources(
    private val workspace: ResourceSource,
    private val files: Map<String, String>,
) : ResourceSource {
    override val separator: Char get() = workspace.separator
    override fun resolve(base: String, path: String): String = workspace.resolve(base, path)
    override fun key(path: String): String = virtualKey(path) ?: workspace.key(path)

    override fun kind(path: String): ResourceSource.Kind? {
        val key = virtualKey(path) ?: return if (isVirtual(path)) null else workspace.kind(path)
        return if (key in files) ResourceSource.Kind.FILE else null
    }

    override fun list(directory: String): List<String> =
        if (isVirtual(directory)) emptyList() else workspace.list(directory)

    override fun read(path: String): String =
        virtualContent(path, files) ?: workspace.read(path)
}

internal class OverlayExecutionEnv(
    delegate: ExecutionEnv,
    override val files: FileOperations,
) : ExecutionEnv by delegate

private data class Manifest(val mode: HarnessMode, val runtime: String?, val skills: List<String>)

private data class H0Tree(
    val mode: HarnessMode,
    val preamble: String,
    val addendum: String,
    val tools: Map<String, List<String>>,
    val skills: List<Pair<String, String>>,
)

private fun assembleH0(root: Path, request: HarnessExportRequest): H0Tree {
    val resources = LocalResources(root)
    val loader = ResourceLoader(resources, root.toString(), configDir = ".autodev3")
    val readResources = request.loadProjectResources && Effect.READ in request.effects
    val discovered = loader.loadSkills(includeDefaults = readResources).skills
    require(discovered.size <= HARNESS_MAX_SKILLS) { "技能数量超过导出上限" }
    val skills = discovered.map { skill ->
        require(validSkillName(skill.name)) { "技能名称无法写入 Harness：${skill.name}" }
        val content = try {
            resources.read(skill.filePath)
        } catch (failure: Exception) {
            throw IllegalArgumentException("无法导出技能 ${skill.name}，路径不受支持或内容不是文本", failure)
        }
        require(content.encodeToByteArray().size <= HARNESS_MAX_FILE_BYTES) { "技能文件超过大小上限：${skill.name}" }
        require('\u0000' !in content) { "技能文件不能包含 NUL：${skill.name}" }
        skill.name to content
    }
    require(skills.map { it.first }.distinct().size == skills.size) { "导出的技能名称重复" }
    val sources = if (readResources && request.loadProjectContext) loadWorkspacePromptSources(root) else null
    val custom = request.systemPrompt ?: sources?.systemPrompt
    val mode = if (!custom.isNullOrEmpty()) HarnessMode.CUSTOM else HarnessMode.DEFAULT
    val names = registeredToolNames(root, request.effects, request.codeMode)
    require(names.size <= HARNESS_MAX_TOOLS) { "工具数量超过导出上限" }
    val preamble = custom?.takeIf { it.isNotEmpty() } ?: DEFAULT_PREAMBLE
    val addendum = sources?.appendSystemPrompt?.joinToString("\n\n").orEmpty()
    require(preamble.encodeToByteArray().size <= HARNESS_MAX_FILE_BYTES) { "preamble 超过大小上限" }
    require(addendum.encodeToByteArray().size <= HARNESS_MAX_FILE_BYTES) { "addendum 超过大小上限" }
    return H0Tree(
        mode = mode,
        preamble = preamble,
        addendum = addendum,
        tools = names.associateWith { builtinContributions[it]?.guidelines.orEmpty() },
        skills = skills,
    )
}

private fun writeTree(destination: Path, tree: H0Tree, runtime: String?) {
    writeNew(destination.resolve("manifest.json"), JSON.encodeToString(JsonObject.serializer(), buildJsonObject {
        put("version", HARNESS_SCHEMA_VERSION)
        put("mode", tree.mode.name.lowercase())
        if (!runtime.isNullOrBlank()) put("runtime", runtime)
        put("skills", buildJsonArray { tree.skills.forEach { add(JsonPrimitive(it.first)) } })
    }) + "\n")
    writeNew(destination.resolve("preamble.md"), tree.preamble)
    writeNew(destination.resolve("addendum.md"), tree.addendum)
    writeNew(destination.resolve("guardrails.md"), "")
    writeNew(destination.resolve("memory.md"), "")
    val tools = Files.createDirectory(destination.resolve("tools"))
    for ((name, guidelines) in tree.tools) {
        writeNew(tools.resolve("$name.md"), guidelines.joinToString("\n").let { if (it.isEmpty()) it else "$it\n" })
    }
    val skills = Files.createDirectory(destination.resolve("skills"))
    for ((name, content) in tree.skills) {
        writeNew(Files.createDirectory(skills.resolve(name)).resolve("SKILL.md"), content)
    }
}

private fun writeNew(path: Path, content: String) {
    val bytes = content.encodeToByteArray(throwOnInvalidSequence = true)
    require(bytes.size <= HARNESS_MAX_FILE_BYTES) { "Harness 文件超过大小上限：${path.fileName}" }
    Files.write(path, bytes, CREATE_NEW, WRITE)
}

private fun parseManifest(text: String): Manifest {
    val document = try {
        Json.parseToJsonElement(text).jsonObject
    } catch (_: Exception) {
        throw IllegalArgumentException("Harness 清单不是 JSON 对象")
    }
    require(document.keys.all { it in MANIFEST_KEYS }) { "Harness 清单包含未知字段" }
    val version = document["version"]?.jsonPrimitive
    require(version != null && !version.isString && version.int == HARNESS_SCHEMA_VERSION) { "不支持的 Harness 版本" }
    val mode = when (document["mode"]?.jsonPrimitive?.takeIf { it.isString }?.content) {
        "default" -> HarnessMode.DEFAULT
        "custom" -> HarnessMode.CUSTOM
        else -> throw IllegalArgumentException("Harness 清单 mode 必须是 default 或 custom")
    }
    val runtime = document["runtime"]?.jsonPrimitive?.let {
        require(it.isString && RUNTIME_TOKEN.matches(it.content)) { "Harness runtime 无效" }
        it.content
    }
    val skills = document["skills"]?.jsonArray?.map {
        val name = it.jsonPrimitive
        require(name.isString && validSkillName(name.content)) { "清单中的技能名称无效" }
        name.content
    } ?: throw IllegalArgumentException("Harness 清单缺少 skills 列表")
    require(skills.size <= HARNESS_MAX_SKILLS) { "Harness 技能数量超过上限" }
    return Manifest(mode, runtime, skills)
}

private fun parseSkill(relative: String, text: String): Skill {
    val name = relative.removePrefix("skills/").substringBefore('/')
    require(validSkillName(name)) { "无效的 Harness 技能名称：$name" }
    val data = parseFrontmatter(text)
    fun field(key: String) = (data.frontmatter[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val declared = field("name").orEmpty().ifEmpty { name }
    require(declared == name) { "Harness 技能名称必须与目录一致" }
    val description = field("description").orEmpty()
    require(description.isNotBlank()) { "技能缺少 description" }
    require(description.length <= 1024) { "技能 description 超过 1024 个字符" }
    val path = skillVirtualPath(name)
    val base = "$HARNESS_VIRTUAL_ROOT/skills/$name"
    return Skill(
        name, description, path, base,
        SourceInfo(path, source = "harness", scope = "temporary", baseDir = base),
        data.frontmatter["disable-model-invocation"] == JsonPrimitive(true),
    )
}

private fun allowedDirectory(relative: String): Boolean {
    if (relative == "tools" || relative == "skills") return true
    val parts = relative.split('/')
    return parts.size == 2 && parts[0] == "skills" && validSkillName(parts[1])
}

internal fun allowedFile(relative: String): Boolean {
    if (relative in REQUIRED_FILES) return true
    val parts = relative.split('/')
    if (parts.size == 2 && parts[0] == "tools" && TOOL_FILE.matches(parts[1])) return true
    return parts.size == 3 && parts[0] == "skills" && validSkillName(parts[1]) && parts[2] == "SKILL.md"
}

private fun validSkillName(name: String) = name.length in 1..64 && SKILL_NAME.matches(name)

private fun registeredToolNames(root: Path, effects: Set<Effect>, codeMode: Boolean): List<String> {
    val names = toolsFrom(LocalJvmExecutionEnv(root), effects).map { it.tool.name }.toMutableList()
    if (codeMode) names += CODEMODE_TOOL
    return names
}

internal fun requireOutside(workspace: Path, other: Path, message: String) {
    require(other != workspace && !other.startsWith(workspace) && !workspace.startsWith(other)) { message }
}

private fun relativeUnix(root: Path, path: Path): String =
    if (path == root) "" else root.relativize(path).joinToString("/") { it.toString() }

private fun decodeUtf8(bytes: ByteArray, label: String): String = try {
    bytes.decodeToString(throwOnInvalidSequence = true)
} catch (_: Exception) {
    throw IllegalArgumentException("Harness 文件不是有效的 UTF-8：$label")
}

internal fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString()

internal fun isVirtual(path: String): Boolean {
    val normalized = path.replace('\\', '/')
    return normalized == HARNESS_VIRTUAL_ROOT || normalized.startsWith("$HARNESS_VIRTUAL_ROOT/")
}

private fun virtualKey(path: String): String? {
    if (!isVirtual(path)) return null
    val parts = path.replace('\\', '/').split('/')
    require(parts.none { it == ".." || it == "." }) { "不允许使用上级路径" }
    val normalized = parts.filter { it.isNotEmpty() }.joinToString("/", prefix = "/")
    return normalized.takeIf { it.endsWith("/SKILL.md") }
}

/** Null means the path is not virtual. Virtual paths that are not mapped skills fail closed. */
internal fun virtualContent(path: String, files: Map<String, String>): String? {
    if (!isVirtual(path)) return null
    val key = virtualKey(path) ?: throw IllegalArgumentException("Harness 路径不可读")
    return files[key] ?: throw IllegalArgumentException("Harness 路径不可读")
}
