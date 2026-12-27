package cc.unitmesh.autodev.coding.resources

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SkillPromptTest {
    private val path = "/repo/checks.md"
    private val reads = mutableListOf<String>()
    private var content = "---\nname: review\ndescription: Review code\ndisable-model-invocation: true\n---\n  Check $1  "
    private var failure: Exception? = null
    private val source = object : ResourceSource {
        override fun kind(path: String) = ResourceSource.Kind.FILE
        override fun list(directory: String) = emptyList<String>()
        override fun read(path: String): String {
            reads.add(path)
            failure?.let { throw it }
            return content
        }
    }
    private val loader = ResourceLoader(source, "/repo")
    private val skills = loader.loadSkills(listOf(path), includeDefaults = false).skills.also { reads.clear() }

    @Test
    fun explicitInvocationKeepsRawArgumentsAndUsesDiscoveredLocation() {
        assertEquals("", formatSkillsForPrompt(skills))
        val block = "<skill name=\"review\" location=\"$path\">\nReferences are relative to /repo.\n\nCheck $1\n</skill>"
        assertEquals(block, loader.expandSkillCommand("/skill:review", skills))
        val args = "\"two words\"  $1\nnext line"
        assertEquals("$block\n\n$args", loader.expandSkillCommand("/skill:review   $args  ", skills))
        assertEquals(listOf(path, path), reads)
    }

    @Test
    fun onlyExactNamesSplitOnLiteralSpaceCanRead() {
        for (text in listOf("review", "/review", "/skill:", "/skill:review\tfile", "/skill:../checks.md", "/skill:$path")) {
            assertEquals(text, loader.expandSkillCommand(text, skills))
        }
        assertEquals("/skill:review", loader.expandSkillCommand("/skill:review", emptyList()))
        assertTrue(reads.isEmpty())
    }

    @Test
    fun readAndParseErrorsKeepInputButCancellationPropagates() {
        val text = "/skill:review  file"
        content = "---\ndescription: [broken\n---\nInvalid"
        assertEquals(text, loader.expandSkillCommand(text, skills))
        failure = IllegalStateException("unreadable")
        assertEquals(text, loader.expandSkillCommand(text, skills))
        failure = CancellationException("cancelled")
        assertFailsWith<CancellationException> { loader.expandSkillCommand(text, skills) }
    }
}
