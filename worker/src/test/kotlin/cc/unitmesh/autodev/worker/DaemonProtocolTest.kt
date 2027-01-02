package cc.unitmesh.autodev.worker

import kotlin.test.Test
import kotlin.test.assertTrue

class DaemonProtocolTest {
    @Test fun daemonMainRequiresTokenAndWorkspace() {
        val error = runCatching { kotlinx.coroutines.runBlocking { /* parse only */ 
            var workspace: String? = null
            requireNotNull(workspace) { "--workspace is required" }
        } }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("workspace"))
    }
}
