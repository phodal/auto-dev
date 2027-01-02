package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations

/** Declared recovery and isolation guarantees. Missing guarantees must be rejected, never silently downgraded. */
data class EnvironmentCapabilities(
    val historyRecovery: Boolean = true,
    val logicalRecovery: Boolean = true,
    val liveRecovery: String = "semantic_continuation",
    val sideEffectSafeRecovery: Boolean = true,
    val credentialEgress: Boolean = false,
    val networkIsolation: Boolean = false,
) {
    init {
        require(liveRecovery in setOf("native_session", "semantic_continuation", "none")) {
            "Unsupported live recovery mode $liveRecovery"
        }
    }

    fun satisfies(required: EnvironmentCapabilities): Boolean =
        (!required.historyRecovery || historyRecovery) &&
            (!required.logicalRecovery || logicalRecovery) &&
            liveRank(liveRecovery) >= liveRank(required.liveRecovery) &&
            (!required.sideEffectSafeRecovery || sideEffectSafeRecovery) &&
            (!required.credentialEgress || credentialEgress) &&
            (!required.networkIsolation || networkIsolation)

    companion object {
        fun liveRank(mode: String) = when (mode) {
            "native_session" -> 2
            "semantic_continuation" -> 1
            else -> 0
        }

        val local = EnvironmentCapabilities()
        val remote = EnvironmentCapabilities(liveRecovery = "none")
    }
}

/** Execution location selected by [ExecutionBinding.target]. Offline targets fail instead of switching. */
interface ExecutionEnv {
    val target: String
    val files: FileOperations
    val search: SearchOperations
    val process: ProcessOperations?
    val capabilities: EnvironmentCapabilities get() = EnvironmentCapabilities.local
}

fun interface ExecutionEnvFactory {
    suspend fun create(binding: ExecutionBinding): ExecutionEnv
}

class MappedExecutionEnvFactory(
    private val factories: Map<String, ExecutionEnvFactory>,
) : ExecutionEnvFactory {
    override suspend fun create(binding: ExecutionBinding): ExecutionEnv {
        val factory = factories[binding.target]
            ?: throw IllegalStateException("Execution target ${binding.target} is offline or unavailable")
        return factory.create(binding)
    }
}
