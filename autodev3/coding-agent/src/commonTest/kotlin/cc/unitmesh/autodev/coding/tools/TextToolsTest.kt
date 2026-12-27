package cc.unitmesh.autodev.coding.tools

import kotlin.test.*

class TextToolsTest {
    private val face = "\uD83D\uDE00"

    @Test fun headCountsBytesAndOnlyKeepsWholeLines() {
        assertEquals(0, truncateHead("").totalLines)
        val exact = truncateHead("$face\n", maxLines = 1, maxBytes = 5)
        assertFalse(exact.truncated)
        assertEquals(1, exact.outputLines)
        assertEquals(5, exact.outputBytes)
        val cut = truncateHead("$face\nx", maxBytes = 5)
        assertEquals(face, cut.content)
        assertEquals("bytes", cut.truncatedBy)
        assertEquals(6, cut.totalBytes)
        val huge = truncateHead("$face\nx", maxBytes = 3)
        assertTrue(huge.firstLineExceedsLimit)
        assertEquals("", huge.content)
        assertEquals(0, huge.outputLines)
        assertEquals("1\n2", truncateHead("1\n2\n3\n", maxLines = 2).content)
        assertEquals("50.0KB", formatSize(DEFAULT_MAX_BYTES))
    }

    @Test fun utf8TailCanKeepAPartialLineBeforeBlanks() {
        val cut = truncateTail("first\n$face$face!\n\n", maxBytes = 7)
        assertTrue(cut.lastLinePartial)
        assertEquals("$face!\n", cut.content)
        assertEquals(6, cut.outputBytes)
        assertEquals(2, cut.outputLines)
        assertEquals("!", truncateTail("$face!", maxBytes = 3).content)
        assertEquals("end", truncateTail("$face\nend", maxBytes = 5).content)
        assertEquals("2\n3", truncateTail("1\n2\n3\n", maxLines = 2).content)
    }

    @Test fun utf16SlicesNeverSplitSurrogatePairs() {
        assertEquals("a", sliceHead("a$face", 2))
        assertEquals("z", sliceTail("${face}z", 2))
        assertEquals(face, sliceTail("a$face", 2))
        assertEquals("a... [truncated]", truncateLine("a$face", 2).text)
        assertFalse(truncateLine(face, 2).wasTruncated)
    }

    @Test fun fuzzyEditsPreserveUntouchedLinesAndRejectEquivalentDuplicates() {
        val original = "keep  \n\u201Cold\u201D  \nsuffix\nkeep  \n"
        val applied = applyEditsToNormalizedContent(original, listOf(Edit("\"old\"\nsuffix", "new")), "file")
        assertEquals("keep  \nnew\nkeep  \n", applied.newContent)
        assertEquals(original.indexOf('\u201C'), applied.replacements.single().matchIndex)
        assertFailsWith<IllegalArgumentException> {
            applyEditsToNormalizedContent("a-b\na\u2014b", listOf(Edit("a-b", "x")), "file")
        }
        assertFailsWith<IllegalArgumentException> {
            applyEditsToNormalizedContent("aaa", listOf(Edit("aa", "x")), "file")
        }
    }

    @Test fun mixedLineEndingsKeepBothBreaksAtASeam() {
        val original = "a\rb\nc"
        val change = applyEditsToNormalizedContent(normalizeToLF(original), listOf(Edit("b", "")), "file")
        val written = applyReplacementsToOriginal(original, change.replacements)
        assertEquals("a\r\n\nc", written)
        assertEquals(change.newContent, normalizeToLF(written))
        val classic = applyReplacementsToOriginal("a\rb", listOf(TextReplacement(2, 1, "x\ny")))
        assertEquals("a\rx\ry", classic)
    }

    @Test fun diffDisplaysSeparateHunksAndUnterminatedLastLine() {
        val text = (1..100).joinToString("\n") { "line-$it" }
        val edits = listOf(Edit("line-100", "last"), Edit("line-2\n", "a\nb\n"))
        val change = applyEditsToNormalizedContent(text, edits, "file")
        val result = generateEditDiff("file", text, change.newContent, change.replacements, 1)
        assertEquals(2, result.firstChangedLine)
        assertContains(result.diff, "+101 last")
        assertContains(result.diff, "...")
        assertFalse("line-50" in result.diff)
        assertContains(result.patch, "@@ -1,3 +1,4 @@")
        assertContains(result.patch, "@@ -99,2 +100,2 @@")
        assertContains(result.patch, "+last\n\\ No newline at end of file")
    }
}
