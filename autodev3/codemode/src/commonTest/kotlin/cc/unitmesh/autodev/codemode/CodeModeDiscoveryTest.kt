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

    @Test fun describeNamespaceNormalizesExtractedComponents() {
        val namespaced = CodeModeDiscovery {
            listOf(
                GuestToolSpec("my_fs__read", "Read from my fs"),
                GuestToolSpec("MY_FS__stat", "Stat a path"),
                GuestToolSpec("other__read", "Other read")
            )
        }
        val listed = namespaced.describeNamespace("my_fs")
        assertContains(listed, "my_fs__read")
        assertContains(listed, "MY_FS__stat")
        assertFalse(listed.contains("other__read"))
        assertContains(namespaced.describeNamespace("MY_FS"), "my_fs__read")
    }

    @Test fun describeToolPrefersExactNameThenShortName() {
        val tools = CodeModeDiscovery {
            listOf(
                GuestToolSpec("Read", "Uppercase read"),
                GuestToolSpec("read", "Exact read"),
                GuestToolSpec("fs__read", "Namespaced read"),
                GuestToolSpec("fs__grep", "Namespaced grep")
            )
        }
        assertContains(tools.describeTool("read"), "Exact read")
        assertFalse(tools.describeTool("read").startsWith("Read:"))
        assertContains(tools.describeTool("READ"), "Uppercase read")
        val short = CodeModeDiscovery {
            listOf(GuestToolSpec("fs__read", "Namespaced read"))
        }
        assertContains(short.describeTool("read"), "fs__read")
        assertContains(short.describeTool("fs__read"), "Namespaced read")
    }
}
