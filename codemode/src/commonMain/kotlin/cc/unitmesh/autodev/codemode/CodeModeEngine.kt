package cc.unitmesh.autodev.codemode

import cc.unitmesh.autodev.ai.AbortSignal
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Guest languages the Code Mode engine abstraction can host.
 *
 * Phase 1 implements [JAVASCRIPT] only. [PYTHON] is reserved so a later sidecar
 * (for example Monty) can plug in without changing [CodeModeBroker].
 */
enum class GuestLanguage { JAVASCRIPT, PYTHON }

data class GuestToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject = JsonObject(emptyMap())
)

data class CodeModeLimits(
    val timeoutMs: Long = 30_000,
    val memoryLimitBytes: Int = 32 * 1024 * 1024
)

data class CodeModeRequest(
    val language: GuestLanguage,
    val source: String,
    val tools: List<GuestToolSpec>,
    val limits: CodeModeLimits = CodeModeLimits()
)

data class CodeModeError(
    val kind: String,
    val message: String,
    val stack: String? = null
)

data class CodeModeResult(
    val ok: Boolean,
    val output: List<String>,
    val value: JsonElement? = null,
    val error: CodeModeError? = null,
    val pid: Long? = null,
    val truncated: Boolean = false,
    val truncatedBy: String? = null
)

/**
 * Host callback surface exposed to a guest engine.
 *
 * Engines must not receive filesystem, network, or process handles. Tool calls
 * and discovery requests leave the guest only through this interface.
 */
interface CodeModeGuestHost {
    suspend fun callTool(name: String, args: JsonElement): JsonElement
    suspend fun discover(name: String, args: JsonElement): JsonElement
}

/**
 * Language-neutral Code Mode engine.
 *
 * Implementations execute one guest script and relay capability requests to
 * [CodeModeGuestHost]. They must enforce timeout and cancellation and release
 * any sidecar process before returning.
 */
interface CodeModeEngine {
    val language: GuestLanguage
    suspend fun execute(request: CodeModeRequest, host: CodeModeGuestHost, signal: AbortSignal): CodeModeResult
    fun close() {}
}

/** Selects an engine for a guest language. Phase 1 registers JavaScript only. */
fun interface CodeModeEngines {
    fun engine(language: GuestLanguage): CodeModeEngine
}
