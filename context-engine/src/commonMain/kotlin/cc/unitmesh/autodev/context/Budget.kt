package cc.unitmesh.autodev.context

internal const val MIN_BUDGET_BYTES = 1024
internal const val MAX_BUDGET_BYTES = 65536
internal const val MIN_BUDGET_TOKENS = 512
internal const val MAX_BUDGET_TOKENS = 32768
internal const val DEFAULT_BUDGET_BYTES = 8192

data class BudgetLimits(val bytes: Int, val tokens: Int?) {
    companion object {
        fun resolve(budgetBytes: Int?, budgetTokens: Int?): BudgetLimits {
            if (budgetBytes == null && budgetTokens == null) {
                return BudgetLimits(DEFAULT_BUDGET_BYTES, null)
            }
            val bytes = budgetBytes ?: MAX_BUDGET_BYTES
            if (bytes !in MIN_BUDGET_BYTES..MAX_BUDGET_BYTES) {
                throw ContextEngineException("budget 须在 $MIN_BUDGET_BYTES..$MAX_BUDGET_BYTES 字节")
            }
            if (budgetTokens != null && budgetTokens !in MIN_BUDGET_TOKENS..MAX_BUDGET_TOKENS) {
                throw ContextEngineException("budget_tokens 须在 $MIN_BUDGET_TOKENS..$MAX_BUDGET_TOKENS")
            }
            return BudgetLimits(bytes, budgetTokens)
        }
    }

    fun fits(wire: String): Boolean {
        if (utf8Bytes(wire) > bytes) return false
        val tokens = tokens ?: return true
        return tokenCount(wire) <= tokens
    }
}
