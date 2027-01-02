package cc.unitmesh.autodev.cli

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.put

class HarnessArgumentsTest {
    @Test
    fun exportRequiresWorkspaceAndOutputAndKeepsDefaultPermissions() {
        val parsed = HarnessExportArguments(
            listOf("harness", "export", "--workspace", "repo", "--output", "out"),
        )
        assertEquals("repo", parsed.workspace.toString())
        assertEquals("out", parsed.output.toString())
        assertTrue(parsed.resources)
        assertFalse(parsed.projectContext)
        assertFalse(parsed.codeMode)
        assertEquals(setOf(cc.unitmesh.autodev.host.Effect.READ), parsed.effects)
        assertFailsWith<IllegalArgumentException> {
            HarnessExportArguments(listOf("harness", "export", "--workspace", "repo"))
        }
        assertFailsWith<IllegalArgumentException> {
            HarnessExportArguments(
                listOf("harness", "export", "--workspace", "repo", "--output", "out", "--project-context", "--no-resources"),
            )
        }
    }

    @Test
    fun ordinaryCliAcceptsHarnessFlagsAndAcpOrCommandModeRejectThem() {
        val cli = Arguments(
            listOf("--harness-dir", "h0", "--harness-snapshot", "snap.json", "--workspace", "repo", "--json", "--", "hello"),
            ByteArrayInputStream(ByteArray(0)),
        )
        assertEquals("h0", cli.harnessDir.toString())
        assertEquals("snap.json", cli.harnessSnapshot.toString())
        assertEquals("hello", cli.prompt)
        assertFailsWith<IllegalArgumentException> {
            Arguments(listOf("acp", "--harness-dir", "h0"), ByteArrayInputStream(ByteArray(0)))
        }
        val plugins = Files.createTempFile("harness-plugins-", ".json")
        try {
            Files.writeString(plugins, """{"plugins":[]}""")
            assertFailsWith<IllegalArgumentException> {
                Arguments(
                    listOf("--plugins", plugins.toString(), "--command", "echo", "--harness-dir", "h0", "--", "x"),
                    ByteArrayInputStream(ByteArray(0)),
                )
            }
        } finally {
            Files.deleteIfExists(plugins)
        }
    }

    @Test
    fun exportRunsWithoutModelConfiguration() = runBlocking {
        val dir = Files.createTempDirectory("cli-harness-").toRealPath()
        try {
            val workspace = Files.createDirectory(dir.resolve("repo"))
            val output = dir.resolve("h0")
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val status = runCli(
                listOf("harness", "export", "--workspace", workspace.toString(), "--output", output.toString()),
                emptyMap(), ByteArrayInputStream(ByteArray(0)), utf8Console(stdout), utf8Console(stderr),
            )
            assertEquals(0, status, stderr.toString(Charsets.UTF_8))
            assertTrue(Files.isRegularFile(output.resolve("manifest.json")))
            assertContains(stdout.toString(Charsets.UTF_8), "已导出执行 Harness")
            assertFalse(Files.readString(output.resolve("manifest.json")).contains(workspace.toString()))
            val again = runCli(
                listOf("harness", "export", "--workspace", workspace.toString(), "--output", output.toString()),
                emptyMap(), ByteArrayInputStream(ByteArray(0)), utf8Console(ByteArrayOutputStream()), utf8Console(stderr),
            )
            assertEquals(2, again)
            val inside = workspace.resolve("inside-h0")
            val escaped = runCli(
                listOf("harness", "export", "--workspace", workspace.toString(), "--output", inside.toString()),
                emptyMap(), ByteArrayInputStream(ByteArray(0)), utf8Console(ByteArrayOutputStream()), utf8Console(stderr),
            )
            assertEquals(2, escaped)
            assertFalse(Files.exists(inside))
            val occupied = dir.resolve("occupied.json")
            Files.writeString(occupied, "keep")
            assertFailsWith<IllegalArgumentException> {
                writeHarnessSnapshot(occupied, kotlinx.serialization.json.buildJsonObject {}, workspace, output)
            }
            assertEquals("keep", Files.readString(occupied))
            assertFailsWith<IllegalArgumentException> {
                writeHarnessSnapshot(workspace.resolve("snap.json"), kotlinx.serialization.json.buildJsonObject {}, workspace, output)
            }
            assertFailsWith<IllegalArgumentException> {
                writeHarnessSnapshot(output.resolve("snap.json"), kotlinx.serialization.json.buildJsonObject {}, workspace, output)
            }
            val fresh = dir.resolve("fresh.json")
            writeHarnessSnapshot(fresh, kotlinx.serialization.json.buildJsonObject { put("mode", "default") }, workspace, output)
            assertTrue(Files.isRegularFile(fresh))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
