package cc.unitmesh.autodev.worker

import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Start the outbound machine daemon. Token comes from AUTODEV4_MACHINE_TOKEN and is never printed. */
fun main(args: Array<String>) = runBlocking {
    var base = "http://127.0.0.1:8080"
    var workspace: Path? = null
    var allowShell = false
    var index = 0
    while (index < args.size) {
        when (val flag = args[index++]) {
            "--api-url" -> base = args[index++]
            "--workspace" -> workspace = Path.of(args[index++]).toRealPath()
            "--allow-shell" -> allowShell = true
            else -> error("Unknown daemon option $flag")
        }
    }
    val token = requireNotNull(System.getenv("AUTODEV4_MACHINE_TOKEN")) { "AUTODEV4_MACHINE_TOKEN is required" }
    runDaemon(base.trimEnd('/'), token, requireNotNull(workspace) { "--workspace is required" }, allowShell)
}
