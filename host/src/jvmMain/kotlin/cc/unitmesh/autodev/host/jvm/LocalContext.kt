package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.context.ContextSession
import cc.unitmesh.autodev.context.jvm.memoraInvocation as contextMemoraInvocation
import cc.unitmesh.autodev.context.jvm.openJvmContextEngine
import cc.unitmesh.autodev.context.jvm.runMemora as contextRunMemora
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

/** Opens a local context engine for one workspace. Memory stays in [memoryFile] when provided. */
fun openLocalContext(workspace: Path, memoryFile: Path? = null): ContextSession =
    openJvmContextEngine(workspace, memoryFile)

fun memoraInvocation(args: List<String>): Boolean = contextMemoraInvocation(args)

fun runMemora(
    args: List<String>,
    env: Map<String, String>,
    stdin: InputStream,
    stdout: OutputStream,
    stderr: OutputStream,
): Int = contextRunMemora(args, env, stdin, stdout, stderr)
