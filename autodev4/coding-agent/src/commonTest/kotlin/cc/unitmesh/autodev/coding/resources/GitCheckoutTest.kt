package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val V1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
private const val V2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
private const val TAG = "cccccccccccccccccccccccccccccccccccccccc"
private const val SHA256 = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"

private fun checkout(files: Map<String, String>): (String) -> String? = { files[it] }

class GitCheckoutTest {
    @Test
    fun unpinnedCheckoutDoesNotNeedGitMetadata() {
        assertTrue(gitCheckoutMatches(null) { null })
        assertTrue(gitCheckoutMatches("") { error("unpinned reads nothing") })
    }

    @Test
    fun detachedHeadMatchesTagBranchPackedPeelAndAbbrev() {
        val detached = checkout(
            mapOf(
                "HEAD" to V2,
                "refs/tags/v2" to V2,
            ),
        )
        assertTrue(gitCheckoutMatches("v2", detached))
        assertTrue(gitCheckoutMatches(V2.take(12), detached))
        assertTrue(gitCheckoutMatches(V2.uppercase(), detached))

        val packed = checkout(
            mapOf(
                "HEAD" to "$V2\n",
                "packed-refs" to "# pack-refs with: peeled fully-peeled sorted\n$TAG refs/tags/v2\n^$V2\n",
            ),
        )
        assertTrue(gitCheckoutMatches("v2", packed))
        assertFalse(gitCheckoutMatches("v1", packed))

        val sha256 = checkout(mapOf("HEAD" to SHA256, "refs/heads/main" to SHA256))
        assertTrue(gitCheckoutMatches("main", sha256))
        assertTrue(gitCheckoutMatches(SHA256.take(7), sha256))
        assertFalse(gitCheckoutMatches(SHA256.take(6), sha256))
    }

    @Test
    fun symbolicHeadMatchesShortNameAndResolvedCommit() {
        val tagged = checkout(
            mapOf(
                "HEAD" to "ref: refs/tags/v2\n",
                "refs/tags/v2" to V2,
                "refs/tags/v1" to V1,
            ),
        )
        assertTrue(gitCheckoutMatches("v2", tagged))
        assertTrue(gitCheckoutMatches("refs/tags/v2", tagged))
        assertFalse(gitCheckoutMatches("v1", tagged))

        val branched = checkout(
            mapOf(
                "HEAD" to "ref: refs/heads/main",
                "refs/heads/main" to "ref: refs/heads/trunk",
                "refs/heads/trunk" to V2,
            ),
        )
        assertTrue(gitCheckoutMatches("main", branched))
        assertTrue(gitCheckoutMatches(V2, branched))
    }

    @Test
    fun staleDanglingMalformedAndUnsafePinsAreRejected() {
        val stale = checkout(
            mapOf(
                "HEAD" to "ref: refs/tags/v1",
                "refs/tags/v1" to V1,
                "refs/tags/v2" to V2,
            ),
        )
        assertFalse(gitCheckoutMatches("v2", stale))
        assertFalse(gitCheckoutMatches("v2", checkout(mapOf("HEAD" to "ref: refs/heads/v2"))))
        assertFalse(gitCheckoutMatches("v2", checkout(mapOf("HEAD" to V2 + "b", "refs/tags/v2" to V2))))
        assertFalse(gitCheckoutMatches("v2") { null })
        assertFalse(gitCheckoutMatches("../v2", stale))
        assertFalse(gitCheckoutMatches("refs/tags/../../HEAD", stale))
        assertFalse(gitCheckoutMatches("v2", checkout(mapOf("HEAD" to "ref: HEAD", "refs/tags/v2" to V2))))
        assertFalse(gitCheckoutMatches("v2", checkout(mapOf("HEAD" to "ref: config"))))
    }

    @Test
    fun looseRefsOverridePackedAndNonRefsPathsAreNotFollowed() {
        val files = mutableMapOf(
            "HEAD" to V2,
            "refs/tags/v2" to V1,
            "packed-refs" to "$V2 refs/tags/v2\n",
            "config" to V2,
        )
        assertFalse(gitCheckoutMatches("v2", checkout(files)))
        files.remove("refs/tags/v2")
        assertTrue(gitCheckoutMatches("v2", checkout(files)))
        assertFalse(gitCheckoutMatches("config", checkout(mapOf("HEAD" to V2, "config" to V2))))
        files["refs/tags/v2"] = "ref: config"
        assertFalse(gitCheckoutMatches("v2") { path ->
            check(path != "config") { "A symbolic ref must stay in refs/" }
            files[path]
        })
    }

    @Test
    fun symbolicResolutionStopsAfterAFiniteChain() {
        val files = mutableMapOf("HEAD" to "ref: refs/heads/a")
        val names = listOf("a", "b", "c", "d", "e", "f", "g")
        for (index in names.indices) {
            val next = names.getOrNull(index + 1)
            files["refs/heads/${names[index]}"] = if (next == null) V2 else "ref: refs/heads/$next"
        }
        assertFalse(gitCheckoutMatches("g", checkout(files)))
        files["refs/heads/e"] = V2
        assertTrue(gitCheckoutMatches(V2, checkout(files)))
    }
}
