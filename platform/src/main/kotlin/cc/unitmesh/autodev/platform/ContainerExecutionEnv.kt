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
            throw IllegalStateException("Failed to start container: ${result.output.take(512)}")
        }
        return result.output.trim().ifBlank { spec.name }
    }

    override fun exec(
        containerId: String,
        command: String,
        timeoutMillis: Long?,
        environment: Map<String, String>,
        workdir: String,
    ): ContainerExecResult {
        val args = execArgs(engine, containerId, command, environment, workdir)
        return runCli(args, timeoutMillis, containerKey = containerId)
    }

    override fun stop(containerId: String) {
        runCatching { runCli(listOf(engine, "stop", "-t", "2", containerId), 10_000, containerKey = containerId) }
    }

    override fun remove(containerId: String) {
        runCatching { runCli(listOf(engine, "rm", "-f", containerId), 10_000, containerKey = containerId) }
    }

    override fun isRunning(containerId: String): Boolean {
        val result = runCli(listOf(engine, "inspect", "-f", "{{.State.Running}}", containerId), 10_000, containerKey = containerId)
        return result.exitCode == 0 && result.output.trim() == "true"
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
        val parts = result.output.trim().split('\t')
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
        val builder = ProcessBuilder(args).redirectErrorStream(true)
        builder.environment().keys.retainAll(CONTAINER_ENV_ALLOWLIST)
        val process = builder.start()
        track(containerKey, process)
        try {
            process.outputStream.close()
            val output = StringBuilder()
            val reader = Thread({
                runCatching {
                    process.inputStream.use { stream ->
                        val buffer = ByteArray(4096)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            synchronized(output) {
                                val remaining = CONTAINER_CLI_OUTPUT_CAP - output.length
                                if (remaining > 0) {
                                    output.append(String(buffer, 0, minOf(read, remaining), Charsets.UTF_8))
                                }
                            }
                        }
                    }
                }
            }, "container-cli-output").apply {
                isDaemon = true
                start()
            }
            val finished = if (timeoutMillis == null) {
                process.waitFor()
                true
            } else {
                process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            }
            if (!finished) {
                process.destroy()
                if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
                reader.join(1_000)
                return ContainerExecResult(-1, output.toString(), timedOut = true)
            }
            reader.join(1_000)
            return ContainerExecResult(process.exitValue(), output.toString())
        } finally {
            untrack(containerKey, process)
        }
    }

    private fun track(containerKey: String, process: Process) {
        children.computeIfAbsent(containerKey) { ConcurrentHashMap.newKeySet() } += process
    }

    private fun untrack(containerKey: String, process: Process) {
        children[containerKey]?.remove(process)
    }

    companion object {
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
            if (spec.readOnlyRoot) args += "--read-only"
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
        ): List<String> {
            val args = mutableListOf(engine, "exec", "-w", workdir)
            sanitizeEnvironment(environment).forEach { (key, value) ->
                args += listOf("-e", "$key=$value")
            }
            args += listOf(containerId, "/bin/bash", "--noprofile", "--norc", "-c", command)
            return args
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

    fun open(machine: Record, allowShell: Boolean): ContainerExecutionEnv {
        val workdir = Path.of(machine.data.str("workspace") ?: error("container workspace is required"))
        val key = cacheKey(machine.id, allowShell)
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
        listOf(false, true).forEach { allowShell ->
            envs.remove(cacheKey(machineId, allowShell))?.close()
        }
    }

    override fun close() {
        envs.keys.toList().forEach { key ->
            envs.remove(key)?.close()
        }
    }

    companion object {
        internal fun cacheKey(machineId: String, allowShell: Boolean) = "$machineId:$allowShell"

        fun specOf(machine: Record, workdir: Path): ContainerSpec {
            val network = machine.data.str("network") ?: "none"
            val resolvedNetwork = if (network == "egress") {
                machine.data.str("egress_network") ?: "none"
            } else {
                "none"
            }
            return ContainerSpec(
                name = "autodev-${machine.id}",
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
