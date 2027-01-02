@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentState
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.coding.CompactionPolicy
import cc.unitmesh.autodev.coding.compaction.CompactionSettings
import cc.unitmesh.autodev.coding.SessionHooks
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import cc.unitmesh.autodev.coding.isVirtualModel
import cc.unitmesh.autodev.coding.prompt.BuildSystemPromptOptions
import cc.unitmesh.autodev.coding.prompt.PromptContextFile
import cc.unitmesh.autodev.coding.prompt.SystemPromptPresentation
import cc.unitmesh.autodev.coding.prompt.buildSystemPromptSections
import cc.unitmesh.autodev.coding.resources.*
import cc.unitmesh.autodev.coding.tools.*
import cc.unitmesh.autodev.codemode.CODEMODE_TOOL
import cc.unitmesh.autodev.codemode.CodeModeBroker
import cc.unitmesh.autodev.codemode.CodeModePolicy
import cc.unitmesh.autodev.codemode.createCodemodeTool
import cc.unitmesh.autodev.codemode.jvm.JvmCodeModeEngines
import cc.unitmesh.autodev.codemode.jvm.QuickJsCodeModeEngine
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.plugins.HostModelTarget
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.text.Normalizer
import kotlin.uuid.Uuid

internal class LocalResources(root: Path) : ResourceSource {
    private val workspace = JvmWorkspace(root)
    private fun checked(path: String): Path {
        require(workspace.real.toRealPath() == workspace.real) { "Workspace root changed" }
        return workspace.resolve(path)
    }

    override val separator: Char get() = java.io.File.separatorChar
    override fun resolve(base: String, path: String): String = Path.of(base).resolve(path).normalize().toString()
    override fun kind(path: String): ResourceSource.Kind? {
        val target = checked(path)
        return when {
            Files.isRegularFile(target, NOFOLLOW_LINKS) -> ResourceSource.Kind.FILE
            Files.isDirectory(target, NOFOLLOW_LINKS) -> ResourceSource.Kind.DIRECTORY
            Files.notExists(target, NOFOLLOW_LINKS) -> null
            else -> ResourceSource.Kind.OTHER
        }
    }
    override fun list(directory: String): List<String> = Files.newDirectoryStream(checked(directory)).use { paths ->
        paths.map { it.fileName.toString() }.sorted()
    }
    override fun read(path: String): String {
        require(kind(path) == ResourceSource.Kind.FILE) { "Not a regular resource file" }
        return Files.newInputStream(checked(path), NOFOLLOW_LINKS).use {
            it.readBytes().decodeToString(throwOnInvalidSequence = true)
        }
    }
}

/** This host registration is explicit. Enabling local process execution grants a trusted shell. */
fun localTools(root: Path, effects: Set<Effect>): List<Registration> =
    toolsFrom(LocalJvmExecutionEnv(root), effects)

fun toolsFrom(env: ExecutionEnv, effects: Set<Effect>): List<Registration> {
    val files = env.files
    val search = env.search
    return buildList {
        if (Effect.READ in effects) {
            add(Registration(createReadTool(files, JvmImagePixelCodec()), Effect.READ, "1"))
            add(Registration(createLsTool(search), Effect.READ, "1"))
            add(Registration(createFindTool(search), Effect.READ, "1"))
            add(Registration(createGrepTool(search), Effect.READ, "1"))
        }
        if (Effect.WRITE in effects) {
            add(Registration(createEditTool(files) { Normalizer.normalize(it, Normalizer.Form.NFKC) }, Effect.WRITE, "1"))
            add(Registration(createWriteTool(files), Effect.WRITE, "1"))
        }
        if (Effect.PROCESS in effects) {
            val process = checkNotNull(env.process) { "Execution target ${env.target} has no process operations" }
            add(Registration(createBashTool(process), Effect.PROCESS, "1"))
        }
    }
}

enum class SessionStorage { FILES, SQLITE }

private class OpenedSession(
    val manager: cc.unitmesh.autodev.coding.session.SessionManager,
    val receipts: ReceiptStore,
    val durable: DurableRuntime? = null,
    private val closeSession: () -> Unit,
) : AutoCloseable {
    override fun close() = closeSession()
}

class LocalCodingAgent private constructor(
    val runtime: ExecutionHost,
    private val directory: OpenedSession,
    private val durableRuntime: DurableRuntime? = null,
    private val resources: ResourceLoader,
    private val skills: List<Skill>,
    private val templates: List<PromptTemplate>,
    val diagnostics: List<ResourceDiagnostic>,
    private val codeModeEngine: QuickJsCodeModeEngine? = null,
    private val harness: ExecutionHarness? = null,
    private val promptSections: (AgentState) -> JsonObject,
    private val snapshotMode: HarnessMode,
    private val skillText: (Skill) -> String,
) : AutoCloseable {
    val sessionId get() = runtime.binding.sessionId

    /** Effective section names, tool names and skill digests. Omits source text, paths and credentials. */
    fun harnessSnapshot(): JsonObject = buildHarnessSnapshot(
        runtime.state, promptSections(runtime.state), skills, snapshotMode, harness, skillText,
    )

    /** Read the selected branch in journal order, without running historical tool calls. */
    fun conversation(): List<Message> {
        check(runtime.attempts.value == null) { "Wait for the active attempt before replay" }
        return directory.manager.getBranch().mapNotNull { entry ->
            (entry["message"] as? JsonObject)?.let(::Message)
        }
    }

    suspend fun prompt(text: String) = runtime.prompt(
        expandPromptTemplate(resources.expandSkillCommand(text, skills), templates)
    )

    override fun close() {
        runtime.close()
        directory.close()
        codeModeEngine?.close()
    }

    companion object {
        internal var codeModeEngineFactory: () -> QuickJsCodeModeEngine = { QuickJsCodeModeEngine() }

        fun open(
            workspace: Path,
            sessionHome: Path,
            model: Model,
            stream: ModelStream? = if (isVirtualModel(model)) null else ModelStreams.builtIn().boundTo(model),
            sessionId: String = Uuid.generateV7().toString(),
            principal: String = System.getProperty("user.name"),
            target: String = "local-jvm",
            effects: Set<Effect> = setOf(Effect.READ),
            authorizer: Authorizer = Authorizer { Permission.Allow },
            modelOptions: JsonObject = JsonObject(emptyMap()),
            systemPrompt: String? = null,
            compaction: CompactionPolicy? = null,
            loadProjectResources: Boolean = true,
            retryPolicy: RetryPolicy? = null,
            sessionHooks: SessionHooks? = null,
            createIfMissing: Boolean = true,
            pluginGrants: List<PluginGrant> = emptyList(),
            modelTargets: List<HostModelTarget> = emptyList(),
            thinkingLevel: String = "off",
            automaticCompaction: CompactionSettings? = null,
            loadProjectContext: Boolean = false,
            storage: SessionStorage = SessionStorage.FILES,
            executionEnvFactory: ExecutionEnvFactory = LocalJvmExecutionEnvFactory,
            codeMode: Boolean = false,
            harnessDir: Path? = null,
        ): LocalCodingAgent {
            require(pluginGrants.all { effects.containsAll(it.tools.values) }) {
                "A plugin cannot expand the host's enabled effects"
            }
            val root = workspace.toRealPath()
            require(Files.isDirectory(root))
            val harness = harnessDir?.let { loadExecutionHarness(it, root) }
            val binding = ExecutionBinding(principal, sessionId, target, root.toString())
            val baseEnv = kotlinx.coroutines.runBlocking { executionEnvFactory.create(binding) }
            val readResources = loadProjectResources && Effect.READ in effects
            val skillMap = if (harness != null && readResources) harness.skillFiles else emptyMap()
            val executionEnv = if (harness == null) baseEnv else OverlayExecutionEnv(
                baseEnv, HarnessFileOperations(baseEnv.files, skillMap),
            )
            val workspaceFiles = LocalResources(root)
            val resourceFiles = if (harness == null) workspaceFiles else HarnessResources(workspaceFiles, skillMap)
            val resources = ResourceLoader(resourceFiles, binding.workspace, configDir = ".autodev3")
            val discovered = resources.loadSkills(includeDefaults = readResources && harness == null)
            val skills = when {
                harness == null -> discovered
                readResources -> LoadSkillsResult(harness.skills, discovered.diagnostics)
                else -> LoadSkillsResult(emptyList(), discovered.diagnostics)
            }
            val prompts = resources.loadPromptTemplates(includeDefaults = readResources)
            val sources = if (readResources && loadProjectContext) loadWorkspacePromptSources(root) else null
            val directory = when (storage) {
                SessionStorage.FILES -> {
                    require(!java.nio.file.Files.isRegularFile(sessionHome.resolve("autodev.sqlite")) ||
                        kotlinx.coroutines.runBlocking {
                            cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore.open(sessionHome.resolve("autodev.sqlite")).use {
                                it.load(binding.sessionId) == null
                            }
                        }) { "Session already exists in the SQLite backend" }
                    SessionDirectory.open(sessionHome, binding, createIfMissing).let { opened ->
                        OpenedSession(opened.manager, opened.receipts, closeSession = opened::close)
                    }
                }
                SessionStorage.SQLITE -> openSqliteSession(sessionHome, binding, createIfMissing).let { (store, opened) ->
                    OpenedSession(
                        opened.manager, opened.receipts, DurableRuntime(opened.store, opened.lease),
                    ) {
                        try {
                            opened.close()
                        } finally {
                            store.close()
                        }
                    }
                }
            }
            var engine: QuickJsCodeModeEngine? = null
            try {
                engine = if (codeMode) codeModeEngineFactory() else null
                lateinit var host: ExecutionHost
                val policy = CodeModePolicy(
                    allowed = { name -> host.effectOf(name) == Effect.READ && name != CODEMODE_TOOL },
                    denyReason = { name ->
                        when {
                            name == CODEMODE_TOOL -> "Code Mode cannot invoke codemode from a guest script"
                            host.effectOf(name) == null -> "Tool $name not found"
                            else -> "Code Mode Phase 1 rejects non-read tool $name"
                        }
                    }
                )
                val nested = if (!codeMode) null else NestedToolCallRunner(
                    CodeModeBroker.nestedHost(
                        { host.state.tools },
                        { host.state.messages },
                        policy,
                        hooks = { host.toolHooks }
                    )
                )
                val registrations = toolsFrom(executionEnv, effects).toMutableList()
                if (codeMode) {
                    val broker = CodeModeBroker(checkNotNull(nested), { host.state.tools }, policy)
                    registrations += Registration(
                        createCodemodeTool(broker, JvmCodeModeEngines(checkNotNull(engine))),
                        Effect.READ,
                        "1"
                    )
                }
                val custom = systemPrompt ?: if (harness != null) harness.customPrompt else sources?.systemPrompt
                val snapshotMode = if (!custom.isNullOrEmpty()) HarnessMode.CUSTOM else HarnessMode.DEFAULT
                val sections = { state: AgentState ->
                    buildSystemPromptSections(BuildSystemPromptOptions(
                        cwd = binding.workspace,
                        selectedTools = state.tools.map { it.name },
                        toolSnippets = state.tools.associate {
                            it.name to (builtinContributions[it.name]?.snippet ?: it.declaration.description)
                        },
                        toolGuidelines = state.tools.associate { tool ->
                            val fallback = builtinContributions[tool.name]?.guidelines.orEmpty()
                            tool.name to (harness?.guidelinesFor(tool.name, fallback) ?: fallback)
                        },
                        skills = skills.skills,
                        model = state.model,
                        customPrompt = custom,
                        appendSystemPrompt = harness?.addendum ?: sources?.appendSystemPrompt?.joinToString("\n\n").orEmpty(),
                        contextFiles = sources?.agentsFiles.orEmpty().map { PromptContextFile(it.path, it.content) },
                        presentation = harness?.presentation() ?: SystemPromptPresentation(),
                        sections = buildMap {
                            harness?.guardrails?.takeIf { it.isNotBlank() }?.let { put("guardrails", it) }
                            harness?.memory?.takeIf { it.isNotBlank() }?.let { put("memory", it) }
                        },
                    ))
                }
                host = ExecutionHost(
                    binding, directory.manager, model, stream, registrations, authorizer,
                    directory.receipts, options = modelOptions, thinkingLevel = thinkingLevel,
                    compaction = compaction, automaticCompaction = automaticCompaction, retryPolicy = retryPolicy,
                    sessionHooks = sessionHooks, pluginGrants = pluginGrants, nestedCalls = nested,
                    modelTargets = modelTargets, durable = directory.durable, executionEnv = executionEnv,
                    systemSections = sections,
                )
                return LocalCodingAgent(
                    host, directory, directory.durable, resources, skills.skills, prompts.templates,
                    skills.diagnostics + prompts.diagnostics,
                    engine, harness, sections, snapshotMode,
                ) { skill ->
                    resourceFiles.read(skill.filePath)
                }
            } catch (e: Throwable) {
                directory.close()
                engine?.close()
                throw e
            }
        }
    }
}
