package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations

/** Execution location selected by [ExecutionBinding.target]. Offline targets fail instead of switching. */
interface ExecutionEnv {
    val target: String
    val files: FileOperations
    val search: SearchOperations
    val process: ProcessOperations?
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
