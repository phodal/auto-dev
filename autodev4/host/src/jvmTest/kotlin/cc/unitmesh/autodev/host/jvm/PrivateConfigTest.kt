package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.createEditTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class PrivateConfigTest {
    private val context = OperationContext("private-config", AbortSignal())
    private val query = GrepQuery("needle", null, false, true, 1)
    private val fake = "needle=private-test-only"

    private fun inWorkspace(block: suspend (Path) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("autodev-private-config")
        try {
            Files.createDirectory(root.resolve("nested"))
            block(root)
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private suspend fun edit(files: JvmFileOperations, path: String) {
        val tool = createEditTool(files)
        val args = buildJsonObject {
            put("path", path)
            put("oldText", "needle")
            put("newText", "changed")
        }
        val _ = tool.execute(context.callId, tool.prepareArguments(args), context.signal) {}
    }

    @Test
    fun directPathsAreDeniedBeforeReadingOrMutating() = inWorkspace { root ->
        val files = JvmFileOperations(root)
        val search = JvmSearchOperations(root)
        val paths = listOf(
            "./.env", "nested/./.EnV.local", "nested/.env.production.local",
            ".env.example.bak", root.toRealPath().resolve("nested/.ENV.test").toString()
        )
        for (path in paths) {
            val file = Files.writeString(root.resolve(path), fake)
            val error = assertFailsWith<IllegalArgumentException> { files.read(path, context) }
            assertFalse(error.message.orEmpty().contains(fake))
            assertFailsWith<IllegalArgumentException> { edit(files, path) }
            assertFailsWith<IllegalArgumentException> { files.write(path, "changed", fake, context) }
            assertFailsWith<IllegalArgumentException> { files.write(path, "changed", null, context) }
            val denied = assertFailsWith<IllegalArgumentException> { search.list(path, context) }
            assertEquals(error.message, denied.message)
            assertFailsWith<IllegalArgumentException> { search.find(path, "*", 10, context) }
            assertFailsWith<IllegalArgumentException> { search.grep(path, query, 10, context) }
            assertEquals(fake, Files.readString(file))
        }
        assertFailsWith<IllegalArgumentException> { files.write("new/./.env", fake, null, context) }
        assertFalse(Files.exists(root.resolve("new")))
    }

    @Test
    fun templatesAndUnrelatedNamesRemainEditable() = inWorkspace { root ->
        val files = JvmFileOperations(root)
        for (name in listOf(".env.example", ".ENV.Sample", ".env.template", ".environment", "app.env", ".envrc")) {
            val path = "nested/./$name"
            files.write(path, "needle", null, context)
            edit(files, path)
            assertEquals("changed", files.read(path, context))
        }
    }

    @Test
    fun traversalFiltersBeforeIgnoreOverridesGlobsAndResultLimits() = inWorkspace { root ->
        val search = JvmSearchOperations(root)
        Files.writeString(root.resolve(".gitignore"), "!.env*\n")
        for (path in listOf(".env", "nested/.ENV", "nested/.env.local", "nested/.env.sample.local")) {
            Files.writeString(root.resolve(path), fake)
        }
        val template = "nested/.env.example"
        Files.writeString(root.resolve(template), "needle=public")
        assertEquals(listOf(".gitignore", "nested"), search.list(".", context).map { it.name })
        assertEquals(listOf(".env.example"), search.list("./nested/.", context).map { it.name })
        assertEquals(listOf(template), search.find(".", "**/.env*", 10, context))
        assertTrue(search.find("nested", ".env.local", 1, context).isEmpty())
        assertEquals(listOf(".env.example"), search.find(template, "*", 1, context))
        val hit = GrepLine(template, 1, "needle=public")
        assertEquals(listOf(hit), search.grep(".", query, 10, context))
        assertEquals(listOf(hit), search.grep(".", query.copy(glob = ".env*"), 1, context))
        assertEquals(listOf(hit.copy(path = ".env.example")), search.grep(template, query, 1, context))
    }
}
