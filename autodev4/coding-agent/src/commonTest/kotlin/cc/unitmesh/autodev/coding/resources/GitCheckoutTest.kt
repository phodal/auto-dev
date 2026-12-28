package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val V1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
private const val V2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
private const val TAG = "cccccccccccccccccccccccccccccccccccccccc"
private const val SHA256 = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"

private fun checkout(files: Map<String, String>): (String) -> String? = { files[it] }

private fun gitObject(type: String, body: String): String = "$type ${body.length}\u0000$body"

private fun annotatedTag(commit: String, name: String): String =
    gitObject("tag", "object $commit\ntype commit\ntag $name\ntagger Fixture <fixture@example.invalid> 0 +0000\n\n$name\n")

private fun nestedTag(target: String, name: String): String =
    gitObject("tag", "object $target\ntype tag\ntag $name\ntagger Fixture <fixture@example.invalid> 0 +0000\n\n$name\n")

private fun objects(entries: Map<String, String>): (String) -> String? = { entries[it.lowercase()] }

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

    @Test
    fun looseAnnotatedTagPeelsToTheDetachedCommit() {
        val files = checkout(
            mapOf(
                "HEAD" to V2,
                "refs/tags/v2" to TAG,
                "refs/tags/v1" to V1,
            ),
        )
        val peeled = objects(mapOf(TAG to annotatedTag(V2, "v2")))
        assertTrue(gitCheckoutMatches("v2", files, peeled))
        assertTrue(gitCheckoutMatches("refs/tags/v2", files, peeled))
        assertTrue(gitCheckoutMatches(V2.take(12), files, peeled))
        assertFalse(gitCheckoutMatches("v1", files, peeled))
        assertFalse(gitCheckoutMatches("v2", files))
    }

    @Test
    fun nestedLooseTagPeelsAndUnreadableTagsStayRejected() {
        val nested = "dddddddddddddddddddddddddddddddddddddddd"
        val files = checkout(mapOf("HEAD" to V2, "refs/tags/v2" to TAG))
        val chain = objects(
            mapOf(
                TAG to nestedTag(nested, "v2"),
                nested to annotatedTag(V2, "inner"),
            ),
        )
        assertTrue(gitCheckoutMatches("v2", files, chain))
        assertFalse(gitCheckoutMatches("v2", files, objects(mapOf(TAG to nestedTag(nested, "v2")))))
        assertFalse(gitCheckoutMatches("v2", files, objects(mapOf(TAG to gitObject("tag", "object $V2\n")))))
        assertFalse(
            gitCheckoutMatches(
                "v2",
                files,
                objects(mapOf(TAG to gitObject("tag", "object $V1\ntype tree\ntag v2\n\n"))),
            ),
        )
        assertFalse(gitCheckoutMatches("v2", checkout(mapOf("HEAD" to V1, "refs/tags/v2" to TAG)), chain))
    }

    @Test
    fun looseAnnotatedTagKeepsPrecedenceOverPackedRefs() {
        val files = mutableMapOf(
            "HEAD" to V2,
            "refs/tags/v2" to TAG,
            "packed-refs" to "$V2 refs/tags/v2\n",
        )
        val peeled = objects(mapOf(TAG to annotatedTag(V1, "v2")))
        assertFalse(gitCheckoutMatches("v2", checkout(files), peeled))
        files.remove("refs/tags/v2")
        assertTrue(gitCheckoutMatches("v2", checkout(files), peeled))
        files["packed-refs"] = "$TAG refs/tags/v2\n"
        assertTrue(gitCheckoutMatches("v2", checkout(files), objects(mapOf(TAG to annotatedTag(V2, "v2")))))
        assertFalse(gitCheckoutMatches("v2", checkout(files)))
    }

    @Test
    fun annotatedTagPeelStopsCyclesAndOversizedObjects() {
        val files = checkout(mapOf("HEAD" to V2, "refs/tags/v2" to TAG))
        val cycle = objects(mapOf(TAG to nestedTag(TAG, "v2")))
        assertFalse(gitCheckoutMatches("v2", files, cycle))
        val oversized = annotatedTag(V2, "x".repeat(65537))
        assertFalse(gitCheckoutMatches("v2", files, objects(mapOf(TAG to oversized))))
        val sha256Tag = "e".repeat(64)
        val sha256Commit = "f".repeat(64)
        assertTrue(
            gitCheckoutMatches(
                "v2",
                checkout(mapOf("HEAD" to sha256Commit, "refs/tags/v2" to sha256Tag)),
                objects(mapOf(sha256Tag to annotatedTag(sha256Commit, "v2"))),
            ),
        )
    }

    @Test
    fun malformedTagDoesNotFallThroughToAnUnrelatedBranch() {
        val files = checkout(mapOf("HEAD" to V2, "refs/tags/v2" to TAG, "refs/heads/v2" to V2))
        val valid = annotatedTag(V2, "v2")
        val invalid = listOf(
            "tag 0\u0000" + valid.substringAfter('\u0000'),
            valid.replace("type commit", "type object"),
            gitObject("tag", "object $V2\ntype commit\n"),
            gitObject("tag", "object $SHA256\ntype commit\ntag v2\n"),
            gitObject("tag", "tag v2\n\nobject $V2\ntype commit\ntag v2\n"),
        )
        for (value in invalid) assertFalse(gitCheckoutMatches("v2", files) { value })
        assertTrue(gitCheckoutMatches(V2, files) { error("direct pins need no objects") })
    }

    @Test
    fun symbolicAnnotatedHeadMatchesPeeledCommitId() {
        // In-memory loose refs only. Tag-object ids are not a pin target here.
        val files = checkout(
            mapOf(
                "HEAD" to "ref: refs/tags/v2\n",
                "refs/tags/v2" to TAG,
            ),
        )
        val peeled = objects(mapOf(TAG to annotatedTag(V2, "v2")))
        assertTrue(gitCheckoutMatches("v2", files, peeled))
        assertTrue(gitCheckoutMatches(V2, files, peeled))
        assertTrue(gitCheckoutMatches(V2.take(12), files, peeled))
        assertFalse(gitCheckoutMatches(V1, files, peeled))
        assertFalse(gitCheckoutMatches(V2, files))
        assertFalse(gitCheckoutMatches(TAG, files, peeled))
    }

    @Test
    fun packedSymbolicAnnotatedTagMatchesPeeledCommitId() {
        // packed-refs without a peel line still needs the loose tag object.
        val unpeeled = checkout(
            mapOf(
                "HEAD" to "ref: refs/tags/v2\n",
                "packed-refs" to "$TAG refs/tags/v2\n",
            ),
        )
        val peeledObjects = objects(mapOf(TAG to annotatedTag(V2, "v2")))
        assertTrue(gitCheckoutMatches(V2, unpeeled, peeledObjects))
        assertTrue(gitCheckoutMatches(V2.take(7), unpeeled, peeledObjects))
        assertFalse(gitCheckoutMatches(TAG, unpeeled, peeledObjects))
        assertFalse(gitCheckoutMatches(V2, unpeeled))

        val peeledPacked = checkout(
            mapOf(
                "HEAD" to "ref: refs/tags/v2\n",
                "packed-refs" to "# pack-refs with: peeled fully-peeled sorted\n$TAG refs/tags/v2\n^$V2\n",
            ),
        )
        assertTrue(gitCheckoutMatches(V2, peeledPacked) { null })
        assertTrue(gitCheckoutMatches(V2.take(12), peeledPacked) { null })
        assertFalse(gitCheckoutMatches(TAG, peeledPacked) { null })
    }

    @Test
    fun peeledCommitPinKeepsBranchDetachedAndNamePriority() {
        // Direct commit pins stay matched when object reads return null.
        val branched = checkout(
            mapOf(
                "HEAD" to "ref: refs/heads/main",
                "refs/heads/main" to V2,
                "refs/tags/v2" to TAG,
            ),
        )
        assertTrue(gitCheckoutMatches("main", branched) { error("branch name pins need no objects") })
        assertTrue(gitCheckoutMatches(V2.take(12), branched) { error("branch pins need no objects") })

        val detached = checkout(mapOf("HEAD" to V2, "refs/tags/v2" to TAG))
        assertTrue(gitCheckoutMatches(V2, detached) { error("detached pins need no objects") })
        assertFalse(gitCheckoutMatches(TAG, detached, objects(mapOf(TAG to annotatedTag(V2, "v2")))))

        val lightweight = checkout(
            mapOf(
                "HEAD" to "ref: refs/tags/v2\n",
                "refs/tags/v2" to V2,
            ),
        )
        assertTrue(gitCheckoutMatches("v2", lightweight) { error("tag name pins need no objects") })
        assertTrue(gitCheckoutMatches(V2, lightweight) { null })
    }
}
