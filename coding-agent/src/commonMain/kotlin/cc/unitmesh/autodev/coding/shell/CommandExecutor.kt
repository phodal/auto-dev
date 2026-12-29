package cc.unitmesh.autodev.coding.shell

import cc.unitmesh.autodev.ai.AbortSignal

/** Explicit host capability. Arguments are passed directly to an executable without a shell. */
fun interface CommandExecutor {
    suspend fun execute(command: String, args: List<String>, cwd: String, options: ExecOptions): ExecResult
}

data class ExecOptions(
    val timeout: Long? = null,
    val maxBuffer: Int = 256 * 1024 * 1024,
    val signal: AbortSignal = AbortSignal(),
) {
    init {
        require(maxBuffer >= 0) { "maxBuffer must be nonnegative" }
    }
}

data class ExecResult(
    val stdout: String,
    val stderr: String,
    val code: Int,
    val killed: Boolean,
    val truncated: Boolean,
)

/**
 * One byte budget for interleaved stdout and stderr. The host serializes calls with its pipe handlers.
 * An exact fit is not truncation until a further nonempty chunk arrives.
 */
class ExecBudget(maxBuffer: Int) {
    init {
        require(maxBuffer >= 0) { "maxBuffer must be nonnegative" }
    }
    private var remaining = maxBuffer
    var truncated: Boolean = false
        private set

    fun take(count: Int): Int {
        require(count >= 0)
        val accepted = minOf(count, remaining)
        remaining -= accepted
        if (accepted != count) truncated = true
        return accepted
    }
}
