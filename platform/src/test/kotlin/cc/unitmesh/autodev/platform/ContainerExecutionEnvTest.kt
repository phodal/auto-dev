package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FakeContainerRunner : ContainerRunner {
    val created = mutableListOf<ContainerSpec>()
    val execs = mutableListOf<List<String>>()
    val stopped = mutableListOf<String>()
    val removed = mutableListOf<String>()
    var nextExec: ContainerExecResult = ContainerExecResult(0, "ok")
    var running = true
    private var seq = 0

    override fun create(spec: ContainerSpec): String {
        created += spec
        seq += 1
        running = true
        return "ctr-$seq"
    }

    override fun exec(
        containerId: String,
        command: String,
        timeoutMillis: Long?,
        environment: Map<String, String>,
        workdir: String,
    ): ContainerExecResult {
        execs += CliContainerRunner.execArgs("docker", containerId, command, environment, workdir)
        if (timeoutMillis != null && timeoutMillis < 10) {
            return ContainerExecResult(-1, "timeout", timedOut = true)
        }
        return nextExec
    }

    override fun stop(containerId: String) {
        stopped += containerId
        running = false
    }

    override fun remove(containerId: String) {
        removed += containerId
    }

    override fun isRunning(containerId: String): Boolean = running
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
        assertTrue("--cpus" in args && args[args.indexOf("--cpus") + 1] == "1.0")
        assertTrue("--memory" in args && args[args.indexOf("--memory") + 1] == "512m")
        assertTrue("--pids-limit" in args && args[args.indexOf("--pids-limit") + 1] == "256")
        assertTrue(args.any { it.startsWith("type=bind,src=") && it.endsWith("dst=/workspace") })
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
        assertTrue(runner.execs.single().contains("echo hi"))
        assertFailsWith<IllegalStateException> {
            env.process!!.run("sleep 10", 0.001, OperationContext("c4", AbortSignal())) { }
        }
        env.close()
        assertEquals(listOf("ctr-1"), runner.stopped)
        assertEquals(listOf("ctr-1"), runner.removed)
        env.close()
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
}
