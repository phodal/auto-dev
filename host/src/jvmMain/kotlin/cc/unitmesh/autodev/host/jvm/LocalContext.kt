package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.context.ContextEngine
import cc.unitmesh.autodev.context.jvm.openJvmContextEngine
import java.nio.file.Path

/** Opens a local context engine for one workspace. Memory stays in [memoryFile] when provided. */
fun openLocalContext(workspace: Path, memoryFile: Path? = null): ContextEngine =
    openJvmContextEngine(workspace, memoryFile)
