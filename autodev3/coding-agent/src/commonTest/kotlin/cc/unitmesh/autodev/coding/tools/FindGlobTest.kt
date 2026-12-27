package cc.unitmesh.autodev.coding.tools

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FindGlobTest {
    @Test fun relativeGlobsNeverSeeTheRoot() {
        val root = "/src/Upper[1]/app"
        val anchored = FindGlob("././src/*.ts", root)
        assertTrue(anchored.matches("src/A.ts"))
        assertFalse(anchored.matches("src/sub/a.ts"))
        assertFalse(anchored.matches("lib/b.ts"))
        assertFalse(anchored.matches("pkg/src/a.ts"))
        assertFalse(FindGlob("src/B.ts", root).matches("src/b.ts"))
        assertTrue(FindGlob("*.ts", root).matches("pkg/src/.a.TS"))
        assertTrue(FindGlob("/src/*/app/lib/*.ts", root).matches("lib/b.ts"))
    }

    @Test fun recursiveStarsConsumeCompleteDirectories() {
        val glob = FindGlob("**/{src,test}/**/[a-c]?*.kt", "/")
        assertTrue(glob.matches("src/ab.kt"))
        assertTrue(glob.matches("module/test/a/b/C0Spec.kt"))
        assertFalse(glob.matches("test/b.kt"))
        assertFalse(glob.matches("src/d0.kt"))
        val below = FindGlob("src/**", "/")
        assertTrue(below.matches("src/child/file"))
        assertFalse(below.matches("src"))
    }

    @Test fun separatorsAndEscapesDependOnThePlatform() {
        val posix = FindGlob("src/\\*.ts", "/work")
        assertTrue(posix.matches("src/*.ts"))
        assertFalse(posix.matches("src/file.ts"))
        val windows = FindGlob("C:\\Work\\src\\**/*.ts", "C:\\Work", windows = true)
        assertTrue(windows.matches("src/file.ts"))
        assertTrue(windows.matches("src/lib/file.ts"))
        val literal = FindGlob("src/[!x]&b (1).ts", "/")
        assertTrue(literal.matches("src/a&b (1).ts"))
        assertFalse(literal.matches("src/x&b (1).ts"))
    }
}
