package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun match(full: String, base: String = "/pkg"): ResourceMatchPath {
    val relative = if (full.startsWith("$base/")) full.removePrefix("$base/") else full
    val name = full.substringAfterLast('/')
    val parent = if (name == "SKILL.md") full.substringBeforeLast('/', "") else null
    return ResourceMatchPath(
        relative = relative,
        name = name,
        full = full,
        parentRelative = parent?.let { if (it.startsWith("$base/")) it.removePrefix("$base/") else it },
        parentName = parent?.substringAfterLast('/'),
        parentFull = parent,
    )
}

private fun enabled(files: List<String>, patterns: List<String>, base: String = "/pkg") =
    applyPatterns(files, patterns, "/") { match(it, base) }

class PackagePatternsTest {
    @Test
    fun packageGlobsStayInSegmentAndKeepSkillParents() {
        assertTrue(globMatch("extensions/remove.ts", "**/remove.ts"))
        assertTrue(globMatch("remove.ts", "**/remove.ts"))
        assertTrue(globMatch("node_modules/dep/extensions/skip.ts", "**/skip.ts"))
        assertTrue(globMatch("funky.json", "funky.json"))
        assertFalse(globMatch("Funky.json", "funky.json"))
        assertFalse(globMatch("dir/a.ts", "*.ts"))
        assertTrue(globMatch("a.ts", "*.ts"))
        assertFalse(globMatch("a/c", "a?c"))
        assertTrue(globMatch("abc", "a?c"))
        assertTrue(globMatch("plugins/pdf-to-markdown/skills", "plugins/*/skills"))
        assertFalse(globMatch("plugins/pdf-to-markdown/skills/pdf-to-markdown", "plugins/*/skills"))
        assertTrue(matchesAnyPattern(match("/pkg/skills/bad-skill/SKILL.md"), listOf("**/bad-skill")))
        assertFalse(matchesAnyPattern(match("/pkg/skills/good-skill/SKILL.md"), listOf("**/bad-skill")))
        assertTrue(matchesExactPattern(match("/pkg/skills/skill-a/SKILL.md"), listOf("skills/skill-a")))
        assertTrue(matchesExactPattern(match("/pkg/skills/skill-a/SKILL.md"), listOf("./skills/skill-a")))
        assertFalse(matchesExactPattern(match("/pkg/extensions/foo.ts"), listOf("extensions/*.ts")))
        assertTrue(matchesExactPattern(match("builtin:mcp", "/agent"), listOf("builtin:mcp")))
    }

    @Test
    fun globCollectHidesDotSegmentsAndKeepsDirectorySlash() {
        assertTrue(globCollectMatch("extension-files/a.ts", "./extension-files/*.ts"))
        assertFalse(globCollectMatch("extension-files/.ignored.ts", "./extension-files/*.ts"))
        assertFalse(globCollectMatch("extension-files/.ignored.ts", "./extension-files/**/.ignored.ts"))
        assertFalse(globCollectMatch("extension-files/nested/.hidden.ts", "./extension-files/nested/.hidden.ts"))
        assertTrue(globCollectMatch("extension-groups/group", "./extension-groups/*/"))
        assertTrue(globCollectMatch("plugins/local/skills", "./plugins/*/skills"))
        assertFalse(globCollectMatch("plugins/local/skills/local-skill", "./plugins/*/skills"))
    }

    @Test
    fun applyPatternsFollowPiIncludeExcludeAndForceOrder() {
        val files = listOf(
            "/pkg/extensions/foo.ts",
            "/pkg/extensions/bar.ts",
            "/pkg/extensions/baz.ts",
            "/pkg/extensions/alpha.ts",
            "/pkg/extensions/beta.ts",
            "/pkg/extensions/gamma.ts",
        )
        assertEquals(
            files.filter { !it.endsWith("baz.ts") }.toSet(),
            enabled(files, listOf("!**/baz.ts")),
        )
        assertEquals(
            setOf("/pkg/extensions/alpha.ts"),
            enabled(files, listOf("**/alpha.ts", "**/beta.ts", "!**/beta.ts")),
        )
        assertEquals(
            setOf("/pkg/extensions/beta.ts"),
            enabled(files, listOf("!**/*.ts", "+extensions/beta.ts")),
        )
        assertEquals(
            files.filter { !it.endsWith("alpha.ts") }.toSet(),
            enabled(files, listOf("extensions/*.ts", "+extensions/alpha.ts", "-extensions/alpha.ts")),
        )
        val skills = listOf(
            "/pkg/skills/skill-a/SKILL.md",
            "/pkg/skills/skill-b/SKILL.md",
            "/pkg/skills/skill-c/SKILL.md",
        )
        assertEquals(
            setOf("/pkg/skills/skill-a/SKILL.md", "/pkg/skills/skill-c/SKILL.md"),
            enabled(skills, listOf("!**/*", "+skills/skill-a", "+skills/skill-c")),
        )
        assertEquals(files.toSet(), enabled(files, emptyList()))
        assertEquals(
            setOf("/pkg/extensions/foo.ts"),
            enabled(files, listOf("extensions/foo.ts")),
        )
    }

    @Test
    fun overridesAndAutoloadKeepExactForceLast() {
        val keep = match("/agent/extensions/keep.ts", "/agent")
        val remove = match("/agent/extensions/remove.ts", "/agent")
        assertTrue(enabledByOverrides(keep, listOf("extensions", "!**/remove.ts")))
        assertFalse(enabledByOverrides(remove, listOf("extensions", "!**/remove.ts")))
        assertTrue(enabledByOverrides(match("/agent/extensions/force-back.ts", "/agent"),
            listOf("extensions", "!extensions/*.ts", "+extensions/force-back.ts")))
        assertFalse(enabledByOverrides(keep, listOf("extensions", "!extensions/*.ts", "+extensions/force-back.ts")))
        assertFalse(enabledByOverrides(match("/agent/extensions/alpha.ts", "/agent"),
            listOf("+extensions/alpha.ts", "-extensions/alpha.ts")))
        assertTrue(enabledByOverrides(match("/agent/themes/dark.json", "/agent"), listOf("!funky.json")))
        assertFalse(enabledByOverrides(match("/agent/themes/funky.json", "/agent"), listOf("!funky.json")))
        assertTrue(enabledByOverrides(match("/agent/prompts/review.md", "/agent"), listOf("!explain.md")))
        assertFalse(enabledByOverrides(match("/agent/prompts/explain.md", "/agent"), listOf("!explain.md")))

        val mcp = match("builtin:mcp", "/agent")
        val llama = match("builtin:llama.cpp", "/agent")
        assertNull(autoloadState(mcp, listOf("extensions")))
        assertEquals(false, autoloadState(mcp, listOf("-builtin:mcp")))
        assertEquals(true, autoloadState(mcp, listOf("+builtin:mcp", "-builtin:llama.cpp")))
        assertEquals(false, autoloadState(llama, listOf("+builtin:mcp", "-builtin:llama.cpp")))

        val delta = autoloadMap(
            listOf("/pkg/extensions/foo.ts", "/pkg/extensions/bar.ts"),
            listOf("-extensions/foo.ts"),
            "/",
        ) { match(it) }
        assertEquals(mapOf("/pkg/extensions/foo.ts" to false), delta)
        val positive = autoloadMap(
            listOf("/pkg/extensions/foo.ts", "/pkg/extensions/bar.ts"),
            listOf("+extensions/foo.ts"),
            "/",
        ) { match(it) }
        assertEquals(mapOf("/pkg/extensions/foo.ts" to true), positive)
    }

    @Test
    fun ignoreRulesMatchPiSkillDiscoveryCases() {
        val rules = IgnoreRules()
        rules.add("", listOf("venv", "__pycache__"))
        assertTrue(rules.ignores("venv", true))
        assertTrue(rules.ignores("venv/", true))
        assertFalse(rules.ignores("good-skill", true))
        assertTrue(rules.ignores("__pycache__", true))

        val nested = IgnoreRules()
        nested.add("", listOf("# skip", "vendor/", "**/old-*/", "*.md", "!SKILL.md"))
        nested.add("", listOf("!loose.md", "skip?/"))
        nested.add("", listOf("lib[0-3]/"))
        nested.add("group/", listOf("/private/"))
        assertTrue(nested.ignores("vendor", true))
        assertFalse(nested.ignores("vendor", false))
        assertTrue(nested.ignores("group/old-report", true))
        assertTrue(nested.ignores("notes.md", false))
        assertFalse(nested.ignores("SKILL.md", false))
        assertFalse(nested.ignores("loose.md", false))
        assertTrue(nested.ignores("skip1", true))
        assertFalse(nested.ignores("skip12", true))
        assertTrue(nested.ignores("lib3", true))
        assertFalse(nested.ignores("lib4", true))
        assertTrue(nested.ignores("group/private", true))
        assertFalse(nested.ignores("private", true))
        assertFalse(nested.ignores("", true))
        val folded = IgnoreRules()
        folded.add("", listOf("VENV"))
        assertTrue(folded.ignores("venv", true))
    }
}
