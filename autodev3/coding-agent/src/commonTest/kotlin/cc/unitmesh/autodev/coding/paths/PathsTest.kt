package cc.unitmesh.autodev.coding.paths

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class PathsTest {
    private val dialect = PosixPathDialect { "/work" }
    private val paths = Paths(dialect, dialect, false, { "/work" }, { "/home/user" }) {
        it.removePrefix("file://")
    }

    @Test
    fun placesPathsAndChecksWholeSegments() {
        assertEquals("/work/file", paths.resolve("../file", "/work/project"))
        assertEquals("/home/user/file/", paths.normalize("~/dir/../file/"))
        assertEquals("~draft", paths.normalize(" ~draft ", PathInputOptions(trim = true)))
        assertTrue(paths.within("/work", "/work/project"))
        assertFalse(paths.within("/work", "/workbench"))
        assertEquals(".notes", paths.cwdRelative(".notes", "/work"))
        assertNull(paths.cwdRelative("../other", "/work"))
        assertEquals("~/file", paths.shortenHome("/home/user/file"))
        assertEquals("E:\\source", normalizeWindowsShellPath("/mnt/e/source"))
    }

    @Test
    fun variesOnlyTheSpellingAndPreservesProbeOrder() = runTest {
        val candidates = readCandidates("O'Brien\u00A0notes", { paths.resolve(it, "/work/a\u00A0b") }, { it }, { null })
        assertEquals(
            listOf("O'Brien\u00A0notes", "O\u2019Brien\u00A0notes", "O'Brien notes", "O\u2019Brien notes"),
            candidates.map { it.spelling },
        )
        assertTrue(candidates.all { it.absolutePath.startsWith("/work/a\u00A0b/") })
        val asked = mutableListOf<String>()
        val found = findExisting<String, String>(candidates, {}) { path ->
            asked += path
            if (asked.size == 3) PathProbeResult.Found("answer") else PathProbeResult.Missing("absent")
        }
        assertEquals(candidates[2], found.candidate)
        assertEquals(PathProbeResult.Found("answer"), found.result)
        assertEquals(candidates.take(3).map { it.absolutePath }, asked)
    }
}
