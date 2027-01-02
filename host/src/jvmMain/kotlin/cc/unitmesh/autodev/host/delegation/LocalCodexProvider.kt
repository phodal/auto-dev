package cc.unitmesh.autodev.host.delegation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap

/** A read-only, one-shot Codex task. The host supplies a dedicated profile and private receipt directory. */
class LocalCodexProvider(
    override val binding: BindingRef,
    executable: Path,
    workspace: Path,
    home: Path,
    receipts: Path,
    private val model: String,
) : AgentProvider, ResultReader, ExactCancellation, SubmissionLookup {
    private val executable = executable.toRealPath()
    private val workspace = workspace.toRealPath()
    private val home = home.toRealPath()
    private val receipts = receipts.toRealPath()
    private val active = ConcurrentHashMap<String, Process>()

    init {
        require(Files.isExecutable(this.executable) && model.isNotBlank() && !model.startsWith("-"))
        require(listOf(this.workspace, this.home, this.receipts).all { Files.isDirectory(it) })
        require(!this.home.startsWith(this.workspace) && !this.receipts.startsWith(this.workspace))
    }

    @Serializable
    private data class Completion(val run: NativeRun, val state: State, val answer: String? = null)

    override suspend fun submit(key: ExecutionRef, prompt: String): Observation = withContext(Dispatchers.IO) {
        val run = NativeRun(binding.target, key.id)
        val directory = Files.createDirectory(receipts.resolve(key.id))
        val events = directory.resolve("events.jsonl")
        val builder = ProcessBuilder(
            executable.toString(), "exec", "--ephemeral", "--json", "--skip-git-repo-check",
            "--sandbox", "read-only", "--no-subagents", "--model", model,
            "-c", "memories.generate_memories=false", "-c", "memories.use_memories=false", "-",
        ).directory(workspace.toFile()).redirectOutput(events.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.isolateCodex(executable, home)
        val process = builder.start()
        active[key.id] = process
        process.onExit().thenAcceptAsync {
            try {
                val signalled = synchronized(process) { Files.exists(directory.resolve("cancel")) }
                val completion = parse(run, events, it.exitValue(), signalled)
                val temp = directory.resolve("receipt.tmp")
                Files.writeString(temp, Json.encodeToString(completion))
                Files.move(temp, directory.resolve("receipt.json"), ATOMIC_MOVE)
                Files.deleteIfExists(events)
            } finally {
                active.remove(key.id, process)
            }
        }
        try {
            process.outputStream.bufferedWriter().use { it.write(prompt) }
        } catch (failure: Exception) {
            process.destroy()
            throw failure
        }
        Observation(run, State.RUNNING)
    }

    private fun parse(run: NativeRun, events: Path, exit: Int, signalled: Boolean): Completion {
        if (Files.size(events) > 8 * 1024 * 1024) return Completion(run, State.UNCONFIRMED)
        val rows = Files.readAllLines(events).filter(String::isNotBlank).map { Json.parseToJsonElement(it).jsonObject }
        if (exit != 0) {
            // Codex 0.179 handles SIGTERM and exits 1 during a live turn. A terminal event wins the race.
            val types = rows.map { it.text("type") }
            val stopped = signalled && (exit == 143 || (exit == 1 && "turn.started" in types)) &&
                types.none { it == "turn.completed" || it == "turn.failed" || it == "error" }
            return Completion(run, if (stopped) State.CANCELLED else State.FAILED)
        }
        verify(rows.firstOrNull()?.text("type") == "thread.started" && rows.lastOrNull()?.text("type") == "turn.completed")
        verify(rows.count { it.text("type") == "thread.started" } == 1 && rows.none { it.text("type") == "turn.failed" })
        val answer = rows.filter { it.text("type") == "item.completed" }.mapNotNull { it["item"]?.jsonObject }
            .lastOrNull { it.text("type") == "agent_message" }?.text("text")?.takeIf(String::isNotBlank)
        return Completion(run, State.COMPLETED, answer)
    }

    private fun directory(native: NativeRun): Path {
        verify(native.target == binding.target && native.thread == null)
        return receipts.resolve(ExecutionRef(native.run).id)
    }

    private fun completion(native: NativeRun): Completion? {
        val receipt = directory(native).resolve("receipt.json")
        if (!Files.exists(receipt)) return null
        return Json.decodeFromString<Completion>(Files.readString(receipt)).also { verify(it.run == native) }
    }

    override suspend fun lookup(key: ExecutionRef): Observation? = withContext(Dispatchers.IO) {
        if (Files.isDirectory(receipts.resolve(key.id))) observe(NativeRun(binding.target, key.id)) else null
    }

    override suspend fun observe(native: NativeRun): Observation = withContext(Dispatchers.IO) {
        val state = completion(native)?.state ?: if (active.containsKey(native.run)) State.RUNNING else State.UNCONFIRMED
        Observation(native, state)
    }

    override suspend fun result(native: NativeRun): Answer? = withContext(Dispatchers.IO) {
        completion(native)?.takeIf { it.state == State.COMPLETED }?.answer?.let { Answer(native, it) }
    }

    override suspend fun cancel(native: NativeRun, beforeInterrupt: suspend () -> Unit): Observation = withContext(Dispatchers.IO) {
        val directory = directory(native)
        // Never reuse an OS pid after restart. Only signal the exact process handle we created.
        active[native.run]?.let { process ->
            beforeInterrupt()
            synchronized(process) {
                if (process.isAlive && process.toHandle().destroy()) {
                    Files.createFile(directory.resolve("cancel"))
                }
            }
        }
        observe(native)
    }
}

internal fun ProcessBuilder.isolateCodex(executable: Path, home: Path) {
    // Do not forward the caller's personal thread, database, credentials or tool bindings.
    environment().apply {
        clear()
        put("PATH", "${executable.parent}:/usr/bin:/bin:/usr/sbin:/sbin")
        put("HOME", home.toString())
        put("CODEX_HOME", home.toString())
        put("CODEX_SQLITE_HOME", home.toString())
        put("LANG", "en_US.UTF-8")
    }
}
