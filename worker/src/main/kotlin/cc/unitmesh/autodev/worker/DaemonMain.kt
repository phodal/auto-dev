package cc.unitmesh.autodev.worker

import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Start the outbound machine daemon. Token comes from AUTODEV4_MACHINE_TOKEN and is never printed. */
fun main(args: Array<String>) = runBlocking {
    var base = "http://127.0.0.1:8080"
    var workspace: Path? = null
    var allowShell = false
    var stateDir: Path? = null
    var index = 0
    while (index < args.size) {
        when (val flag = args[index++]) {
            "--api-url" -> base = args[index++]
            "--workspace" -> workspace = Path.of(args[index++]).toRealPath()
            "--allow-shell" -> allowShell = true
            "--state-dir" -> stateDir = Path.of(args[index++]).toAbsolutePath()
            else -> error("Unknown daemon option $flag")
        }
    }
    val token = requireNotNull(System.getenv("AUTODEV4_MACHINE_TOKEN")) { "AUTODEV4_MACHINE_TOKEN is required" }
    val root = requireNotNull(workspace) { "--workspace is required" }
    val resolvedState = stateDir ?: defaultInvocationStateDir(root, "daemon")
    val journalLock = InvocationDbLock(resolvedState)
    val invocations = cc.unitmesh.autodev.storage.sqlite.SqliteInvocationStore.open(resolvedState.resolve("invocations.db"))
    try {
        runDaemon(base.trimEnd('/'), token, root, allowShell, invocations)
    } finally {
        invocations.close()
        journalLock.close()
    }
}
