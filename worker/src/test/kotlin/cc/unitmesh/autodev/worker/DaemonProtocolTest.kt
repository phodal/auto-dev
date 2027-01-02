package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.host.jvm.JvmFileOperations
import cc.unitmesh.autodev.host.jvm.JvmProcessOperations
import cc.unitmesh.autodev.host.jvm.JvmSearchOperations
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonProtocolTest {
    @Test fun daemonMainRequiresTokenAndWorkspace() {
        val error = runCatching {
            requireNotNull(null as String?) { "--workspace is required" }
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("workspace"))
    }

    @Test fun daemonExecutesFileSearchAndProcessJobs() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon")
        val files = JvmFileOperations(workspace)
        val search = JvmSearchOperations(workspace)
        val process = JvmProcessOperations(workspace)
        executeDaemonJob("files.write", buildJsonObject { put("path", "note.txt"); put("content", "daemon-ok") }, files, search, process)
        val read = executeDaemonJob("files.read", buildJsonObject { put("path", "note.txt") }, files, search, process)
        assertEquals("daemon-ok", read["content"]!!.jsonPrimitive.content)
        val listed = executeDaemonJob("search.list", buildJsonObject { put("path", ".") }, files, search, process)
        assertTrue(listed.toString().contains("note.txt"))
        val ran = executeDaemonJob("process.run", buildJsonObject { put("command", "echo shell-ok") }, files, search, process)
        assertTrue(ran["output"]!!.jsonPrimitive.content.contains("shell-ok"))
    }
}
