package cc.unitmesh.autodev.worker

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Standalone execution plane. Secrets are read from the environment and never printed. */
fun main(args: Array<String>): Unit = runBlocking {
    val options = parseWorkerOptions(args.toList())
    val token = requireNotNull(System.getenv("AUTODEV4_WORKER_TOKEN")) { "AUTODEV4_WORKER_TOKEN is required" }
    val journalLock = InvocationDbLock(options.stateDir)
    val invocations = cc.unitmesh.autodev.storage.sqlite.SqliteInvocationStore.open(options.stateDir.resolve("invocations.db"))
    val server = embeddedServer(CIO, host = options.host, port = options.port) {
        worker(options.workspace, token, options.allowShell, invocations)
    }
    server.start(wait = false)
    val port = server.engine.resolvedConnectors().single().port
    println("AUTODEV4_WORKER_READY $port")
    System.out.flush()
    Runtime.getRuntime().addShutdownHook(Thread {
        server.stop(500, 3_000)
        invocations.close()
        journalLock.close()
    })
    kotlinx.coroutines.awaitCancellation()
}

internal data class WorkerOptions(
    val workspace: Path,
    val host: String,
    val port: Int,
    val allowShell: Boolean,
    val stateDir: Path,
)

internal fun parseWorkerOptions(args: List<String>): WorkerOptions {
    var workspace: Path? = null
    var host = "127.0.0.1"
    var port = 0
    var allowShell = false
    var stateDir: Path? = null
    val seen = mutableSetOf<String>()
    var index = 0
    while (index < args.size) {
        val flag = args[index++]
        require(seen.add(flag)) { "Duplicate worker option" }
        if (flag == "--allow-shell") {
            allowShell = true
            continue
        }
        require(flag in setOf("--workspace", "--host", "--port", "--state-dir") && index < args.size) { "Invalid worker option" }
        val value = args[index++]
        when (flag) {
            "--workspace" -> workspace = Path.of(value).toRealPath()
            "--host" -> host = value.also { require(it.isNotBlank()) }
            "--port" -> port = value.toInt().also { require(it in 0..65535) }
            "--state-dir" -> stateDir = Path.of(value).toAbsolutePath()
        }
    }
    val root = requireNotNull(workspace) { "--workspace is required" }
    val resolvedState = stateDir ?: defaultInvocationStateDir(root, "worker")
    return WorkerOptions(root, host, port, allowShell, resolvedState)
}
