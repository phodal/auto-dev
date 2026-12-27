package cc.unitmesh.autodev.host

/** Execution location selected by [ExecutionBinding.target]. Offline targets fail instead of switching. */
interface ExecutionEnv {
    val target: String
}

fun interface ExecutionEnvFactory {
    suspend fun create(binding: ExecutionBinding): ExecutionEnv
}

class LocalJvmExecutionEnv(
    override val target: String = "local-jvm",
) : ExecutionEnv

object LocalJvmExecutionEnvFactory : ExecutionEnvFactory {
    override suspend fun create(binding: ExecutionBinding): ExecutionEnv {
        require(binding.target == "local-jvm" || binding.target == "local") {
            "Execution target ${binding.target} is offline or unavailable"
        }
        return LocalJvmExecutionEnv(binding.target)
    }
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
