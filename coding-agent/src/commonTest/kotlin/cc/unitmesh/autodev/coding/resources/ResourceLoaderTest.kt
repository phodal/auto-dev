package cc.unitmesh.autodev.coding.resources

import cc.unitmesh.autodev.coding.resources.ResourceSource.Kind
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemorySource(
    vararg entries: Pair<String, String>,
    private val aliases: Map<String, String> = emptyMap(),
) : ResourceSource {
    private val files = mapOf(*entries)
    override fun key(path: String) = aliases[path] ?: path
    override fun read(path: String): String = files.getValue(path)
    override fun kind(path: String) = when {
        path in files -> Kind.FILE
        files.keys.any { it.startsWith("$path/") } -> Kind.DIRECTORY
        else -> null
    }
    override fun list(directory: String) = files.keys.filter { it.startsWith("$directory/") }
        .map { it.removePrefix("$directory/").substringBefore('/') }.distinct()
}

private fun skill(fields: String) = "---\n$fields\n---\nInstructions"
private fun MemorySource.loader() = ResourceLoader(this, "/work", "~/agent", "/home")

class ResourceLoaderTest {
    @Test
    fun readFailuresAreLocalButCancellationStopsTheScan() {
        val memory = MemorySource("/work/bad.md" to "", "/work/ok.md" to "usable")
        fun failingSource(failure: Exception) = object : ResourceSource by memory {
            override fun read(path: String): String {
                if (path == "/work/bad.md") throw failure
                return memory.read(path)
            }
        }
        val source = failingSource(IllegalStateException("unreadable"))
        val result = ResourceLoader(source, "/work").loadPromptTemplates(listOf("."), includeDefaults = false)
        assertEquals("usable", result.templates.single().content)
        assertEquals(ResourceDiagnostic("/work/bad.md", "unreadable"), result.diagnostics.single())
        val cancelled = failingSource(CancellationException("cancelled"))
        assertFailsWith<CancellationException> {
            ResourceLoader(cancelled, "/work").loadSkillsFromDir(".")
        }
    }

    @Test
    fun defaultsThenExplicitPathsAndCanonicalCollisions() {
        val global = "/home/agent/skills/review/SKILL.md"
        val local = "/work/.pi/skills/other/SKILL.md"
        val alias = "/work/alias.md"
        val loader = MemorySource(
            global to skill("description: Global"),
            local to skill("name: review\ndescription: Project"),
            alias to skill("name: review\ndescription: Global"),
            "/home/extras/report.md" to skill("name: report\ndescription: Report"),
            "/work/file.txt" to "skip",
            aliases = mapOf(alias to global),
        ).loader()
        val result = loader.loadSkills(listOf("./alias.md", " ~/extras ", "missing", "file.txt"))
        assertEquals(listOf("review", "report"), result.skills.map { it.name })
        assertEquals(listOf("user", "temporary"), result.skills.map { it.sourceInfo.scope })
        assertEquals(listOf("warning", "warning", "collision"), result.diagnostics.map { it.type })
        assertEquals(ResourceCollision("skill", "review", global, local), result.diagnostics.last().collision)
        val explicit = loader.loadSkills(listOf(local), includeDefaults = false)
        assertEquals("project", explicit.skills.single().sourceInfo.scope)
        assertEquals("Project", explicit.skills.single().description)
        assertTrue(explicit.diagnostics.isEmpty())
    }

    @Test
    fun skillRootsPruneChildrenAndIgnoreRulesStayScoped() {
        val valid = skill("description: ok")
        val loader = MemorySource(
            "/work/set/.gitignore" to "# skip\nvendor/\n**/old-*/\n*.md\n!SKILL.md",
            "/work/set/.ignore" to "!loose.md\nskip?/",
            "/work/set/.fdignore" to "lib[0-3]/",
            "/work/set/.hidden/SKILL.md" to valid,
            "/work/set/node_modules/pkg/SKILL.md" to valid,
            "/work/set/vendor/pkg/SKILL.md" to valid,
            "/work/set/group/.ignore" to "/private/",
            "/work/set/group/private/SKILL.md" to valid,
            "/work/set/group/old-report/SKILL.md" to valid,
            "/work/set/group/good/SKILL.md" to valid,
            "/work/set/group/good/deeper/SKILL.md" to valid,
            "/work/set/private/SKILL.md" to valid,
            "/work/set/skip1/SKILL.md" to valid,
            "/work/set/lib3/SKILL.md" to valid,
            "/work/set/loose.md" to skill("name: loose\ndescription: included"),
            "/work/set/notes.md" to valid,
        ).loader()
        val result = loader.loadSkillsFromDir("set", "custom")
        assertEquals(listOf("good", "private", "loose"), result.skills.map { it.name })
        assertTrue(result.skills.all { it.sourceInfo.source == "custom" })
        assertTrue(result.diagnostics.isEmpty())
    }

    @Test
    fun declaredErrorsAndLooseMarkdownAreDifferent() {
        val loader = MemorySource(
            "/work/set/bad/SKILL.md" to skill("description: [unfinished"),
            "/work/set/bad/nested/SKILL.md" to skill("description: skipped"),
            "/work/set/blank/SKILL.md" to skill("description: false"),
            "/work/set/readme.md" to "no metadata",
            "/work/set/notes.md" to skill("description: [unfinished"),
            "/work/set/sub/loose.md" to skill("description: skipped"),
            "/work/set/manual/SKILL.md" to skill("name: -Bad--id\ndescription: ok\ndisable-model-invocation: true"),
        ).loader()
        val result = loader.loadSkillsFromDir("set")
        assertTrue(result.skills.single().disableModelInvocation)
        assertEquals("", formatSkillsForPrompt(result.skills))
        assertEquals(5, result.diagnostics.size)
        assertTrue(result.diagnostics.first().message.contains("at line 1"))
        assertEquals("description is required", result.diagnostics[1].message)
    }

    @Test
    fun templatesKeepDuplicateNamesAndRecoverAfterErrors() {
        val first = "a".repeat(61)
        val loader = MemorySource(
            "/home/agent/prompts/review.md" to "\n$first\n",
            "/work/.pi/prompts/bad.md" to skill("description: Broken: colon"),
            "/work/.pi/prompts/review.md" to skill("argument-hint: \"[files]\""),
            "/work/.pi/prompts/nested/no.md" to "skip",
            "/work/extra.md" to skill("argument-hint: ''"),
        ).loader()
        val (templates, diagnostics) = loader.loadPromptTemplates(listOf("extra.md", "missing"))
        assertEquals(listOf("user", "project", "temporary"), templates.map { it.sourceInfo.scope })
        assertEquals("${first.take(60)}...", templates.first().description)
        assertEquals("\n$first\n", expandPromptTemplate("/review", templates))
        assertEquals("[files]", templates[1].argumentHint)
        assertNull(templates.last().argumentHint)
        assertEquals("/work/.pi/prompts/bad.md", diagnostics.single().path)
        assertTrue(diagnostics.single().message.contains("line 1, column 14"))
    }
}
