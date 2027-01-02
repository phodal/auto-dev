package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.jvm.HarnessExportRequest
import cc.unitmesh.autodev.host.jvm.exportExecutionHarness
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

private val SNAPSHOT_JSON = Json { prettyPrint = true }

internal fun runHarnessCommand(args: List<String>, out: PrintStream): Int {
    val parsed = HarnessExportArguments(args)
    exportExecutionHarness(
        HarnessExportRequest(
            workspace = parsed.workspace,
            output = parsed.output,
            effects = parsed.effects,
            loadProjectResources = parsed.resources,
            loadProjectContext = parsed.projectContext,
            codeMode = parsed.codeMode,
            runtime = label("version"),
        ),
    )
    out.println(label("harnessExported") + " " + parsed.output.toAbsolutePath().normalize())
    return 0
}

internal class HarnessExportArguments(args: List<String>) {
    private val flags = mutableSetOf<String>()
    private val values = mutableMapOf<String, String>()
    val workspace: Path
    val output: Path
    val resources get() = "--no-resources" !in flags
    val projectContext get() = "--project-context" in flags
    val codeMode get() = "--code-mode" in flags
    val effects get() = buildSet {
        add(Effect.READ)
        if ("--allow-write" in flags) add(Effect.WRITE)
        if ("--allow-shell" in flags) add(Effect.PROCESS)
    }

    init {
        require(args.take(2) == listOf("harness", "export")) { label("invalidOption") }
        var index = 2
        while (index < args.size) {
            val key = args[index++]
            when (key) {
                "--workspace", "--output" -> {
                    val value = args.getOrNull(index++)
                    require(!value.isNullOrBlank() && !value.startsWith("--") && key !in values) { label("invalidOption") }
                    values[key] = value
                }
                "--allow-write", "--allow-shell", "--project-context", "--no-resources", "--code-mode" ->
                    require(flags.add(key)) { label("invalidOption") }
                else -> throw IllegalArgumentException(label("invalidOption"))
            }
        }
        require("--workspace" in values && "--output" in values) { label("harnessExportUsage") }
        require(!projectContext || resources) { label("conflictingContext") }
        workspace = Path.of(values.getValue("--workspace"))
        output = Path.of(values.getValue("--output"))
    }
}

internal fun writeHarnessSnapshot(path: Path, snapshot: JsonObject, workspace: Path, harnessDir: Path?) {
    val target = path.toAbsolutePath().normalize()
    require(!Files.exists(target, NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)) { label("invalidHarnessSnapshot") }
    val parent = target.parent ?: throw IllegalArgumentException(label("invalidHarnessSnapshot"))
    require(Files.isDirectory(parent, NOFOLLOW_LINKS) && !Files.isSymbolicLink(parent)) {
        label("invalidHarnessSnapshot")
    }
    val destination = parent.toRealPath().resolve(target.fileName)
    fun outside(root: Path) {
        val bound = root.toRealPath()
        require(destination != bound && !destination.startsWith(bound) && !bound.startsWith(destination)) {
            label("harnessSnapshotScope")
        }
    }
    outside(workspace)
    if (harnessDir != null) {
        require(!Files.isSymbolicLink(harnessDir.toAbsolutePath().normalize())) { label("invalidHarnessSnapshot") }
        outside(harnessDir)
    }
    val text = SNAPSHOT_JSON.encodeToString(JsonObject.serializer(), snapshot) + "\n"
    Files.writeString(destination, text, CREATE_NEW, WRITE)
}
