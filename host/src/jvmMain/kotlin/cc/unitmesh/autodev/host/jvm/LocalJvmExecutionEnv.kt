package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.ExecutionEnvFactory
import java.nio.file.Path

class LocalJvmExecutionEnv(
    root: Path,
    override val target: String = "local-jvm",
) : ExecutionEnv {
    override val files: FileOperations = JvmFileOperations(root)
    override val search: SearchOperations = JvmSearchOperations(root)
    override val process: ProcessOperations = JvmProcessOperations(root)
    override val capabilities: EnvironmentCapabilities = EnvironmentCapabilities.local
}

object LocalJvmExecutionEnvFactory : ExecutionEnvFactory {
    override suspend fun create(binding: ExecutionBinding): ExecutionEnv {
        require(binding.target == "local-jvm" || binding.target == "local") {
            "Execution target ${binding.target} is offline or unavailable"
        }
        return LocalJvmExecutionEnv(Path.of(binding.workspace), binding.target)
    }
}
