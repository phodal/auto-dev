package cc.unitmesh.autodev.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkerStateDirTest {
    @Test fun defaultStateDirWorksForRootAndUnwritableParent() {
        val rootOptions = parseWorkerOptions(listOf("--workspace", "/"))
        assertTrue(rootOptions.stateDir.startsWith(Path.of(System.getProperty("user.home"), ".autodev4", "worker")))
        val parent = Files.createTempDirectory("autodev-unwritable-parent")
        val workspace = Files.createDirectory(parent.resolve("ws"))
        Files.setPosixFilePermissions(
            parent,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
        )
        try {
            val options = parseWorkerOptions(listOf("--workspace", workspace.toString()))
            assertFalse(options.stateDir.startsWith(parent))
            Files.createDirectories(options.stateDir)
            assertTrue(Files.isDirectory(options.stateDir))
        } finally {
            Files.setPosixFilePermissions(
                parent,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
            parent.toFile().deleteRecursively()
        }
    }

    @Test fun secondWorkerCannotRecoverTheFirstProcessJournal() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-worker-lock")
        val state = workspace.resolve("state")
        val token = "worker-lock-${java.util.UUID.randomUUID()}"
        val first = startWorker(workspace, state, token)
        try {
            val secondLog = workspace.resolve("second.log")
            val second = startWorkerProcess(workspace, state, token, secondLog)
            val exited = withContext(Dispatchers.IO) { second.waitFor(8, TimeUnit.SECONDS) }
            assertTrue(exited, "second worker stayed alive")
            assertTrue(second.exitValue() != 0)
            val log = Files.readString(secondLog)
            assertTrue(log.contains("already owned"), log)
            assertFalse(log.contains(token), "Worker log exposed its token")
        } finally {
            first.destroy()
            withContext(Dispatchers.IO) {
                if (!first.waitFor(5, TimeUnit.SECONDS)) first.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            workspace.toFile().deleteRecursively()
        }
    }

    @Test fun invocationLockRejectsASecondOwner() {
        val state = Files.createTempDirectory("autodev-lock-unit")
        InvocationDbLock(state).use {
            assertFailsWith<IllegalStateException> { InvocationDbLock(state) }
        }
        state.toFile().deleteRecursively()
    }

    private suspend fun startWorker(workspace: Path, state: Path, token: String): Process {
        val log = workspace.resolve("first.log")
        val process = startWorkerProcess(workspace, state, token, log)
        withTimeout(15_000) {
            while (process.isAlive && Files.readAllLines(log).none { it.startsWith("AUTODEV4_WORKER_READY ") }) delay(25)
            check(process.isAlive) { Files.readString(log) }
        }
        return process
    }

    private fun startWorkerProcess(workspace: Path, state: Path, token: String, log: Path): Process {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        return ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), "cc.unitmesh.autodev.worker.WorkerMainKt",
            "--workspace", workspace.toString(),
            "--state-dir", state.toString(),
        ).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
            environment()["AUTODEV4_WORKER_TOKEN"] = token
        }.start()
    }
}
