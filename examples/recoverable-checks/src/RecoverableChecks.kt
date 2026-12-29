package cc.unitmesh.autodev.example

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val scenarios = listOf("normal", "fail", "crash", "cancel", "reconnect")
private val project = Path.of("").toRealPath()
private val cli = project.resolve("cli/build/install/autodev3/bin/autodev3")

fun main(args: Array<String>) = runBlocking {
    require(args.isEmpty() || (args.size == 2 && args[0] == "--scenario" && args[1] in scenarios + "all")) {
        "参数为 --scenario all|normal|fail|crash|cancel|reconnect"
    }
    val selected = args.lastOrNull() ?: "all"
    val runs = Files.createDirectories(project.resolve("build/recoverable-checks"))
    val output = Files.createTempDirectory(runs, "run-")
    println("受控模型，真实文件和测试进程。验收目录 $output")
    for (name in scenarios.filter { selected == "all" || selected == it }) {
        Example(Files.createDirectory(output.resolve(name))).runScenario(name)
    }
}

/** Each step is a separate process. Keep stdout and stderr together with the evidence for inspection. */
internal class Example(val root: Path) {
    private val processes = linkedMapOf<String, JsonObject>()
    val repo: Path = root.resolve("repo")
    val state: Path = root.resolve("state")
    private val binding = listOf("--workspace", "$repo", "--state-dir", "$state", "--session", "example", "--json")

    fun cliCommand(vararg args: String) = listOf(cli.toString()) + args.toList() + binding

    fun start(output: String, command: List<String>): Process {
        val builder = ProcessBuilder(command).directory(root.toFile())
            .redirectOutput(root.resolve(output).toFile())
            .redirectError(root.resolve("$output.stderr").toFile())
        builder.environment().apply {
            keys.retainAll(setOf("JAVA_HOME", "HOME", "LANG", "LC_ALL", "PATH", "TMPDIR", "USER"))
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
        }
        return builder.start().also { it.outputStream.close() }
    }

    fun record(output: String, process: Process) {
        processes[output] = buildJsonObject {
            put("pid", process.pid())
            put("exitCode", process.exitValue())
        }
    }

    fun execute(output: String, command: List<String>, expected: Int = 0): String {
        val process = start(output, command)
        try {
            check(process.waitFor(60, TimeUnit.SECONDS)) { "子进程超时，请查看 $root/$output.stderr" }
            record(output, process)
            check(process.exitValue() == expected) {
                "子进程退出码 ${process.exitValue()}，预期 $expected。请查看 $root/$output 和 $output.stderr"
            }
            return Files.readString(root.resolve(output))
        } finally {
            if (process.isAlive) {
                process.descendants().use { handles -> handles.forEach { it.destroyForcibly() } }
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    fun show(output: String): JsonObject = Json.parseToJsonElement(
        execute(output, cliCommand("evidence", "show")),
    ).jsonObject

    private fun checks(id: String, expected: Int): JsonObject = Json.parseToJsonElement(
        execute("$id.json", cliCommand("checks", "run", "--request-id", id, "--file", "sum.check.mjs", "--allow-shell"), expected),
    ).jsonObject

    private fun repair(mode: String, output: String = "$mode.log"): String = execute(output, listOf(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
        RepairWorker::class.java.name, root.toString(), mode,
    ), if (mode == "crash") 137 else 0)

    suspend fun runScenario(name: String) {
        Files.createDirectory(repo)
        for (file in listOf("README.md", "empty.mjs", "sum.mjs", "sum.check.mjs")) {
            Files.copy(project.resolve("conformance/fixtures/checks/$file"), repo.resolve(file))
        }
        fun git(label: String, vararg args: String) = execute("git-$label.log", listOf("git", "-C", "$repo") + args)
        git("init", "init", "-q")
        git("add", "add", "-A")
        git("commit", "-c", "user.name=Demo", "-c", "user.email=demo@example.invalid", "commit", "-qm", "fixture")
        check(show("initial.json").text("verification") == "not_run")
        check(checks("before", 1).text("verification") == "failed")
        when (name) {
            "crash" -> {
                check("BOUNDARY after-edit" in repair("crash"))
                check(show("crash.json").text("reason") == "unknown_outcome")
                repair("recover")
            }
            "reconnect" -> {
                val replay = withReconnect(root) { repair("normal") }
                Files.writeString(root.resolve("reconnect.json"), replay.toString())
            }
            else -> repair(if (name == "fail") "fail" else "normal")
        }
        val changed = show("after-edit.json")
        check(changed.text("verification") == "inconclusive")
        if (name == "cancel") {
            Files.writeString(root.resolve("cancellation.json"), cancelCheck().toString())
        } else {
            val after = checks("after", when (name) { "fail" -> 1; "crash" -> 3; else -> 0 })
            check(after == show("readback.json")) { "新 JVM 重读的证据不同" }
        }
        // Retry in another JVM even when the edited version still fails. The reservation must survive.
        check("BUDGET exhausted" in repair("normal", "retry.log"))
        val evidence = show("evidence.json")
        Files.writeString(root.resolve("processes.json"), JsonObject(processes).toString())
        val result = execute("verify.log", listOf("node", project.resolve("examples/recoverable-checks/verify.mjs").toString(), "$root"))
        println("$name  ${evidence.text("execution")}  ${evidence.text("verification")}  ${result.trim()}")
    }
}

internal fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
