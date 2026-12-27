package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PromptTemplatesTest {
    @Test
    fun quotingIsOnlySpecialAtTokenStart() {
        assertEquals(listOf("", " ", "don't", "a\nb"), parseCommandArgs("\"\" ' ' don't\t\"a\nb\""))
        assertEquals(listOf("it's", "say \"hi\"", "C:\\x"), parseCommandArgs("'it\\'s' \"say \\\"hi\\\"\" 'C:\\x'"))
        assertEquals(listOf("'tis", "the", "season"), parseCommandArgs("'tis the season"))
        assertEquals(listOf("\"abc\\\""), parseCommandArgs("\"abc\\\""))
    }

    @Test
    fun singlePassSubstitutionPreservesArgumentsAndDefaults() {
        val args = listOf("", "$1", "\u65E5\u672C")
        assertEquals("brief $1 $1 \u65E5\u672C", substituteArgs("\${1:-brief} $2 \${@:2}", args))
        assertEquals("\$ARGUMENTS", substituteArgs("\${4:-\$ARGUMENTS}", args))
        assertEquals(" $1 \u65E5\u672C", substituteArgs("\${@:0:99}", args))
        assertEquals(":::", substituteArgs("$0:\${@:2:0}:$8:\${@:9999999999999}", args))
        assertEquals("10", substituteArgs("$10", (1..10).map { it.toString() }))
        assertEquals("none/none", substituteArgs("\${@:-none}/\${ARGUMENTS:-none}", emptyList()))
    }

    @Test
    fun slashCommandsKeepEmptyArgumentPositionsAndMatchExactly() {
        val templates = listOf(PromptTemplate("check", "\${1:-default} $2 | \${@:3:2} | $@"))
        assertEquals("default file | a b |  file a b c", expandPromptTemplate("/check\n'' file a b c", templates))
        for (text in listOf("/checks a", "check a", "/ check", " /check")) {
            assertEquals(text, expandPromptTemplate(text, templates))
        }
    }

    @Test
    fun frontmatterNormalizesLineEndingsAndKeepsLiteralText() {
        val parsed = parseFrontmatter(
            "\uFEFF---\r\nname: 'it''s #1' # comment\r\ndescription: |\r\n  a\r\n  b\r\n---\r\n body ",
        )
        assertEquals("it's #1", parsed.string("name"))
        assertEquals("a\nb\n", parsed.string("description"))
        assertEquals("body", parsed.body)
        assertEquals("a b", parseFrontmatter("---\ndescription: >-\n  a\n  b\n---").string("description"))
        assertEquals("---\na: 1\n", stripFrontmatter("---\na: 1\r\n"))
        val error = assertFailsWith<IllegalArgumentException> { parseFrontmatter("---\nfoo: [bar\n---") }
        assertTrue(error.message.orEmpty().contains("line 1, column 10"))
    }

    @Test
    fun skillXmlEscapesAllFieldsAndOmitsHiddenSkills() {
        val skill = Skill("a&b", "<'test'>", "/\"skill\"", "/")
        val xml = formatSkillsForPrompt(listOf(skill, skill.copy(name = "hidden", disableModelInvocation = true)), "bash")
        assertTrue("Use bash" in xml && "hidden" !in xml)
        assertTrue("<name>a&amp;b</name>" in xml)
        assertTrue("<description>&lt;&apos;test&apos;&gt;</description>" in xml)
        assertTrue("<location>/&quot;skill&quot;</location>" in xml)
    }
}
