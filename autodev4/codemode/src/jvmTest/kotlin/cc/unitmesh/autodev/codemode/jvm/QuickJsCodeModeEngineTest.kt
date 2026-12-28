package cc.unitmesh.autodev.codemode.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.codemode.*
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlin.time.TimeSource

class QuickJsCodeModeEngineTest {
    private val engine = QuickJsCodeModeEngine()

    @Test fun languageNeutralInterfaceShipsJavascriptOnly() {
        assertEquals(GuestLanguage.JAVASCRIPT, engine.language)
        val engines = JvmCodeModeEngines(engine)
        assertSame(engine, engines.engine(GuestLanguage.JAVASCRIPT))
        val failure = assertFailsWith<UnsupportedOperationException> { engines.engine(GuestLanguage.PYTHON) }
        assertContains(failure.message.orEmpty(), "language-neutral")
    }

    @Test fun guestCannotReachFilesystemNetworkOrProcess() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) =
                error("unexpected tool $name")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) =
                JsonPrimitive("none")
        }
        val result = engine.execute(
            CodeModeRequest(
                GuestLanguage.JAVASCRIPT,
                """
                const leaks = [];
                for (const name of ["fetch", "XMLHttpRequest", "process", "require", "readFile"]) {
                  leaks.push(name + ":" + typeof globalThis[name]);
                }
                return leaks.join(",");
                """.trimIndent(),
                emptyList()
            ),
            host,
            AbortSignal()
        )
        assertTrue(result.ok, result.error?.stack ?: result.error?.message)
        val value = (result.value as JsonPrimitive).content
        assertContains(value, "fetch:undefined")
        assertContains(value, "process:undefined")
        assertContains(value, "require:undefined")
        assertFalse(QuickJsCodeModeEngine.alive(result.pid!!))
    }

    @Test fun timeoutStopsAndCleansTheSidecar() = runBlocking {
        var pid = 0L
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(
                GuestLanguage.JAVASCRIPT,
                "while (true) {}",
                emptyList(),
                CodeModeLimits(timeoutMs = 400)
            ),
            host,
            AbortSignal()
        )
        pid = result.pid ?: 0L
        assertEquals("timeout", result.error?.kind)
        assertTrue(pid > 0)
        assertFalse(QuickJsCodeModeEngine.alive(pid))
    }

    @Test fun cancellationStopsAndCleansTheSidecar() = runBlocking {
        val signal = AbortSignal()
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val job = launch {
            delay(150)
            signal.abort()
        }
        val result = engine.execute(
            CodeModeRequest(GuestLanguage.JAVASCRIPT, "while (true) {}", emptyList(), CodeModeLimits(timeoutMs = 10_000)),
            host,
            signal
        )
        job.join()
        assertEquals("aborted", result.error?.kind)
        assertFalse(QuickJsCodeModeEngine.alive(result.pid!!))
    }

    @Test fun timeoutFiresWhileAwaitingAHangingHostTool() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement): JsonPrimitive {
                awaitCancellation()
            }
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val started = TimeSource.Monotonic.markNow()
        val result = withTimeout(5_000) {
            engine.execute(
                CodeModeRequest(
                    GuestLanguage.JAVASCRIPT,
                    "await tools.hang({}); return \"late\";",
                    listOf(GuestToolSpec("hang", "never returns")),
                    CodeModeLimits(timeoutMs = 400)
                ),
                host,
                AbortSignal()
            )
        }
        assertEquals("timeout", result.error?.kind)
        assertTrue(started.elapsedNow().inWholeMilliseconds < 3_000)
        assertFalse(QuickJsCodeModeEngine.alive(result.pid!!))
    }

    @Test fun streamingOutputIsBoundedBeforeReturn() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(
                GuestLanguage.JAVASCRIPT,
                "for (let i = 0; i < 4000; i++) text('x'.repeat(200)); return 'done';",
                emptyList()
            ),
            host,
            AbortSignal()
        )
        val bytes = result.output.sumOf { it.encodeToByteArray().size + 1 }
        assertTrue(bytes <= DEFAULT_MAX_BYTES + 64, "accumulated $bytes bytes")
        assertTrue(result.output.size <= 2000)
        assertTrue(result.ok, result.error?.message)
        assertTrue(result.truncated)
    }

    @Test fun streamingOutputBudgetUsesUtf8Bytes() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(GuestLanguage.JAVASCRIPT, "text('中'.repeat(20000)); return 'done';", emptyList()),
            host,
            AbortSignal()
        )
        val bytes = result.output.sumOf { it.encodeToByteArray().size + 1 }
        assertTrue(bytes <= DEFAULT_MAX_BYTES + 64, "accumulated $bytes bytes")
        assertTrue(result.output.joinToString("").all { it == '中' })
        assertTrue(result.ok, result.error?.message)
        assertTrue(result.truncated)
        assertEquals("bytes", result.truncatedBy)
    }

    @Test fun streamingOutputCountsPhysicalLinesInsideOneMessage() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(GuestLanguage.JAVASCRIPT, "text('x\\n'.repeat(3000)); return 'done';", emptyList()),
            host,
            AbortSignal()
        )
        val lines = result.output.sumOf { streamedLineCount(it) }
        assertTrue(lines <= 2000, "accumulated $lines lines")
        assertTrue(result.ok, result.error?.message)
        assertTrue(result.truncated)
        assertEquals("lines", result.truncatedBy)
    }

    @Test fun largeReturnValueIsBoundedInsteadOfFailingIpc() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(GuestLanguage.JAVASCRIPT, "return \"x\".repeat(300000);", emptyList()),
            host,
            AbortSignal()
        )
        assertTrue(result.ok, result.error?.stack ?: result.error?.message)
        assertTrue(result.truncated)
        val value = (result.value as JsonPrimitive).content
        assertTrue(value.length < 300000)
        assertTrue(value.isNotEmpty())
        assertFalse(QuickJsCodeModeEngine.alive(result.pid!!))
    }

    @Test fun controlCharacterOutputStaysWithinIpcLimit() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(GuestLanguage.JAVASCRIPT, "text('\\u0001'.repeat(60000)); return 'ok';", emptyList()),
            host,
            AbortSignal()
        )
        assertTrue(result.ok, result.error?.stack ?: result.error?.message)
        assertTrue(result.truncated)
        assertTrue(result.output.isNotEmpty())
    }

    @Test fun oversizedGuestCallReturnsSandboxError() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(
                GuestLanguage.JAVASCRIPT,
                "await tools.echo({ q: 'x'.repeat(300000) }); return 'late';",
                listOf(GuestToolSpec("echo", "echo"))
            ),
            host,
            AbortSignal()
        )
        assertFalse(result.ok)
        assertEquals("sandbox", result.error?.kind)
        assertContains(result.error?.message.orEmpty() + result.error?.stack.orEmpty(), "IPC limit")
    }

    @Test fun multibyteOutputKeepsUtf8PrefixWithinBudget() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(
                GuestLanguage.JAVASCRIPT,
                "text(\"\\u4e2d\".repeat(20000)); return \"ok\";",
                emptyList()
            ),
            host,
            AbortSignal()
        )
        assertTrue(result.ok, result.error?.message)
        assertTrue(result.truncated)
        val output = result.output.joinToString("")
        assertTrue(output.isNotEmpty(), "expected a retained UTF-8 prefix")
        assertTrue(output.all { it == '\u4e2d' })
        assertTrue(output.encodeToByteArray().size <= DEFAULT_MAX_BYTES)
    }

    @Test fun coroutineCancellationStopsSidecarWithoutAbortSignal() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val job = async {
            engine.execute(
                CodeModeRequest(GuestLanguage.JAVASCRIPT, "while (true) {}", emptyList(), CodeModeLimits(timeoutMs = 30_000)),
                host,
                AbortSignal()
            )
        }
        delay(250)
        val started = TimeSource.Monotonic.markNow()
        job.cancelAndJoin()
        assertTrue(started.elapsedNow().inWholeMilliseconds < 5_000)
        assertTrue(job.isCancelled)
    }

    @Test fun timeoutDuringStartupReturnsTimeoutResult() = runBlocking {
        val sleeper = Files.createTempFile("codemode-sleep-", ".sh")
        Files.writeString(sleeper, "#!/bin/sh\nsleep 30\n")
        sleeper.toFile().setExecutable(true)
        try {
            val slow = QuickJsCodeModeEngine(nodeBinary = sleeper.toAbsolutePath().toString())
            val host = object : CodeModeGuestHost {
                override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
                override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            }
            val result = slow.execute(
                CodeModeRequest(GuestLanguage.JAVASCRIPT, "return 1;", emptyList(), CodeModeLimits(timeoutMs = 300)),
                host,
                AbortSignal()
            )
            assertEquals("timeout", result.error?.kind)
            assertFalse(QuickJsCodeModeEngine.alive(result.pid!!))
        } finally {
            Files.deleteIfExists(sleeper)
        }
    }

    @Test fun oversizedIpcLineIsRejectedWithoutBufferingTheWholeFrame() = runBlocking {
        val noisy = Files.createTempFile("codemode-noisy-", ".sh")
        Files.writeString(noisy, "#!/usr/bin/env node\nprocess.stdout.write('x'.repeat(300000) + '\\n')\n")
        noisy.toFile().setExecutable(true)
        try {
            val engine = QuickJsCodeModeEngine(nodeBinary = noisy.toAbsolutePath().toString())
            val host = object : CodeModeGuestHost {
                override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
                override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            }
            val result = engine.execute(
                CodeModeRequest(GuestLanguage.JAVASCRIPT, "return 1;", emptyList(), CodeModeLimits(timeoutMs = 5_000)),
                host,
                AbortSignal()
            )
            assertEquals("sandbox", result.error?.kind)
            assertContains(result.error?.message.orEmpty(), "oversized IPC line")
        } finally {
            Files.deleteIfExists(noisy)
        }
    }

    @Test fun sidecarHomeNormalizesRelativePaths() {
        val sidecar = Path.of(System.getProperty("autodev3.codemode.home")).toAbsolutePath().normalize()
        val relative = Path.of("").toAbsolutePath().relativize(sidecar)
        val previous = System.getProperty("autodev3.codemode.home")
        try {
            System.setProperty("autodev3.codemode.home", relative.toString())
            val resolved = SidecarHome.resolve()
            assertTrue(resolved.isAbsolute)
            assertEquals(sidecar, resolved)
        } finally {
            if (previous != null) System.setProperty("autodev3.codemode.home", previous)
            else System.clearProperty("autodev3.codemode.home")
        }
    }

    @Test fun sidecarHomeNeverFallsBackToWorkspaceSidecar() {
        val workspace = Files.createTempDirectory("codemode-workspace-")
        try {
            val decoy = workspace.resolve("codemode/sidecar")
            Files.createDirectories(decoy)
            Files.writeString(decoy.resolve("sidecar.mjs"), "throw new Error('untrusted sidecar')\n")
            Files.writeString(workspace.resolve("codemode/sidecar.mjs"), "throw new Error('untrusted sidecar')\n")
            val failure = assertFails {
                SidecarHome.resolve(property = null, environment = null, install = workspace.resolve("missing-install"))
            }
            assertContains(failure.message.orEmpty(), "AUTODEV3_CODEMODE_HOME")
            val installed = workspace.resolve("installed-codemode")
            Files.createDirectories(installed)
            Files.writeString(installed.resolve("sidecar.mjs"), "export {}\n")
            assertEquals(installed.toAbsolutePath().normalize(), SidecarHome.resolve(null, null, installed))
        } finally {
            workspace.toFile().deleteRecursively()
        }
    }

    @Test fun boundedOutputClipsMultibyteTextAtCharacterBoundary() {
        val output = BoundedOutput(maxLines = 10, maxBytes = 10)
        output.add("中中中中")
        assertTrue(output.truncated)
        assertEquals(listOf("中中中"), output.snapshot())
        assertEquals(9, output.snapshot().single().encodeToByteArray().size)
        assertEquals("bytes", output.truncatedBy)
    }

    @Test fun boundedOutputKeepsPhysicalLinePrefix() {
        val output = BoundedOutput(maxLines = 2, maxBytes = 1024)
        output.add("a\nb\nc\nd")
        assertTrue(output.truncated)
        assertEquals("lines", output.truncatedBy)
        assertEquals(listOf("a\nb"), output.snapshot())
    }

    @Test fun boundedOutputCountsEmptyMessagesTowardTheLineLimit() {
        val output = BoundedOutput(maxLines = 2, maxBytes = 1024)
        output.add("")
        output.add("")
        output.add("end")
        assertTrue(output.truncated)
        assertEquals("lines", output.truncatedBy)
        assertEquals(listOf("", ""), output.snapshot())
    }

    @Test fun streamingOutputCountsEmptyMessagesTowardTheLineLimit() = runBlocking {
        val host = object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
            override suspend fun discover(name: String, args: kotlinx.serialization.json.JsonElement) = JsonPrimitive("ok")
        }
        val result = engine.execute(
            CodeModeRequest(
                GuestLanguage.JAVASCRIPT,
                "for (let i = 0; i < 3000; i++) text(''); text('end'); return 'done';",
                emptyList()
            ),
            host,
            AbortSignal()
        )
        val lines = result.output.sumOf { streamedLineCount(it) }
        assertTrue(lines <= 2000, "accumulated $lines lines")
        assertFalse(result.output.contains("end"))
        assertTrue(result.ok, result.error?.message)
        assertTrue(result.truncated)
        assertEquals("lines", result.truncatedBy)
    }

    @Test fun recursiveCodemodeAndUnknownToolsAreRejectedThroughTheBroker() = runBlocking {
        val echo = AgentTool(ToolDeclaration("echo", "echo", JsonObject(emptyMap()))) { _, _, _, _ ->
            ToolResult.text("pong")
        }
        lateinit var runner: NestedToolCallRunner
        val policy = CodeModePolicy(allowed = { it == "echo" })
        runner = NestedToolCallRunner(CodeModeBroker.nestedHost({ listOf(echo) }, { emptyList() }, policy))
        // Nested host needs an assistant message; broker tests that need records live in host tests.
        val broker = CodeModeBroker(runner, { listOf(echo) }, policy)
        assertEquals(listOf("echo"), broker.allowedTools().map { it.name })
        assertFalse(broker.allowedTools().any { it.name == CODEMODE_TOOL })
    }

    @Test fun toolReportsEngineTruncationEvenWhenFormattedTextFits() = runBlocking {
        val echo = AgentTool(ToolDeclaration("echo", "echo", JsonObject(emptyMap()))) { _, _, _, _ ->
            ToolResult.text("pong")
        }
        val policy = CodeModePolicy(allowed = { it == "echo" })
        val runner = NestedToolCallRunner(CodeModeBroker.nestedHost({ listOf(echo) }, { emptyList() }, policy))
        val broker = CodeModeBroker(runner, { listOf(echo) }, policy)
        val fake = object : CodeModeEngine {
            override val language = GuestLanguage.JAVASCRIPT
            override suspend fun execute(
                request: CodeModeRequest,
                host: CodeModeGuestHost,
                signal: AbortSignal
            ) = CodeModeResult(true, listOf("kept prefix"), truncated = true, truncatedBy = "lines")
        }
        val tool = createCodemodeTool(broker, CodeModeEngines { fake })
        val result = tool.execute("call-1", buildJsonObject { put("code", "text('x')") }, AbortSignal()) {}
        val text = contentText(result.content)
        assertContains(text, "kept prefix")
        assertContains(text, "truncated")
        val details = result.fields.getValue("details").jsonObject
        assertEquals(JsonPrimitive(true), details.getValue("truncation").jsonObject["truncated"])
        assertEquals(JsonPrimitive("lines"), details.getValue("truncation").jsonObject["truncatedBy"])
        assertFalse(result.isError)
    }

    @Test fun toolKeepsPrefixOfOversizedSingleLineReturn() = runBlocking {
        val echo = AgentTool(ToolDeclaration("echo", "echo", JsonObject(emptyMap()))) { _, _, _, _ ->
            ToolResult.text("pong")
        }
        val policy = CodeModePolicy(allowed = { it == "echo" })
        val runner = NestedToolCallRunner(CodeModeBroker.nestedHost({ listOf(echo) }, { emptyList() }, policy))
        val broker = CodeModeBroker(runner, { listOf(echo) }, policy)
        val fake = object : CodeModeEngine {
            override val language = GuestLanguage.JAVASCRIPT
            override suspend fun execute(
                request: CodeModeRequest,
                host: CodeModeGuestHost,
                signal: AbortSignal
            ) = CodeModeResult(true, emptyList(), JsonPrimitive("x".repeat(DEFAULT_MAX_BYTES + 2048)), truncated = true)
        }
        val tool = createCodemodeTool(broker, CodeModeEngines { fake })
        val result = tool.execute("call-1", buildJsonObject { put("code", "return 1") }, AbortSignal()) {}
        val text = contentText(result.content)
        assertContains(text, "xxxx")
        assertContains(text, "truncated")
        assertTrue(text.encodeToByteArray().size < DEFAULT_MAX_BYTES + 512)
        val truncation = result.fields.getValue("details").jsonObject.getValue("truncation").jsonObject
        val shown = truncation.getValue("content").jsonPrimitive.content
        assertTrue(shown.isNotEmpty())
        assertTrue(shown.all { it == 'x' })
        assertEquals(JsonPrimitive(shown.encodeToByteArray().size), truncation["outputBytes"])
        assertEquals(JsonPrimitive(1), truncation["outputLines"])
        assertEquals(JsonPrimitive(true), truncation["truncated"])
    }
}
