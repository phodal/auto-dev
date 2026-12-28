package cc.unitmesh.autodev.coding.resources

import cc.unitmesh.autodev.coding.paths.isLocalPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun git(source: String): GitPackageSource = assertIs(parsePackageSource(source))

private fun npm(source: String): NpmPackageSource = assertIs(parsePackageSource(source))

private fun local(source: String): LocalPackageSource = assertIs(parsePackageSource(source))

class PackageSourceTest {
    @Test
    fun localPathRejectsRemoteAndBuiltinPrefixes() {
        assertFalse(isLocalPath("npm:pkg"))
        assertFalse(isLocalPath("git:github.com/user/repo"))
        assertFalse(isLocalPath("github:user/repo"))
        assertFalse(isLocalPath("http://example.com/user/repo"))
        assertFalse(isLocalPath("https://github.com/user/repo"))
        assertFalse(isLocalPath("ssh://git@github.com/user/repo"))
        assertFalse(isLocalPath("builtin:mcp"))
        assertTrue(isLocalPath("my-package"))
        assertTrue(isLocalPath("file:///tmp/pkg"))
        assertTrue(isLocalPath("./relative/path"))
        assertTrue(isLocalPath("../relative/path"))
        assertTrue(isLocalPath("/absolute/path"))
        assertTrue(isLocalPath("git@github.com:user/repo"))
        assertTrue(isLocalPath("github.com/user/repo"))
        assertFalse(isLocalPath("git://repo"))
        assertFalse(isLocalPath("  npm:pkg"))
    }

    @Test
    fun npmParsesNameVersionRangeAndPinned() {
        val pinned = npm("npm:@scope/pkg@1.2.3")
        assertEquals("@scope/pkg", pinned.name)
        assertEquals("1.2.3", pinned.version)
        assertEquals("1.2.3", pinned.range)
        assertTrue(pinned.pinned)

        val caret = npm("npm:@scope/pkg@^1.2.3")
        assertEquals("@scope/pkg", caret.name)
        assertEquals("^1.2.3", caret.version)
        assertEquals(">=1.2.3 <2.0.0-0", caret.range)
        assertFalse(caret.pinned)

        val bare = npm("npm:pkg")
        assertEquals("pkg", bare.name)
        assertNull(bare.version)
        assertNull(bare.range)
        assertFalse(bare.pinned)

        val tagged = npm("npm:pkg@latest")
        assertEquals("latest", tagged.version)
        assertNull(tagged.range)
        assertFalse(tagged.pinned)

        val injected = parsePackageSource(
            "npm:pkg@1.2.3",
            NpmSemver(
                exact = NpmExactVersion { null },
                range = NpmVersionRange { "injected" },
            ),
        ) as NpmPackageSource
        assertFalse(injected.pinned)
        assertEquals("injected", injected.range)
        assertEquals("npm:pkg", packageSourceIdentity("npm:pkg@^1.2.3"))
    }

    @Test
    fun npmRangeAndPinnedFollowSemverValidAndValidRange() {
        val prereleaseRange = npm("npm:example@^1.2.3-beta")
        assertEquals("^1.2.3-beta", prereleaseRange.version)
        assertEquals(">=1.2.3-beta <2.0.0-0", prereleaseRange.range)
        assertFalse(prereleaseRange.pinned)

        val leadingZero = npm("npm:example@01.2.3")
        assertEquals("01.2.3", leadingZero.version)
        assertNull(leadingZero.range)
        assertFalse(leadingZero.pinned)

        val prefixed = npm("npm:example@v1.2.3")
        assertEquals("v1.2.3", prefixed.version)
        assertEquals("1.2.3", prefixed.range)
        assertTrue(prefixed.pinned)

        val build = npm("npm:example@1.2.3+sha")
        assertEquals("1.2.3+sha", build.version)
        assertEquals("1.2.3", build.range)
        assertTrue(build.pinned)

        val partial = npm("npm:example@1.2")
        assertEquals(">=1.2.0 <1.3.0-0", partial.range)
        assertFalse(partial.pinned)

        val equality = npm("npm:example@=1.2.3")
        assertEquals("1.2.3", equality.range)
        assertFalse(equality.pinned)
    }

    @Test
    fun docsExamplesAndDotRelativePathsStayLocalOrGit() {
        assertTrue(npm("npm:@scope/pkg@1.2.3").pinned)
        assertFalse(npm("npm:@scope/pkg@^1.2.3").pinned)
        assertFalse(npm("npm:pkg").pinned)
        assertEquals("git", parsePackageSource("git:github.com/user/repo@v1").type)
        assertEquals("git", parsePackageSource("https://github.com/user/repo@v1").type)
        assertEquals("git", parsePackageSource("git:git@github.com:user/repo@v1").type)
        assertEquals("git", parsePackageSource("ssh://git@github.com/user/repo@v1").type)
        assertEquals("local", parsePackageSource("/absolute/path/to/package").type)
        assertEquals("local", parsePackageSource("./relative/path/to/package").type)
        assertEquals("local", parsePackageSource("../relative/path/to/package").type)

        val dotSlash = local("./packages/agent-timers")
        assertEquals("./packages/agent-timers", dotSlash.path)
        val dotDotSlash = local("../packages/agent-timers")
        assertEquals("../packages/agent-timers", dotDotSlash.path)
    }

    @Test
    fun protocolGitUrlsParseWithoutGitPrefix() {
        val https = parseGitUrl("https://github.com/user/repo")
        assertEquals("github.com", https?.host)
        assertEquals("user/repo", https?.path)
        assertEquals("https://github.com/user/repo", https?.repo)

        val ssh = parseGitUrl("ssh://git@github.com/user/repo")
        assertEquals("github.com", ssh?.host)
        assertEquals("user/repo", ssh?.path)
        assertEquals("ssh://git@github.com/user/repo", ssh?.repo)

        val ref = parseGitUrl("https://github.com/user/repo@v1.0.0")
        assertEquals("user/repo", ref?.path)
        assertEquals("v1.0.0", ref?.ref)
        assertEquals("https://github.com/user/repo", ref?.repo)
        assertEquals(true, ref?.pinned)
    }

    @Test
    fun shorthandGitUrlsNeedGitPrefix() {
        val scp = parseGitUrl("git:git@github.com:user/repo")
        assertEquals("github.com", scp?.host)
        assertEquals("user/repo", scp?.path)
        assertEquals("git@github.com:user/repo", scp?.repo)

        val hostPath = parseGitUrl("git:github.com/user/repo")
        assertEquals("github.com", hostPath?.host)
        assertEquals("user/repo", hostPath?.path)
        assertEquals("https://github.com/user/repo", hostPath?.repo)

        val scpRef = parseGitUrl("git:git@github.com:user/repo@v1.0.0")
        assertEquals("v1.0.0", scpRef?.ref)
        assertEquals("git@github.com:user/repo", scpRef?.repo)
        assertEquals(true, scpRef?.pinned)

        assertNull(parseGitUrl("git@github.com:user/repo"))
        assertNull(parseGitUrl("github.com/user/repo"))
        assertNull(parseGitUrl("user/repo"))
        assertEquals("local", parsePackageSource("git@github.com:user/repo").type)
        assertEquals("local", parsePackageSource("github.com/user/repo").type)
    }

    @Test
    fun httpsGitUrlsMatchLegacyPackageManagerCases() {
        val github = git("https://github.com/user/repo")
        assertEquals("github.com", github.host)
        assertEquals("user/repo", github.path)
        assertFalse(github.pinned)

        val prefixed = git("git:https://github.com/user/repo")
        assertEquals("github.com", prefixed.host)
        assertEquals("user/repo", prefixed.path)

        val withRef = git("https://github.com/user/repo@v1.2.3")
        assertEquals("v1.2.3", withRef.ref)
        assertTrue(withRef.pinned)

        val shorthand = git("git:github.com/user/repo")
        assertEquals("user/repo", shorthand.path)
        assertEquals("local", parsePackageSource("github.com/user/repo").type)

        val dotted = git("https://github.com/user/repo.git")
        assertEquals("user/repo", dotted.path)
        assertEquals("gitlab.com", git("https://gitlab.com/user/repo").host)
        assertEquals("bitbucket.org", git("https://bitbucket.org/user/repo").host)
        assertEquals("codeberg.org", git("https://codeberg.org/user/repo").host)

        val identities = listOf(
            "https://github.com/user/repo",
            "https://github.com/user/repo@v1.0.0",
            "git:github.com/user/repo",
            "https://github.com/user/repo.git",
        ).map(::packageSourceIdentity)
        assertEquals(listOf("git:github.com/user/repo"), identities.distinct())

        val branch = git("https://github.com/user/repo@main")
        assertEquals("main", branch.ref)
        assertTrue(branch.pinned)
        assertEquals("feature/branch", git("https://github.com/user/repo@feature/branch").ref)
    }

    @Test
    fun sshAndHttpsIdentitiesNormalizeTogether() {
        val prefixed = git("git:git@github.com:user/repo")
        assertEquals("github.com", prefixed.host)
        assertEquals("user/repo", prefixed.path)
        assertEquals("git@github.com:user/repo", prefixed.repo)
        assertFalse(prefixed.pinned)

        val ssh = git("ssh://git@github.com/user/repo")
        assertEquals("ssh://git@github.com/user/repo", ssh.repo)
        assertEquals("v1.0.0", git("git:git@github.com:user/repo@v1.0.0").ref)
        assertTrue(git("git:git@github.com:user/repo@v1.0.0").pinned)

        assertEquals("git:github.com/user/repo", packageSourceIdentity("git:git@github.com:user/repo"))
        assertEquals(
            packageSourceIdentity("git:git@github.com:user/repo"),
            packageSourceIdentity("https://github.com/user/repo"),
        )
        assertEquals(
            packageSourceIdentity("https://github.com/user/repo"),
            packageSourceIdentity("ssh://git@github.com/user/repo"),
        )
        assertEquals(
            packageSourceIdentity("https://github.com/user/repo@v1.0.0"),
            packageSourceIdentity("git:git@github.com:user/repo@v1.0.0"),
        )
        assertEquals(
            packageSourceIdentity("ssh://git@github.com/user/repo"),
            packageSourceIdentity("git:git@github.com:user/repo"),
        )

        val formats = listOf(
            "https://github.com/user/repo",
            "https://github.com/user/repo.git",
            "ssh://git@github.com/user/repo",
            "git:https://github.com/user/repo",
            "git:github.com/user/repo",
            "git:git@github.com:user/repo",
            "git:git@github.com:user/repo.git",
        ).map(::packageSourceIdentity)
        assertEquals(listOf("git:github.com/user/repo"), formats.distinct())
        assertEquals("git:github.com/user/repo1", packageSourceIdentity("https://github.com/user/repo1"))
        assertEquals("git:github.com/user/repo2", packageSourceIdentity("git:git@github.com:user/repo2"))
    }

    @Test
    fun unsafeGitInstallPathsAreRejected() {
        for (source in listOf(
            "git:git@evil.example:../../victim/repo",
            "https://evil.example/..%2F..%2Fvictim/repo",
            "https://evil.example/..%2F..%2Fvictim/repo%",
            "git:git@evil.example:/absolute/repo",
            "git:git@evil.example:user\\repo/name",
            "git:git@evil.example:user/repo\u0000name",
        )) {
            assertNull(parseGitUrl(source), source)
        }
        assertEquals("local", parsePackageSource("https://evil.example/..%2F..%2Fvictim/repo").type)
    }
}
