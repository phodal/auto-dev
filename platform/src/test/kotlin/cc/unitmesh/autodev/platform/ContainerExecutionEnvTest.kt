package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeContainerRunner : ContainerRunner {
    val created = mutableListOf<ContainerSpec>()
    val execs = mutableListOf<List<String>>()
    val stopped = mutableListOf<String>()
    val removed = mutableListOf<String>()
    var nextExec: ContainerExecResult = ContainerExecResult(0, "ok")
    var failRemove: String? = null
    var running = true
    private val runningIds = mutableSetOf<String>()
    private val named = mutableMapOf<String, NamedContainer>()
    private var seq = 0

    fun seedLeftover(name: String, id: String, running: Boolean, owner: String?) {
        named[name] = NamedContainer(id, running, owner)
        if (running) {
            runningIds += id
            this.running = true
        }
    }

    override fun create(spec: ContainerSpec): String {
        if (named.containsKey(spec.name)) {
            throw IllegalStateException("Conflict. The container name \"${spec.name}\" is already in use")
        }
        created += spec
        seq += 1
        val id = "ctr-$seq"
        runningIds += id
        named[spec.name] = NamedContainer(id, true, spec.name)
        running = true
        return id
    }

    override fun exec(
        containerId: String,
        command: String,
        timeoutMillis: Long?,
        environment: Map<String, String>,
        workdir: String,
    ): ContainerExecResult {
        execs += CliContainerRunner.execArgs("docker", containerId, command, environment, workdir, timeoutMillis)
        if (timeoutMillis != null && timeoutMillis < 10) {
            return ContainerExecResult(-1, "timeout", timedOut = true)
        }
        return nextExec
    }

    override fun stop(containerId: String) {
        stopped += containerId
        runningIds -= containerId
        if (runningIds.isEmpty()) running = false
    }

    override fun remove(containerId: String) {
        failRemove?.let { throw IllegalStateException(it) }
        removed += containerId
        val namedHit = named[containerId]
        if (namedHit != null) {
            runningIds -= namedHit.id
            named.remove(containerId)
        }
        runningIds -= containerId
        named.entries.removeIf { it.value.id == containerId }
        if (runningIds.isEmpty()) running = false
    }

    override fun isRunning(containerId: String): Boolean = running && containerId in runningIds

    override fun findByName(name: String): NamedContainer? = named[name]

    fun markStopped(containerId: String) {
        runningIds -= containerId
        if (runningIds.isEmpty()) running = false
    }
}

class ContainerExecutionEnvTest {
    @Test fun createArgsApplyIsolationBaselineAndAllowlist() {
        val workdir = Files.createTempDirectory("container-args")
        val spec = ContainerSpec(
            name = "autodev-mch1",
            image = "debian:bookworm-slim",
            workdir = workdir,
            environment = mapOf(
                "PATH" to "/usr/bin",
                "HOME" to "/workspace",
                "AWS_SECRET_ACCESS_KEY" to "should-not-pass",
                "AUTODEV_TOKEN" to "secret",
            ),
        )
        val args = CliContainerRunner.createArgs(spec)
        assertTrue("--network" in args && args[args.indexOf("--network") + 1] == "none")
        assertTrue("--read-only" in args)
        assertTrue("--tmpfs" in args && args[args.indexOf("--tmpfs") + 1] == "/tmp:rw,nosuid,nodev")
        assertTrue("--cpus" in args && args[args.indexOf("--cpus") + 1] == "1.0")
        assertTrue("--memory" in args && args[args.indexOf("--memory") + 1] == "512m")
        assertTrue("--pids-limit" in args && args[args.indexOf("--pids-limit") + 1] == "256")
        assertEquals(1, args.count { it.startsWith("type=bind,src=") })
        assertTrue(args.any { it.startsWith("type=bind,src=") && it.endsWith("dst=/workspace") })
        assertFalse(args.any { it.contains(".git") && it.startsWith("type=bind") })
        assertTrue(args.contains("PATH=/usr/bin"))
        assertTrue(args.contains("HOME=/workspace"))
        assertFalse(args.any { it.contains("AWS_SECRET_ACCESS_KEY") || it.contains("AUTODEV_TOKEN") || it.contains("should-not-pass") })
        workdir.toFile().deleteRecursively()
    }

    @Test fun fakeRunnerCoversCommandTimeoutAndDestroy() = runBlocking<Unit> {
        val workdir = Files.createTempDirectory("container-env")
        val runner = FakeContainerRunner()
        val env = ContainerExecutionEnv(
            target = "machine",
            workdir = workdir,
            runner = runner,
            spec = ContainerSpec("autodev-test", "debian:bookworm-slim", workdir),
            allowShell = true,
        )
        env.files.write("note.txt", "hello", null, OperationContext("c1", AbortSignal()))
        assertEquals("hello", env.files.read("note.txt", OperationContext("c2", AbortSignal())))
        val output = StringBuilder()
        val code = env.process!!.run("echo hi", 5.0, OperationContext("c3", AbortSignal())) { output.append(it) }
        assertEquals(0, code)
        assertEquals("ok", output.toString())
        assertEquals(1, runner.created.size)
        assertTrue(runner.execs.single().last().contains("echo hi"))
        assertFailsWith<IllegalStateException> {
            env.process!!.run("sleep 10", 0.001, OperationContext("c4", AbortSignal())) { }
        }
        env.close()
        assertEquals(listOf("ctr-1"), runner.stopped)
        assertEquals(listOf("ctr-1"), runner.removed)
        env.close()
        workdir.toFile().deleteRecursively()
    }

    @Test fun cliTimeoutFiresWhileStdoutStaysOpen() {
        val fake = installFakeDocker { command ->
            if (command.contains("sleep")) "exec sleep 30" else "echo fake-ok"
        }
        val runner = CliContainerRunner(engine = fake.engine)
        val started = System.currentTimeMillis()
        val result = runner.exec("ctr-timeout", "sleep 30", 400, emptyMap())
        val elapsed = System.currentTimeMillis() - started
        assertTrue(result.timedOut)
        assertTrue(elapsed < 10_000, "timeout waited ${elapsed}ms")
        fake.close()
    }

    @Test fun closeDestroysOnlyThatContainersChildren() {
        val fake = installFakeDocker { "exec sleep 20" }
        val runner = CliContainerRunner(engine = fake.engine)
        val firstDir = Files.createTempDirectory("ctr-close-a")
        val secondDir = Files.createTempDirectory("ctr-close-b")
        val first = ContainerExecutionEnv("machine", firstDir, runner, ContainerSpec("autodev-a", "debian", firstDir), true)
        val second = ContainerExecutionEnv("machine", secondDir, runner, ContainerSpec("autodev-b", "debian", secondDir), true)
        val firstDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val secondDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstThread = Thread {
            runCatching {
                runBlocking {
                    first.process!!.run("sleep 20", 25.0, OperationContext("a", AbortSignal())) { }
                }
            }
            firstDone.set(true)
        }
        val secondThread = Thread {
            runCatching {
                runBlocking {
                    second.process!!.run("sleep 20", 25.0, OperationContext("b", AbortSignal())) { }
                }
            }
            secondDone.set(true)
        }
        firstThread.start()
        secondThread.start()
        Thread.sleep(400)
        first.close()
        firstThread.join(3_000)
        assertTrue(firstDone.get())
        assertFalse(secondDone.get())
        second.close()
        secondThread.join(3_000)
        firstDir.toFile().deleteRecursively()
        secondDir.toFile().deleteRecursively()
        fake.close()
    }

    @Test fun ensureStartedReusesOrRemovesOwnedLeftoverAfterRestart() {
        val workdir = Files.createTempDirectory("ctr-leftover")
        val runner = FakeContainerRunner()
        runner.seedLeftover("autodev-restart", "leftover-running", running = true, owner = "autodev-restart")
        val reused = ContainerExecutionEnv("machine", workdir, runner, ContainerSpec("autodev-restart", "debian", workdir), true)
        assertEquals("leftover-running", reused.ensureStarted())
        assertEquals(0, runner.created.size)
        reused.close()

        val stoppedRunner = FakeContainerRunner()
        stoppedRunner.seedLeftover("autodev-stopped", "leftover-stopped", running = false, owner = "autodev-stopped")
        val restarted = ContainerExecutionEnv("machine", workdir, stoppedRunner, ContainerSpec("autodev-stopped", "debian", workdir), true)
        val created = restarted.ensureStarted()
        assertEquals(listOf("leftover-stopped"), stoppedRunner.removed)
        assertEquals(1, stoppedRunner.created.size)
        assertTrue(created != "leftover-stopped")
        restarted.close()

        val foreign = FakeContainerRunner()
        foreign.seedLeftover("autodev-foreign", "foreign-ctr", running = true, owner = "someone-else")
        val blocked = ContainerExecutionEnv("machine", workdir, foreign, ContainerSpec("autodev-foreign", "debian", workdir), true)
        assertFailsWith<IllegalStateException> { blocked.ensureStarted() }
        assertEquals(emptyList(), foreign.removed)
        assertEquals(0, foreign.created.size)
        workdir.toFile().deleteRecursively()
    }

    @Test fun ensureStartedRemovesStoppedContainerBeforeRecreate() {
        val workdir = Files.createTempDirectory("ctr-restart")
        val runner = FakeContainerRunner()
        val env = ContainerExecutionEnv("machine", workdir, runner, ContainerSpec("autodev-restart", "debian", workdir), true)
        val first = env.ensureStarted()
        runner.markStopped(first)
        val second = env.ensureStarted()
        assertEquals(listOf(first), runner.removed)
        assertEquals(2, runner.created.size)
        assertTrue(first != second)
        env.close()
        workdir.toFile().deleteRecursively()
    }

    @Test fun createParsesContainerIdFromStdoutWhenStderrHasPullLogs() {
        val dir = Files.createTempDirectory("fake-docker-stderr")
        val engine = dir.resolve("docker")
        Files.writeString(
            engine,
            """
            #!/bin/sh
            cmd="${'$'}1"
            if [ "${'$'}cmd" = "run" ]; then
              echo "Unable to find image 'debian:bookworm-slim' locally" >&2
              echo "bookworm-slim: Pulling from library/debian" >&2
              echo "ctr-from-stdout"
              exit 0
            fi
            exit 0
            """.trimIndent() + "\n",
        )
        engine.toFile().setExecutable(true)
        val runner = CliContainerRunner(engine = engine.toAbsolutePath().toString())
        val workdir = Files.createTempDirectory("ctr-stderr-id")
        val id = runner.create(ContainerSpec("autodev-stderr", "debian:bookworm-slim", workdir))
        assertEquals("ctr-from-stdout", id)
        workdir.toFile().deleteRecursively()
        dir.toFile().deleteRecursively()
    }

    @Test fun commandStderrSecretsAreNotLoggedRaw() {
        val secret = "stderr-secret-token-xyz"
        val logged = mutableListOf<String>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) {
                logged += record.message.orEmpty()
                record.thrown?.message?.let { logged += it }
            }
            override fun flush() {}
            override fun close() {}
        }
        val root = java.util.logging.Logger.getLogger("")
        val cli = java.util.logging.Logger.getLogger("cc.unitmesh.autodev.platform.CliContainerRunner")
        root.addHandler(handler)
        cli.addHandler(handler)
        try {
            val fake = installExecDocker { command ->
                "printf '%s\\n' '$secret' >&2; printf 'ok\\n'"
            }
            val runner = CliContainerRunner(engine = fake.engine)
            val result = runner.exec("ctr-secret", "ignored", 5_000, emptyMap())
            assertTrue(result.stderr.contains(secret) || result.output.contains(secret))
            assertFalse(logged.any { it.contains(secret) })
            fake.close()
        } finally {
            root.removeHandler(handler)
            cli.removeHandler(handler)
        }
    }

    @Test fun mixedStdoutAndStderrKeepArrivalOrder() {
        val fake = installExecDocker { "printf 'first\\n' >&2; sleep 0.05; printf 'second\\n'" }
        val runner = CliContainerRunner(engine = fake.engine)
        val result = runner.exec("ctr-order", "ignored", 5_000, emptyMap())
        val first = result.output.indexOf("first")
        val second = result.output.indexOf("second")
        assertTrue(first >= 0 && second >= 0, result.output)
        assertTrue(first < second, result.output)
        fake.close()
    }

    @Test fun removeTreatsMissingContainerAsSuccessAndSurfacesOtherFailures() {
        val missingDir = Files.createTempDirectory("fake-docker-rm-missing")
        val missingEngine = missingDir.resolve("docker")
        Files.writeString(
            missingEngine,
            """
            #!/bin/sh
            echo "Error: No such container: missing" >&2
            exit 1
            """.trimIndent() + "\n",
        )
        missingEngine.toFile().setExecutable(true)
        CliContainerRunner(engine = missingEngine.toAbsolutePath().toString()).remove("missing")
        missingDir.toFile().deleteRecursively()

        val brokenDir = Files.createTempDirectory("fake-docker-rm-fail")
        val brokenEngine = brokenDir.resolve("docker")
        Files.writeString(
            brokenEngine,
            """
            #!/bin/sh
            echo "permission denied" >&2
            exit 1
            """.trimIndent() + "\n",
        )
        brokenEngine.toFile().setExecutable(true)
        assertFailsWith<IllegalStateException> {
            CliContainerRunner(engine = brokenEngine.toAbsolutePath().toString()).remove("busy")
        }
        brokenDir.toFile().deleteRecursively()
    }

    @Test fun linkedWorktreeMountsOnlyTheSessionWorkspace() {
        val repo = Files.createTempDirectory("ctr-git-repo")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        Files.writeString(repo.resolve("secret-host.txt"), "do-not-mount\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val worktree = Files.createTempDirectory("ctr-git-worktree")
        Files.deleteIfExists(worktree)
        git(repo, "worktree", "add", "-b", "autodev/session", worktree.toString())
        val gitFile = Files.readString(worktree.resolve(".git")).trim()
        assertTrue(gitFile.startsWith("gitdir:"))
        val gitDir = Path.of(gitFile.removePrefix("gitdir:").trim()).toAbsolutePath().normalize()
        val machine = Record(
            "machine", "mch-git", "org", null,
            jsonOf("source_kind" to "container", "workspace" to worktree.toString()),
            0,
        )
        val spec = ContainerEnvRegistry.specOf(machine, worktree)
        val args = CliContainerRunner.createArgs(spec)
        assertEquals(1, args.count { it.startsWith("type=bind,src=") })
        assertTrue(args.any { it == "type=bind,src=${worktree.toAbsolutePath()},dst=/workspace" })
        assertFalse(args.any { it.contains("src=$gitDir") })
        assertFalse(args.any { it.contains("src=${repo.toAbsolutePath()}") })
        assertFalse(args.any { it.contains(".git") && it.startsWith("type=bind") && !it.contains("dst=/workspace") })
        git(repo, "worktree", "remove", "--force", worktree.toString())
        repo.toFile().deleteRecursively()
    }

    @Test fun forgedWorkspaceGitPointerDoesNotMountArbitraryHostPath() {
        val worktree = Files.createTempDirectory("ctr-forged-git")
        val victim = Files.createTempDirectory("ctr-victim-git")
        Files.createDirectories(victim.resolve("hooks"))
        Files.writeString(victim.resolve("HEAD"), "ref: refs/heads/main\n")
        Files.writeString(victim.resolve("config"), "[core]\n")
        Files.createDirectories(victim.resolve("objects"))
        Files.writeString(worktree.resolve(".git"), "gitdir: ${victim.toAbsolutePath()}\n")
        val machine = Record(
            "machine", "mch-forged", "org", null,
            jsonOf("source_kind" to "container", "workspace" to worktree.toString()),
            0,
        )
        val spec = ContainerEnvRegistry.specOf(machine, worktree)
        val args = CliContainerRunner.createArgs(spec)
        assertEquals(worktree.toAbsolutePath().normalize(), spec.workdir.toAbsolutePath().normalize())
        assertEquals(1, args.count { it.startsWith("type=bind,src=") })
        assertTrue(args.any { it == "type=bind,src=${worktree.toAbsolutePath()},dst=/workspace" })
        assertFalse(args.any { it.contains(victim.toAbsolutePath().toString()) })
        assertFalse(args.any { mount ->
            mount.startsWith("type=bind,src=") && mount.contains(".git") && !mount.contains("dst=/workspace")
        })
        worktree.toFile().deleteRecursively()
        victim.toFile().deleteRecursively()
    }

    @Test fun execArgsWrapTimeoutInIndependentSession() {
        val args = CliContainerRunner.execArgs("docker", "ctr-1", "sleep 30", emptyMap(), "/workspace", 400, "abc123")
        val command = args.last()
        assertFalse(command.contains("setsid"))
        assertTrue(command.startsWith("timeout --kill-after=5s 0.4s "))
        assertTrue(command.contains("sleep 30"))
        assertFalse(command.contains("kill -TERM -1"))
        assertFalse(command.contains("kill -KILL -1"))
        assertFalse(CliContainerRunner.timeoutCleanupCommand("abc123").contains("-1"))
    }

    @Test fun wrapExecCommandPropagatesFailedExitCodeFromSessionLeader() {
        val wrapped = CliContainerRunner.wrapExecCommand("exit 42", null, "fail42")
        val process = ProcessBuilder("setsid", "--wait", "/bin/bash", "--noprofile", "--norc", "-c", wrapped)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(5, TimeUnit.SECONDS), output)
        assertEquals(42, process.exitValue(), output)
    }

    @Test fun wrapExecCommandTimeoutReturns124() {
        val wrapped = CliContainerRunner.wrapExecCommand("sleep 30", 400, "to124")
        val started = System.currentTimeMillis()
        val process = ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", wrapped)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(8, TimeUnit.SECONDS), output)
        val elapsed = System.currentTimeMillis() - started
        assertEquals(124, process.exitValue(), output)
        assertTrue(elapsed < 6_000, "timeout waited ${elapsed}ms")
    }

    @Test fun commandTimeoutKillsDetachedInContainerProcess() {
        val unrelated = ProcessBuilder("sleep", "30").start()
        try {
            val wrapped = CliContainerRunner.wrapExecCommand(
                "sleep 30 >/dev/null 2>&1 & echo \$!; wait",
                400,
                "killgrp",
            )
            val process = ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", wrapped)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            assertTrue(process.waitFor(8, TimeUnit.SECONDS), output)
            assertEquals(124, process.exitValue(), output)
            val pid = output.lineSequence().map { it.trim() }.last { it.isNotEmpty() }
            val stillAlive = ProcessBuilder("sh", "-c", "kill -0 $pid 2>/dev/null").start().let {
                it.waitFor(2, TimeUnit.SECONDS) && it.exitValue() == 0
            }
            assertFalse(stillAlive, "detached pid $pid still running after timeout")
            assertTrue(unrelated.isAlive, "timeout cleanup killed an unrelated process")
            val cleanup = CliContainerRunner.timeoutCleanupCommand("killgrp")
            assertFalse(cleanup.contains("-1"))
            assertFalse(wrapped.contains("-1"))
        } finally {
            unrelated.destroyForcibly()
            unrelated.waitFor(2, TimeUnit.SECONDS)
        }
    }

    @Test fun registryCachesSeparatelyByAllowShellAndHonorsInjectedRunner() {
        val workdir = Files.createTempDirectory("ctr-cache")
        val runner = FakeContainerRunner()
        var injections = 0
        val registry = ContainerEnvRegistry {
            injections += 1
            runner
        }
        val machine = Record(
            "machine", "mch-cache", "org", null,
            jsonOf("source_kind" to "container", "workspace" to workdir.toString()),
            0,
        )
        val readOnly = registry.open(machine, allowShell = false)
        val shell = registry.open(machine, allowShell = true)
        assertEquals(null, readOnly.process)
        assertTrue(shell.process != null)
        assertEquals(2, injections)
        registry.close()
        workdir.toFile().deleteRecursively()
    }

    @Test fun registryReusesContainersByMachineAndWorkspace() {
        val machineDir = Files.createTempDirectory("ctr-machine-ws")
        val worktree = Files.createTempDirectory("ctr-worktree-ws")
        val runner = FakeContainerRunner()
        val registry = ContainerEnvRegistry { runner }
        val machine = Record(
            "machine", "mch-ws", "org", null,
            jsonOf("source_kind" to "container", "workspace" to machineDir.toString()),
            0,
        )
        val machineEnv = registry.open(machine, allowShell = true)
        val worktreeEnv = registry.open(machine, allowShell = true, workspace = worktree)
        machineEnv.ensureStarted()
        worktreeEnv.ensureStarted()
        assertEquals(2, runner.created.size)
        assertEquals(machineDir.toAbsolutePath().normalize(), runner.created[0].workdir.toAbsolutePath().normalize())
        assertEquals(worktree.toAbsolutePath().normalize(), runner.created[1].workdir.toAbsolutePath().normalize())
        assertTrue(runner.created[0].name != runner.created[1].name)
        registry.close("mch-ws")
        machineDir.toFile().deleteRecursively()
        worktree.toFile().deleteRecursively()
    }

    @Test fun emptyRegistryStillRemovesLeftoverContainerByName() {
        val workdir = Files.createTempDirectory("ctr-reclaim")
        val runner = FakeContainerRunner()
        runner.seedLeftover("autodev-mch-reclaim", "leftover-reclaim", running = true, owner = "autodev-mch-reclaim")
        val registry = ContainerEnvRegistry { runner }
        val machine = Record(
            "machine", "mch-reclaim", "org", null,
            jsonOf("source_kind" to "container", "workspace" to workdir.toString()),
            0,
        )
        registry.reclaim(machine)
        assertTrue(runner.removed.contains("autodev-mch-reclaim"))
        assertNull(runner.findByName("autodev-mch-reclaim"))
        workdir.toFile().deleteRecursively()
    }

    @Test fun reclaimDoesNotSwallowRemoveFailures() {
        val workdir = Files.createTempDirectory("ctr-reclaim-fail")
        val runner = FakeContainerRunner()
        runner.failRemove = "disk busy"
        val registry = ContainerEnvRegistry { runner }
        val machine = Record(
            "machine", "mch-reclaim-fail", "org", null,
            jsonOf("source_kind" to "container", "workspace" to workdir.toString()),
            0,
        )
        assertFailsWith<IllegalStateException> { registry.reclaim(machine) }
        workdir.toFile().deleteRecursively()
    }

    @Test fun realContainerLifecycleIsGatedByEnvironmentVariable() {
        if (System.getenv("AUTODEV4_CONTAINER_TESTS") != "1") return
        val workdir = Files.createTempDirectory("container-real")
        val runner = CliContainerRunner()
        val env = ContainerExecutionEnv(
            target = "machine",
            workdir = workdir,
            runner = runner,
            spec = ContainerSpec("autodev-real-${System.nanoTime()}", "docker.io/library/debian:bookworm-slim", workdir),
            allowShell = true,
        )
        try {
            val output = StringBuilder()
            val code = runBlocking {
                env.process!!.run("echo sandbox", 10.0, OperationContext("real", AbortSignal())) { output.append(it) }
            }
            assertEquals(0, code)
            assertTrue(output.contains("sandbox"))
        } finally {
            env.close()
            workdir.toFile().deleteRecursively()
        }
    }

    private data class FakeDocker(val engine: String, val dir: java.nio.file.Path) {
        fun close() {
            dir.toFile().deleteRecursively()
        }
    }

    private fun git(cwd: Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    private fun installExecDocker(commandBody: (String) -> String): FakeDocker {
        val dir = Files.createTempDirectory("fake-docker-exec")
        val engine = dir.resolve("docker")
        Files.writeString(
            engine,
            """
            #!/bin/sh
            cmd="${'$'}1"
            shift
            if [ "${'$'}cmd" = "exec" ]; then
              command=""
              while [ ${'$'}# -gt 0 ]; do
                if [ "${'$'}1" = "-c" ]; then
                  shift
                  command="${'$'}1"
                  break
                fi
                shift
              done
              /bin/sh -c "${commandBody("exec").replace("\"", "\\\"")}"
              exit ${'$'}?
            fi
            exit 0
            """.trimIndent() + "\n",
        )
        engine.toFile().setExecutable(true)
        return FakeDocker(engine.toAbsolutePath().toString(), dir)
    }

    private fun installFakeDocker(commandBody: (String) -> String): FakeDocker {
        val dir = Files.createTempDirectory("fake-docker")
        val engine = dir.resolve("docker")
        Files.writeString(
            engine,
            """
            #!/bin/sh
            cmd="${'$'}1"
            shift
            case "${'$'}cmd" in
              run)
                name=""
                while [ ${'$'}# -gt 0 ]; do
                  if [ "${'$'}1" = "--name" ]; then name="${'$'}2"; fi
                  shift
                done
                echo "${'$'}{name:-ctr-fake}"
                ;;
              exec)
                command=""
                while [ ${'$'}# -gt 0 ]; do
                  if [ "${'$'}1" = "-c" ]; then
                    shift
                    command="${'$'}1"
                    break
                  fi
                  shift
                done
                case "${'$'}command" in
                  *sleep*) ${commandBody("sleep")} ;;
                  *) ${commandBody("other")} ;;
                esac
                ;;
              inspect) echo true ;;
              stop|rm) exit 0 ;;
              *) exit 0 ;;
            esac
            """.trimIndent() + "\n",
        )
        engine.toFile().setExecutable(true)
        return FakeDocker(engine.toAbsolutePath().toString(), dir)
    }
}
