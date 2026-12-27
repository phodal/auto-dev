package cc.unitmesh.autodev.ai.projection

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*
import kotlin.test.*

class OverflowTest {
    private fun failure(text: String, provider: String = "local") =
        Message.assistant(Model("model", provider, "chat"), emptyList(), StopReason.ERROR, error = text)

    private fun reply(reason: StopReason, input: Int, read: Int, output: Int) =
        Message.assistant(Model("model", "local", "chat"), emptyList(), reason, buildJsonObject {
            put("input", input)
            put("cacheRead", read)
            put("cacheWrite", 1000)
            put("output", output)
            put("totalTokens", 1000L + input + read + output)
        })

    @Test
    fun distinguishesRequestSizeFromUnrelatedStatusAndCodeFragments() {
        for (text in listOf(
            "413", "413: invalid body", "413 {}", "custom-provider API error (413): bad request",
            """400 {"type":"REQUEST_TOO_LARGE"}""",
            "400: Upstream request failed: decoded body exceeds 1024 bytes",
        )) {
            assertTrue(isContextOverflow(failure(text)), text)
            assertTrue(isContextOverflow(failure(text), 1_000_000), text)
        }
        for (text in listOf(
            "4130", "HTTP error (4130): failed", "400: mentioned API error (413): retry",
            "400: invalid value 413", "plugin_request_too_large", "request_too_large_flag",
            "xrequest_too_large", "request_too_large2", "500 model crashed",
        )) assertFalse(isContextOverflow(failure(text)), text)
        val bodyless = "400 status code (no body)"
        assertTrue(isContextOverflow(failure(bodyless, "cerebras")))
        assertFalse(isContextOverflow(failure(bodyless)))
        for (reason in listOf(StopReason.ABORTED, StopReason.STOP)) {
            val message = Message.assistant(Model("model", "local", "chat"), emptyList(), reason, error = "413")
            assertFalse(isContextOverflow(message))
        }
    }

    @Test
    fun distinguishesProviderContextLimitsFromThrottling() {
        for (text in listOf(
            "prompt is too long: 200 tokens", "Prompt too long", "Prompt exceeds max length",
            "input (520 tokens) is longer than the model's context length (500 tokens)",
            "Input length (510) exceeds model's maximum context length (500).",
            "Requested token count exceeds the model's maximum context length of 1,024 tokens",
            "Context Window exceeded for given call", "Input length 513 exceeds the maximum allowed input length of 512 tokens.",
            "Prompt has 2,345 tokens, but the configured context size is 2,048 tokens",
            "context_length_exceeded", "Too many tokens",
        )) assertTrue(isContextOverflow(failure(text)), text)
        for (prefix in listOf("Throttling error:", "Service unavailable:", "Rate limit exceeded:", "Too many requests:")) {
            assertFalse(isContextOverflow(failure("$prefix Too many tokens")), prefix)
        }
    }

    @Test
    fun silentOverflowCountsOnlyInputAndCacheReads() {
        val full = reply(StopReason.STOP, 10, 90, 12)
        assertFalse(isContextOverflow(full))
        assertFalse(isContextOverflow(full, 100))
        assertTrue(isContextOverflow(full, 99))
        assertTrue(isContextOverflow(reply(StopReason.STOP, Int.MAX_VALUE, 1, 0), Int.MAX_VALUE))
        assertFalse(isContextOverflow(reply(StopReason.TOOL_USE, 101, 0, 0), 100))
    }

    @Test
    fun lengthPressureAndEarlyTruncationAreSeparateSignals() {
        val filled = reply(StopReason.LENGTH, 9, 90, 0)
        assertTrue(isContextOverflow(filled, 100))
        assertFalse(isContextOverflow(filled, 101))
        assertFalse(isContextOverflow(filled))
        assertTrue(isRecoverableLength(filled, 1))
        assertFalse(isRecoverableLength(filled, 0))
        val partial = reply(StopReason.LENGTH, 10, 90, 16)
        assertFalse(isContextOverflow(partial, 100))
        assertTrue(isRecoverableLength(partial, 32))
        assertFalse(isRecoverableLength(partial, 16))
        assertFalse(isRecoverableLength(reply(StopReason.STOP, 10, 90, 0), 32))
    }
}
