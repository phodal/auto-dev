package cc.unitmesh.autodev.codemode

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CodeModeDiscoveryTest {
    private val discovery = CodeModeDiscovery {
        listOf(
            GuestToolSpec("read", "Read a text file"),
            GuestToolSpec("grep", "Search file contents"),
            GuestToolSpec("ls", "List directory contents")
        )
    }

    @Test fun discoveryOnlySeesTheAllowedCatalog() {
        assertContains(discovery.searchTools("read"), "read")
        assertEquals("No tools matched \"write\".", discovery.searchTools("write"))
        assertEquals("Tool write is not available in this session.", discovery.describeTool("write"))
        assertContains(discovery.describeTool("grep"), "Search file contents")
        assertContains(discovery.api(JsonPrimitive("ls")), "List directory")
        assertContains(discovery.describeNamespace("missing"), "not available")
    }
}
