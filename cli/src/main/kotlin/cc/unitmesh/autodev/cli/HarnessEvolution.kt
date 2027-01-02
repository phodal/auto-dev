package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.harness.HarnessRecord
import cc.unitmesh.autodev.host.harness.runHarnessTask
import cc.unitmesh.autodev.host.jvm.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest

private val rolloutEffects = setOf(Effect.READ, Effect.WRITE)

internal suspend fun runEvolutionCommand(
    args: List<String>, env: Map<String, String>, out: PrintStream, shutdown: CliShutdown,
    injected: ModelStream? = null,
): Int {
    val options = mutableMapOf<String, String>()
    val allowed = setOf("--tasks", "--output", "--library", "--env-file", "--mode", "--k", "--max-turns")
    for (pair in args.chunked(2)) {
        require(pair.size == 2 && pair[0] in allowed && !pair[1].startsWith("--") && pair[1].isNotBlank() &&
            options.put(pair[0], pair[1]) == null) { label("invalidOption") }
    }
    fun option(key: String) = Path.of(requireNotNull(options[key]) { "需要 $key" })
    val tasks = readEvolutionTasks(option("--tasks"))
    val k = (options["--k"] ?: "1").toIntOrNull()
    val mode = options["--mode"] ?: "parallel"
    val turns = (options["--max-turns"] ?: "24").toIntOrNull()
    require(k != null && k in 1..5 && mode in setOf("parallel", "sequential")) { "请指定有效的 k 和演进模式" }
    require(turns != null && turns in 1..100) { "每次执行的请求上限为 1 至 100" }
    val config = modelConfig(env, options["--env-file"]?.let { Path.of(it) })
    val stream = injected ?: ModelStreams.builtIn().boundTo(config.model)
    val root = Files.createDirectory(option("--output")).toRealPath()
    val library = HarnessExperienceLibrary(options["--library"]?.let { Path.of(it) } ?: root.resolve("library"))
    val taskRoot = Files.createDirectory(root.resolve("tasks"))
    val runner = EvolutionRunner(config, stream, shutdown, turns)
    var complete = true
    for (task in tasks) {
        val entries = library.load(task.domain)
        require(entries.none { it.taskId == task.name }) { "领域库已存在任务 ${task.name}，请使用唯一任务名" }
        val home = Files.createDirectory(taskRoot.resolve(task.name))
        val source = home.resolve("source")
        writeSources(source, task.source)
        val initial = home.resolve("initial")
        exportExecutionHarness(HarnessExportRequest(source, initial, effects = rolloutEffects, runtime = label("version")))
        lateinit var sealed: String
        val result = runHarnessTask(
            taskId = task.name, task = task.prompt, base = readHarnessTree(initial), library = entries,
            k = k, mode = mode, checkTree = loadableHarnessCheck(source),
            execute = { name, tree -> runner.execute(home.resolve(name), task, tree) },
            improve = { stage, context -> editHarness(stage, context, task, config, stream, turns) },
            adopt = { name ->
                val selected = home.resolve(name)
                val delivered = Files.size(selected.resolve("deliverable.txt")) > 0
                sealed = deliveryDigest(selected)
                val record = buildJsonObject {
                    put("sha256", sealed)
                    put("task", task.name)
                    put("domain", task.domain)
                    put("model", config.model.id)
                    put("mode", mode)
                    put("k", k)
                    put("maxTurns", turns)
                    put("execution", name)
                    put("delivered", delivered)
                    putJsonArray("libraryBefore") { entries.forEach { add(it.taskId) } }
                }
                Files.writeString(home.resolve("delivery.json"), record.toString(), CREATE_NEW)
                if (delivered) out.println("已交付 ${task.name}  ${selected.resolve("workspace")}")
                else {
                    complete = false
                    out.println("未交付 ${task.name}  $selected")
                }
            },
        )
        check(deliveryDigest(home.resolve(result.chosen)) == sealed) { "反思期间交付发生变化，经验未入库" }
        Files.writeString(home.resolve("decisions.json"), result.decisions.toString(), CREATE_NEW)
        result.entry?.let { library.append(task.domain, it, result.records) }
    }
    return if (complete) 0 else 1
}

private fun deliveryDigest(folder: Path): String {
    val content = buildJsonObject {
        putJsonObject("workspace") { readSources(folder.resolve("workspace")).forEach { (k, v) -> put(k, v) } }
        putJsonObject("harness") { readHarnessTree(folder.resolve("harness")).toSortedMap().forEach { (k, v) -> put(k, v) } }
        for (name in listOf("deliverable.txt", "trajectory.txt", "effective.json")) {
            put(name, Files.readString(folder.resolve(name)))
        }
    }
    return MessageDigest.getInstance("SHA-256").digest(content.toString().encodeToByteArray()).toHexString()
}

private class EvolutionRunner(
    private val config: ModelConfig,
    private val stream: ModelStream,
    private val shutdown: CliShutdown,
    private val maxTurns: Int,
) {
    suspend fun execute(folder: Path, task: EvolutionTask, tree: Map<String, String>): HarnessRecord {
        Files.createDirectory(folder)
        val harness = folder.resolve("harness")
        writeHarnessCandidate(harness, tree)
        // Hide task, domain, role and other runs from the solver's working directory.
        val scratch = Files.createTempDirectory("autodev-evolution-").toRealPath()
        val workspace = scratch.resolve("workspace")
        try {
            writeSources(workspace, task.source)
            var turns = 0
            val bounded = ModelStream { request, emit ->
                if (turns++ < maxTurns) stream.stream(request, emit)
                else Message.assistant(config.model, emptyList(), StopReason.LENGTH)
            }
            val agent = LocalCodingAgent.open(
                workspace, folder.resolve("state"), config.model, bounded, sessionId = "rollout",
                effects = rolloutEffects, modelOptions = config.options, harnessDir = harness,
            )
            val run = shutdown.hold(agent.cliShutdownTarget()).use {
                writeHarnessSnapshot(folder.resolve("effective.json"), agent.harnessSnapshot(), workspace, harness)
                agent.prompt(task.prompt)
            }
            val answer = run.messages.lastOrNull { it.role == "assistant" }
            if (run.aborted || answer?.stopReason == StopReason.ABORTED) throw CancellationException()
            check(answer != null && answer.stopReason in setOf(StopReason.STOP, StopReason.LENGTH)) {
                "执行器未正常结束，已停止演进"
            }
            val trace = renderTrace(run.messages, workspace, answer.stopReason == StopReason.LENGTH)
            val files = readSources(workspace)
            val changed = changedSources(files, task.source)
            val output = if (answer.stopReason == StopReason.STOP && answer.text.isNotBlank() && changed.isNotEmpty()) {
                answer.text.replace(workspace.toString(), "<workspace>") + "\n\n" + changed
            } else ""
            writeSources(folder.resolve("workspace"), files)
            Files.writeString(folder.resolve("trajectory.txt"), trace, CREATE_NEW)
            Files.writeString(folder.resolve("deliverable.txt"), output, CREATE_NEW)
            return HarnessRecord(trace, output)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}

private fun renderTrace(messages: List<Message>, workspace: Path, limited: Boolean): String = buildString {
    val calls = mutableMapOf<String, Int>()
    for (message in messages) when (message.role) {
        "assistant" -> {
            if (message.text.isNotEmpty()) appendLine("[ASSISTANT] ${JsonPrimitive(message.text)}")
            for (call in message.calls) {
                val index = calls.size + 1
                calls[call.id] = index
                appendLine("[ACTION] $index ${call.name} ${call.arguments}")
            }
        }
        "toolResult" -> {
            val status = if (message.fields["isError"] == JsonPrimitive(true)) "ERROR" else "OBSERVATION"
            val number = calls.getValue(message.fields.getValue("toolCallId").jsonPrimitive.content)
            appendLine("[$status] $number ${message.content} ${message.fields["details"] ?: ""}")
        }
    }
    if (limited) appendLine("[ERROR] 达到调用或输出长度上限，未交付")
}.replace(workspace.toString(), "<workspace>").trimEnd()
