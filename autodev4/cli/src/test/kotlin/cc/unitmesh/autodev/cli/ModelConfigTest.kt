package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.string
import java.nio.file.Files
import kotlin.io.path.*
import kotlin.test.*

class ModelConfigTest {
    private val deepSeek = mapOf(
        "AUTODEV3_MODEL" to "deepseek-flash",
        "AUTODEV3_BASE_URL" to "https://api.deepseek.com",
        "DEEPSEEK_API_KEY" to "fixture-deepseek-token"
    )

    @Test fun deepSeekKeyIsScopedToTheOfficialChatEndpoint() {
        val configured = modelConfig(deepSeek)
        assertEquals("deepseek", configured.model.provider)
        assertEquals("openai-completions", configured.model.api)
        assertEquals("deepseek-flash", configured.model.id)
        assertEquals("fixture-deepseek-token", configured.options.string("apiKey"))
        assertFalse("fixture-deepseek-token" in configured.model.fields.toString())
        assertFalse("fixture-deepseek-token" in configured.toString())
        for (url in listOf("http://127.0.0.1:18181/v1", "https://api.deepseek.com.invalid",
            "https://api.deepseek.com:8443", "https://api.deepseek.com/proxy")) {
            val other = modelConfig(deepSeek + ("AUTODEV3_BASE_URL" to url))
            assertNull(other.options.string("apiKey"))
        }
        assertNull(modelConfig(deepSeek + ("AUTODEV3_API" to "openai-responses")).options.string("apiKey"))
        assertFailsWith<IllegalArgumentException> { modelConfig(deepSeek - "DEEPSEEK_API_KEY") }
        assertNull(configured.model.fields.string("contextWindow"))
        assertNull(configured.limits.contextWindow)
    }

    @Test fun declaredContextWindowIsIsolatedAndNeverGuessed() {
        val configured = modelConfig(deepSeek + ("AUTODEV3_CONTEXT_WINDOW" to "128000"))
        assertEquals("128000", configured.model.fields.string("contextWindow"))
        assertEquals(128000, configured.limits.contextWindow)
        assertFalse("fixture-deepseek-token" in configured.model.fields.toString())
        val file = Files.createTempFile("autodev-window", ".env")
        try {
            file.writeText(
                "AUTODEV3_MODEL=local\nAUTODEV3_BASE_URL=http://localhost:1234/v1\n" +
                    "AUTODEV3_CONTEXT_WINDOW=4096\nAUTODEV3_RESERVE_TOKENS=16\nAUTODEV3_KEEP_RECENT_TOKENS=8\n"
            )
            val isolated = modelConfig(deepSeek + ("AUTODEV3_CONTEXT_WINDOW" to "999999"), file)
            assertEquals(4096, isolated.limits.contextWindow)
            assertEquals(16, isolated.limits.reserveTokens)
            assertEquals(8, isolated.limits.keepRecentTokens)
            assertEquals("4096", isolated.model.fields.string("contextWindow"))
            file.writeText("AUTODEV3_MODEL=local\nAUTODEV3_BASE_URL=http://localhost:1234/v1\nAUTODEV3_CONTEXT_WINDOW=0\n")
            val failure = assertFailsWith<IllegalArgumentException> { modelConfig(emptyMap(), file) }
            assertEquals(label("invalidCompaction"), failure.message)
        } finally {
            file.deleteIfExists()
        }
    }

    @Test fun explicitConfigIsIsolatedAndParsingDoesNotExecuteShellOrEchoValues() {
        val file = Files.createTempFile("autodev-config", ".env")
        try {
            file.writeText("\uFEFF# model\r\nexport AUTODEV3_MODEL='local'\r\n" +
                "AUTODEV3_BASE_URL=\"http://localhost:1234/v1\"\r\nOTHER=ignored\r\n")
            val config = modelConfig(deepSeek + ("AUTODEV3_API_KEY" to "ambient-secret"), file)
            assertEquals("local", config.model.id)
            assertTrue(config.options.isEmpty())
            file.appendText("AUTODEV3_API_KEY='raw=$(echo literal)'\n")
            assertEquals("raw=$(echo literal)", modelConfig(emptyMap(), file).options.string("apiKey"))
            for (raw in listOf(
                "AUTODEV3_API_KEY=a\nAUTODEV3_API_KEY=secret", "AUTODEV3_API_KEY=\"secret", "secret",
                "secret".repeat(12000)
            )) {
                file.writeText(raw)
                val failure = assertFailsWith<IllegalArgumentException> { modelConfig(emptyMap(), file) }
                assertEquals(label("invalidConfig"), failure.message)
            }
        } finally {
            file.deleteIfExists()
        }
    }
}
