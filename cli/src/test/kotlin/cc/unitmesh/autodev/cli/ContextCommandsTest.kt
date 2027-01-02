package cc.unitmesh.autodev.cli

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ContextCommandsTest {
    @Test
    fun taskContextAndMemoryReviewStayOffline() = runBlocking {
        val workspace = Files.createTempDirectory("cli-context")
        val state = Files.createTempDirectory("cli-context-state")
        workspace.resolve("pay.rs").writeText("pub fn retry_payment() -> u8 { 2 }\n")
        workspace.resolve("charge.rs").writeText("pub fn charge() -> u8 { retry_payment() }\n")
        git(workspace, "init", "-q")
        git(workspace, "add", ".")
        git(workspace, "commit", "-qm", "init")

        val storeOut = ByteArrayOutputStream()
        assertEquals(
            0,
            runCli(
                listOf(
                    "memory", "store", "When changing retry_payment, run payment tests.",
                    "--workspace", workspace.toString(), "--state-dir", state.toString(),
                ),
                emptyMap(), ByteArrayInputStream(ByteArray(0)),
                PrintStream(storeOut, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            ),
        )
        val id = storeOut.toString(Charsets.UTF_8).trim().substringBefore('\t')

        val before = ByteArrayOutputStream()
        runCli(
            listOf("memory", "recall", "retry_payment", "--workspace", workspace.toString(), "--state-dir", state.toString()),
            emptyMap(), ByteArrayInputStream(ByteArray(0)),
            PrintStream(before, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
        )
        assertTrue(before.toString(Charsets.UTF_8).contains("\"selected\":[]") || before.toString(Charsets.UTF_8).contains("\"selected\": []"))

        runCli(
            listOf("memory", "review", id, "approve", "--workspace", workspace.toString(), "--state-dir", state.toString()),
            emptyMap(), ByteArrayInputStream(ByteArray(0)),
            PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
        )

        val after = ByteArrayOutputStream()
        runCli(
            listOf("memory", "recall", "retry_payment", "--workspace", workspace.toString(), "--state-dir", state.toString()),
            emptyMap(), ByteArrayInputStream(ByteArray(0)),
            PrintStream(after, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
        )
        val recalled = Json.parseToJsonElement(after.toString(Charsets.UTF_8)).jsonObject
        assertTrue(recalled.getValue("selected").jsonArray.any { it.jsonPrimitive.content == id })
        assertTrue(recalled.getValue("text").jsonPrimitive.content.contains("retry_payment"))

        val packed = ByteArrayOutputStream()
        assertEquals(
            0,
            runCli(
                listOf(
                    "task-context", "retry_payment", "--workspace", workspace.toString(),
                    "--state-dir", state.toString(), "--budget", "4096",
                ),
                emptyMap(), ByteArrayInputStream(ByteArray(0)),
                PrintStream(packed, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            ),
        )
        val json = Json.parseToJsonElement(packed.toString(Charsets.UTF_8)).jsonObject
        assertEquals("what", json.getValue("intent").jsonPrimitive.content)
        assertTrue(json.getValue("evidence").jsonArray.isNotEmpty())
        assertTrue(json.getValue("used_bytes").jsonPrimitive.content.toInt() <= 4096)
    }

    private fun git(root: java.nio.file.Path, vararg args: String) {
        val command = mutableListOf(
            "git", "-C", root.toString(),
            "-c", "user.name=Test",
            "-c", "user.email=test@example.invalid",
            "-c", "commit.gpgSign=false",
        )
        command += args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
    }

    @Test
    fun memoraFlagsForwardToTheConfiguredBinary() = runBlocking {
        val binary = System.getenv("MEMORA_BIN") ?: return@runBlocking
        val workspace = Files.createTempDirectory("cli-memora")
        val db = workspace.resolve("bench.db")
        val home = workspace.resolve("home")
        Files.createDirectories(home)
        val direct = ByteArrayOutputStream()
        val forwarded = ByteArrayOutputStream()
        val args = listOf("--db", db.toString(), "--home", home.toString(), "--project", workspace.toString(), "status")
        val process = ProcessBuilder(listOf(binary) + args).start()
        process.inputStream.copyTo(direct)
        assertEquals(0, process.waitFor())
        assertEquals(
            0,
            runCli(
                args,
                mapOf("MEMORA_BIN" to binary),
                ByteArrayInputStream(ByteArray(0)),
                PrintStream(forwarded, true, Charsets.UTF_8),
                PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            ),
        )
        assertEquals(direct.toString(Charsets.UTF_8), forwarded.toString(Charsets.UTF_8))
    }
}
