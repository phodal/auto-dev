package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.jvm.JvmFileOperations
import cc.unitmesh.autodev.host.jvm.JvmSearchOperations
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

internal val CONTAINER_ENV_ALLOWLIST = setOf("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TZ", "HOME")
internal const val CONTAINER_CLI_OUTPUT_CAP = 1_048_576

data class ContainerLimits(
    val cpus: String = "1.0",
    val memory: String = "512m",
    val pids: Int = 256,
)

data class ContainerSpec(
    val name: String,
    val image: String,
    val workdir: Path,
    val network: String = "none",
    val readOnlyRoot: Boolean = true,
    val limits: ContainerLimits = ContainerLimits(),
    val environment: Map<String, String> = emptyMap(),
    val engine: String = "docker",
)

data class ContainerExecResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
    val stdout: String = output,
    val stderr: String = "",
)

data class NamedContainer(
    val id: String,
    val running: Boolean,
    val owner: String? = null,
)

internal const val CONTAINER_OWNER_LABEL = "autodev.owner"

/** Pluggable Docker/Podman runner. Tests inject a fake; production shells out to the CLI. */
interface ContainerRunner {
    fun create(spec: ContainerSpec): String
    fun exec(
        containerId: String,
        command: String,
        timeoutMillis: Long?,
        environment: Map<String, String>,
        workdir: String = "/workspace",
    ): ContainerExecResult
    fun stop(containerId: String)
    fun remove(containerId: String)
    fun isRunning(containerId: String): Boolean
    fun findByName(name: String): NamedContainer? = null
}

class CliContainerRunner(
    private val engine: String = detectEngine(),
) : ContainerRunner {
    private val children = ConcurrentHashMap<String, MutableSet<Process>>()

    override fun create(spec: ContainerSpec): String {
        val args = createArgs(spec.copy(engine = engine))
        val result = runCli(args, timeoutMillis = 60_000, containerKey = spec.name)
        if (result.exitCode != 0) {
            val detail = result.stderr.ifBlank { result.stdout }.ifBlank { result.output }
            throw IllegalStateException("Failed to start container: ${detail.take(512)}")
        }
        return lastNonEmptyLine(result.stdout) ?: spec.name
    }

    override fun exec(
        containerId: String,
        command: String,
        timeoutMillis: Long?,
        environment: Map<String, String>,
        workdir: String,
    ): ContainerExecResult {
        val cleanupId = newCleanupId()
        val args = execArgs(engine, containerId, command, environment, workdir, timeoutMillis, cleanupId)
        val result = runCli(args, hostWaitMillis(timeoutMillis), containerKey = containerId)
        val timedOut = result.timedOut || (timeoutMillis != null && timeoutMillis > 0L && result.exitCode == 124)
        if (timedOut) killTimedOutProcesses(containerId, cleanupId)
        return if (timedOut && !result.timedOut) result.copy(timedOut = true, exitCode = 124) else result
    }

    override fun stop(containerId: String) {
        runCatching { runCli(listOf(engine, "stop", "-t", "2", containerId), 10_000, containerKey = containerId) }
    }

    override fun remove(containerId: String) {
        val result = runCli(listOf(engine, "rm", "-f", containerId), 10_000, containerKey = containerId)
        if (result.exitCode == 0 || missingContainer(result)) return
        val detail = result.stderr.ifBlank { result.stdout }.ifBlank { result.output }
        throw IllegalStateException("Failed to remove container $containerId: ${detail.take(512)}")
    }

    private fun missingContainer(result: ContainerExecResult): Boolean {
        val detail = (result.stderr + "\n" + result.stdout + "\n" + result.output).lowercase()
        return detail.contains("no such container") ||
            detail.contains("no such object") ||
            detail.contains("no container with") ||
            detail.contains("does not exist")
    }

    override fun isRunning(containerId: String): Boolean {
        val result = runCli(listOf(engine, "inspect", "-f", "{{.State.Running}}", containerId), 10_000, containerKey = containerId)
        return result.exitCode == 0 && result.stdout.trim() == "true"
    }

    override fun findByName(name: String): NamedContainer? {
        val result = runCli(
            listOf(
                engine, "inspect", "-f",
                "{{.Id}}\t{{.State.Running}}\t{{index .Config.Labels \"$CONTAINER_OWNER_LABEL\"}}",
                name,
            ),
            10_000,
            containerKey = name,
        )
        if (result.exitCode != 0) return null
        val parts = result.stdout.trim().split('\t')
        if (parts.size < 2 || parts[0].isBlank()) return null
        val owner = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() && it != "<no value>" }
        return NamedContainer(parts[0], parts[1].trim() == "true", owner)
    }

    fun destroyChildren(containerId: String) {
        val processes = children.remove(containerId) ?: return
        processes.forEach { process ->
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
        }
    }

    private fun runCli(args: List<String>, timeoutMillis: Long?, containerKey: String): ContainerExecResult {
        val builder = ProcessBuilder(args)
        builder.environment().keys.retainAll(CONTAINER_ENV_ALLOWLIST)
        val process = builder.start()
        track(containerKey, process)
        try {
            process.outputStream.close()
            val capture = CliCapture()
            val stdoutReader = drain(process.inputStream, capture, stderr = false, "container-cli-stdout")
            val stderrReader = drain(process.errorStream, capture, stderr = true, "container-cli-stderr")
            val finished = if (timeoutMillis == null) {
                process.waitFor()
                true
            } else {
                process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            }
            if (!finished) {
                destroyProcessTree(process)
                stdoutReader.join(1_000)
                stderrReader.join(1_000)
                return capture.result(-1, timedOut = true)
            }
            stdoutReader.join(1_000)
            stderrReader.join(1_000)
            return capture.result(process.exitValue())
        } finally {
            untrack(containerKey, process)
        }
    }

    private fun drain(stream: java.io.InputStream, capture: CliCapture, stderr: Boolean, threadName: String): Thread =
        Thread({
            runCatching {
                stream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        capture.append(String(buffer, 0, read, Charsets.UTF_8), stderr)
                    }
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }

    private class CliCapture {
        private val lock = Any()
        private val stdout = StringBuilder()
        private val stderr = StringBuilder()
        private val combined = StringBuilder()

        fun append(chunk: String, stderrChunk: Boolean) {
            synchronized(lock) {
                val target = if (stderrChunk) stderr else stdout
                appendCapped(target, chunk)
                appendCapped(combined, chunk)
            }
        }

        fun result(exitCode: Int, timedOut: Boolean = false): ContainerExecResult = synchronized(lock) {
            ContainerExecResult(
                exitCode = exitCode,
                output = combined.toString(),
                timedOut = timedOut,
                stdout = stdout.toString(),
                stderr = stderr.toString(),
            )
        }

        private fun appendCapped(target: StringBuilder, chunk: String) {
            val remaining = CONTAINER_CLI_OUTPUT_CAP - target.length
            if (remaining > 0) target.append(chunk.take(remaining))
        }
    }

    private fun killTimedOutProcesses(containerId: String, cleanupId: String) {
        // Best-effort cleanup of the timed-out command's process group only.
        runCatching {
            runCli(
                listOf(
                    engine, "exec", containerId, "/bin/bash", "--noprofile", "--norc", "-c",
                    timeoutCleanupCommand(cleanupId),
                ),
                5_000,
                containerKey = containerId,
            )
        }
    }

    private fun destroyProcessTree(process: Process) {
        process.toHandle().descendants().forEach { child ->
            runCatching { child.destroy() }
            if (child.isAlive) runCatching { child.destroyForcibly() }
        }
        process.destroy()
        if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
        process.waitFor(1, TimeUnit.SECONDS)
    }

    private fun track(containerKey: String, process: Process) {
        children.computeIfAbsent(containerKey) { ConcurrentHashMap.newKeySet() } += process
    }

    private fun untrack(containerKey: String, process: Process) {
        children[containerKey]?.remove(process)
    }

    companion object {
        fun lastNonEmptyLine(text: String): String? =
            text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }

        fun detectEngine(): String {
            val configured = System.getenv("AUTODEV4_CONTAINER_ENGINE")?.trim().orEmpty()
            if (configured.isNotEmpty()) return configured
            return if (commandExists("docker")) "docker" else "podman"
        }

        private fun commandExists(name: String): Boolean =
            System.getenv("PATH").orEmpty().split(':').any { dir ->
                dir.isNotBlank() && Files.isExecutable(Path.of(dir, name))
            }

        fun createArgs(spec: ContainerSpec): List<String> {
            val engine = spec.engine.ifBlank { "docker" }
            val args = mutableListOf(
                engine, "run", "-d", "--name", spec.name,
                "--label", "$CONTAINER_OWNER_LABEL=${spec.name}",
                "--network", spec.network.ifBlank { "none" },
                "--cpus", spec.limits.cpus,
                "--memory", spec.limits.memory,
                "--pids-limit", spec.limits.pids.toString(),
                "--workdir", "/workspace",
                "--mount", "type=bind,src=${spec.workdir.toAbsolutePath()},dst=/workspace",
            )
            if (spec.readOnlyRoot) {
                args += "--read-only"
                args += listOf("--tmpfs", "/tmp:rw,nosuid,nodev")
            }
            sanitizeEnvironment(spec.environment).forEach { (key, value) ->
                args += listOf("-e", "$key=$value")
            }
            args += spec.image
            args += listOf("sleep", "infinity")
            return args
        }

        fun execArgs(
            engine: String,
            containerId: String,
            command: String,
            environment: Map<String, String>,
            workdir: String,
            timeoutMillis: Long? = null,
            cleanupId: String? = null,
        ): List<String> {
            val args = mutableListOf(engine, "exec", "-w", workdir)
            sanitizeEnvironment(environment).forEach { (key, value) ->
                args += listOf("-e", "$key=$value")
            }
            args += listOf(
                containerId, "/bin/bash", "--noprofile", "--norc", "-c",
                wrapExecCommand(command, timeoutMillis, cleanupId),
            )
            return args
        }

        /**
         * Run the user command in an independent process group and wait for its real
         * exit code. GNU timeout creates that group, returns 124 on expiry, and
         * escalates with KILL after 5s. Duration 0 disables the time limit.
         */
        fun wrapExecCommand(command: String, timeoutMillis: Long?, cleanupId: String? = null): String {
            val quoted = shellSingleQuote(command)
            val inner = recordedCommand(quoted, cleanupId)
            val duration = if (timeoutMillis == null || timeoutMillis <= 0L) {
                "0"
            } else {
                formatTimeoutSeconds(timeoutMillis)
            }
            return "timeout --kill-after=5s ${duration}s $inner"
        }

        fun timeoutCleanupCommand(cleanupId: String): String {
            val marker = shellSingleQuote(pgidFile(sanitizeCleanupId(cleanupId)))
            return "pgid=\$(cat $marker 2>/dev/null || true); " +
                "case \"\$pgid\" in \"\"|*[!0-9]*) exit 0 ;; esac; " +
                "if [ \"\$pgid\" -le 1 ]; then exit 0; fi; " +
                "kill -TERM -\"\$pgid\" >/dev/null 2>&1 || true; " +
                "kill -KILL -\"\$pgid\" >/dev/null 2>&1 || true; " +
                "rm -f $marker"
        }

        fun newCleanupId(): String = java.util.UUID.randomUUID().toString().replace("-", "")

        fun hostWaitMillis(timeoutMillis: Long?): Long? {
            if (timeoutMillis == null || timeoutMillis <= 0L) return timeoutMillis
            // Leave room for in-container TERM/KILL so the wrapper can return 124.
            return timeoutMillis + 6_000L
        }

        fun shellSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        private fun recordedCommand(quotedCommand: String, cleanupId: String?): String {
            if (cleanupId.isNullOrBlank()) {
                return "/bin/bash --noprofile --norc -c $quotedCommand"
            }
            val marker = shellSingleQuote(pgidFile(sanitizeCleanupId(cleanupId)))
            val record = "echo \$\$ > $marker; exec /bin/bash --noprofile --norc -c $quotedCommand"
            return "/bin/bash --noprofile --norc -c ${shellSingleQuote(record)}"
        }

        private fun pgidFile(cleanupId: String): String = "/tmp/.autodev-pgid-$cleanupId"

        private fun sanitizeCleanupId(cleanupId: String): String {
            val cleaned = cleanupId.filter { it.isLetterOrDigit() }
            require(cleaned.isNotEmpty()) { "cleanup id is required" }
            return cleaned
        }

        private fun formatTimeoutSeconds(timeoutMillis: Long): String {
            val seconds = timeoutMillis / 1000.0
            val whole = seconds.toLong()
            return if (seconds == whole.toDouble()) whole.toString() else {
                String.format(java.util.Locale.US, "%.3f", seconds).trimEnd('0').trimEnd('.')
            }
        }

        fun sanitizeEnvironment(environment: Map<String, String>): Map<String, String> =
            environment.filterKeys { it in CONTAINER_ENV_ALLOWLIST }
    }
}

/**
 * Isolated ExecutionEnv backed by a container. File and search operations use the
 * bind-mounted workdir; process execution runs inside the container.
 */
class ContainerExecutionEnv(
    override val target: String,
    workdir: Path,
    private val runner: ContainerRunner,
    private val spec: ContainerSpec,
    allowShell: Boolean,
) : ExecutionEnv, AutoCloseable {
    private val root = workdir.toAbsolutePath().also { Files.createDirectories(it) }
    override val files: FileOperations = JvmFileOperations(root)
    override val search: SearchOperations = JvmSearchOperations(root)
    override val capabilities: EnvironmentCapabilities = EnvironmentCapabilities(
        liveRecovery = "none",
        credentialEgress = spec.network != "none",
        networkIsolation = spec.network == "none",
    )
    private val lifecycle = Any()
    @Volatile private var containerId: String? = null
    @Volatile private var closed = false

    override val process: ProcessOperations? = if (!allowShell) null else ProcessOperations { command, timeout, context, emit ->
        context.checkActive()
        val id = ensureStarted()
        val timeoutMillis = timeout?.let {
            require(it.isFinite() && it > 0) { "Invalid timeout" }
            ceil(it * 1000).toLong()
        }
        val result = runner.exec(id, command, timeoutMillis, spec.environment)
        if (result.timedOut) error("Command timed out after $timeout seconds")
        emit(result.output)
        result.exitCode
    }

    fun ensureStarted(): String = synchronized(lifecycle) {
        check(!closed) { "Container execution environment is closed" }
        containerId?.let { existing ->
            if (runner.isRunning(existing)) return existing
            runCatching { runner.remove(existing) }
            containerId = null
        }
        runner.findByName(spec.name)?.let { leftover ->
            if (!belongsToThisMachine(leftover)) {
                error("Container name ${spec.name} is held by another owner")
            }
            if (leftover.running) {
                containerId = leftover.id
                return leftover.id
            }
            runner.remove(leftover.id)
        }
        val id = runner.create(spec.copy(workdir = root))
        containerId = id
        return id
    }

    private fun belongsToThisMachine(leftover: NamedContainer): Boolean =
        leftover.owner.isNullOrBlank() || leftover.owner == spec.name

    fun stop() = close()

    override fun close() {
        synchronized(lifecycle) {
            closed = true
            val id = containerId
            containerId = null
            if (id != null) {
                runCatching { runner.stop(id) }
                runCatching { runner.remove(id) }
                (runner as? CliContainerRunner)?.let { cli ->
                    cli.destroyChildren(id)
                    cli.destroyChildren(spec.name)
                }
            } else {
                (runner as? CliContainerRunner)?.destroyChildren(spec.name)
            }
        }
    }
}

class ContainerEnvRegistry(
    private val runner: () -> ContainerRunner = { CliContainerRunner() },
) : AutoCloseable {
    private val envs = ConcurrentHashMap<String, ContainerExecutionEnv>()

    fun open(machine: Record, allowShell: Boolean, workspace: Path? = null): ContainerExecutionEnv {
        val workdir = (workspace ?: Path.of(machine.data.str("workspace") ?: error("container workspace is required")))
            .toAbsolutePath()
            .normalize()
        val key = cacheKey(machine.id, allowShell, workdir)
        return envs.compute(key) { _, current ->
            current ?: ContainerExecutionEnv(
                target = "machine",
                workdir = workdir,
                runner = runner(),
                spec = specOf(machine, workdir),
                allowShell = allowShell,
            )
        }!!
    }

    fun close(machineId: String) {
        envs.keys.filter { it.startsWith("$machineId:") }.forEach { key ->
            envs.remove(key)?.close()
        }
    }

    fun closeWorkspace(machineId: String, workspace: Path) {
        val normalized = workspace.toAbsolutePath().normalize().toString()
        envs.keys.filter { key ->
            key.startsWith("$machineId:") && key.endsWith(":$normalized")
        }.forEach { key ->
            envs.remove(key)?.close()
        }
    }

    /** Remove the container bound to one workspace without touching other workspaces on the same machine. */
    fun reclaimWorkspace(machine: Record, workspace: Path) {
        val defaultWorkspace = machineWorkspace(machine)
        val name = containerName(machine.id, workspace, defaultWorkspace)
        runner().remove(name)
        closeWorkspace(machine.id, workspace)
    }

    /**
     * Close cached environments, then remove leftover host containers by deterministic
     * name even when the in-memory cache is empty after a restart.
     */
    fun reclaim(machine: Record, extraWorkspaces: Collection<Path> = emptyList()) {
        val defaultWorkspace = machineWorkspace(machine)
        val names = linkedSetOf("autodev-${machine.id}")
        extraWorkspaces.forEach { workspace ->
            names += containerName(machine.id, workspace, defaultWorkspace)
        }
        val cli = runner()
        names.forEach { name -> cli.remove(name) }
        close(machine.id)
    }

    override fun close() {
        envs.keys.toList().forEach { key ->
            envs.remove(key)?.close()
        }
    }

    companion object {
        internal fun cacheKey(machineId: String, allowShell: Boolean, workspace: Path) =
            "$machineId:$allowShell:${workspace.toAbsolutePath().normalize()}"

        internal fun machineWorkspace(machine: Record): Path? =
            machine.data.str("workspace")?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }

        fun containerName(machineId: String, workspace: Path, defaultWorkspace: Path?): String {
            val effective = workspace.toAbsolutePath().normalize()
            val fallback = defaultWorkspace?.toAbsolutePath()?.normalize()
            if (fallback == null || fallback == effective) return "autodev-$machineId"
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(effective.toString().toByteArray(Charsets.UTF_8))
            val hash = digest.joinToString("") { byte -> "%02x".format(byte) }.take(12)
            return "autodev-$machineId-$hash"
        }

        fun specOf(machine: Record, workdir: Path): ContainerSpec {
            val network = machine.data.str("network") ?: "none"
            val resolvedNetwork = if (network == "egress") {
                machine.data.str("egress_network") ?: "none"
            } else {
                "none"
            }
            return ContainerSpec(
                name = containerName(machine.id, workdir, machineWorkspace(machine)),
                image = machine.data.str("image") ?: "docker.io/library/debian:bookworm-slim",
                workdir = workdir,
                network = resolvedNetwork,
                readOnlyRoot = true,
                limits = ContainerLimits(
                    cpus = machine.data.str("cpus") ?: "1.0",
                    memory = machine.data.str("memory") ?: "512m",
                    pids = machine.data.int("pids") ?: 256,
                ),
                environment = mapOf(
                    "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "HOME" to "/workspace",
                    "LANG" to "C.UTF-8",
                    "TMPDIR" to "/tmp",
                ),
                engine = machine.data.str("engine") ?: CliContainerRunner.detectEngine(),
            )
        }
    }
}
