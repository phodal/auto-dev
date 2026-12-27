package cc.unitmesh.autodev.codemode.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.codemode.*
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
}
