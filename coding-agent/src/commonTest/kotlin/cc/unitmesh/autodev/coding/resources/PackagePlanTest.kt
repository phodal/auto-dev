package cc.unitmesh.autodev.coding.resources

import cc.unitmesh.autodev.coding.paths.PathInputOptions
import cc.unitmesh.autodev.coding.paths.Paths
import cc.unitmesh.autodev.coding.paths.PosixPathDialect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private const val CWD = "/work"
private const val AGENT = "/work/agent"
private const val PROJECT = "/work/.pi"

private fun plan(): PackagePlan {
    val dialect = PosixPathDialect { CWD }
    val paths = Paths(dialect, dialect, false, { CWD }, { "/home/user" }) { it.removePrefix("file://") }
    return PackagePlan(
        cwd = CWD,
        agentDir = AGENT,
        projectBaseDir = PROJECT,
        resolvePath = { input, base -> paths.resolve(input, base, PathInputOptions(trim = true, homeDir = "/home/user")) },
        relativePath = { from, to -> dialect.relative(from, to) },
        comparisonKey = { paths.comparisonKey(it) },
    )
}

private fun src(value: String): JsonElement = JsonPrimitive(value)

private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

private fun texts(packages: List<JsonElement>): List<String> = packages.map { sourceText(it) ?: "" }

class PackagePlanTest {
    private val plan = plan()

    @Test
    fun storesGlobalLocalPackagesRelativeToAgentSettingsBase() {
        val added = plan.addSource(emptyList(), "./packages/local-global-pkg", PackageScope.User)
        assertTrue(added.changed)
        assertEquals(listOf("../packages/local-global-pkg"), texts(added.packages))
    }

    @Test
    fun storesProjectLocalPackagesRelativeToProjectSettingsBase() {
        val added = plan.addSource(emptyList(), "./project-local-pkg", PackageScope.Project)
        assertTrue(added.changed)
        assertEquals(listOf("../project-local-pkg"), texts(added.packages))
    }

    @Test
    fun removesLocalPackageEntriesUsingEquivalentPathForms() {
        val added = plan.addSource(emptyList(), "./remove-local-pkg", PackageScope.User)
        val removed = plan.removeSource(added.packages, "$CWD/remove-local-pkg/", PackageScope.User)
        assertTrue(removed.changed)
        assertEquals(emptyList(), removed.packages)
    }

    @Test
    fun returnsFalseWhenAddingTheSameGitSourceWithTheSameRef() {
        val first = plan.addSource(emptyList(), "git:github.com/user/repo@v1", PackageScope.User)
        assertTrue(first.changed)
        val second = plan.addSource(first.packages, "git:github.com/user/repo@v1", PackageScope.User)
        assertFalse(second.changed)
        assertEquals(listOf("git:github.com/user/repo@v1"), texts(second.packages))
    }

    @Test
    fun updatesTheRefWhenAddingTheSameGitSourceWithADifferentRef() {
        val first = plan.addSource(emptyList(), "git:github.com/user/repo@v1", PackageScope.User)
        val updated = plan.addSource(first.packages, "git:github.com/user/repo@v2", PackageScope.User)
        assertTrue(updated.changed)
        assertEquals(listOf("git:github.com/user/repo@v2"), texts(updated.packages))
    }

    @Test
    fun preservesPackageFiltersWhenReplacingAPackageSourceRef() {
        val current = listOf(
            obj(
                """{"source":"git:github.com/user/repo@v1","extensions":["extensions/main.ts"],"skills":[],"prompts":["prompts/review.md"],"themes":["themes/dark.json"]}""",
            ),
        )
        val updated = plan.addSource(current, "git:github.com/user/repo@v2", PackageScope.User)
        assertTrue(updated.changed)
        assertEquals(1, updated.packages.size)
        assertEquals(
            obj(
                """{"source":"git:github.com/user/repo@v2","extensions":["extensions/main.ts"],"skills":[],"prompts":["prompts/review.md"],"themes":["themes/dark.json"]}""",
            ),
            updated.packages[0],
        )
    }

    @Test
    fun matchingGitIdentityUpdatesHttpsAndSshForms() {
        val first = plan.addSource(emptyList(), "https://github.com/user/repo@v1", PackageScope.User)
        val updated = plan.addSource(first.packages, "git:git@github.com:user/repo@v2", PackageScope.User)
        assertTrue(updated.changed)
        assertEquals(listOf("git:git@github.com:user/repo@v2"), texts(updated.packages))
    }

    @Test
    fun dedupesSameLocalPackageInGlobalAndProjectWithProjectWinning() {
        val merged = plan.mergeConfigured(
            project = listOf(src("$CWD/shared-pkg")),
            user = listOf(src("$CWD/shared-pkg")),
        )
        assertEquals(1, merged.size)
        assertEquals(PackageScope.Project, merged[0].scope)
        assertEquals("$CWD/shared-pkg", sourceText(merged[0].pkg))
    }

    @Test
    fun keepsDifferentPackagesFromGlobalAndProject() {
        val merged = plan.mergeConfigured(
            project = listOf(src("$CWD/pkg2")),
            user = listOf(src("$CWD/pkg1")),
        )
        assertEquals(listOf("$CWD/pkg2", "$CWD/pkg1"), merged.map { sourceText(it.pkg) })
    }

    @Test
    fun dedupesSshAndHttpsUrlsForTheSameRepo() {
        val merged = plan.mergeConfigured(
            project = listOf(src("https://github.com/user/repo")),
            user = listOf(src("git:git@github.com:user/repo")),
        )
        assertEquals(1, merged.size)
        assertEquals("https://github.com/user/repo", sourceText(merged[0].pkg))
        assertEquals("git:github.com/user/repo", plan.identity("https://github.com/user/repo"))
        assertEquals(plan.identity("https://github.com/user/repo"), plan.identity("git:git@github.com:user/repo"))
        assertEquals(plan.identity("https://github.com/user/repo@v1.0.0"), plan.identity("git:git@github.com:user/repo@v1.0.0"))
        assertEquals(plan.identity("ssh://git@github.com/user/repo"), plan.identity("git:git@github.com:user/repo"))
        val formats = listOf(
            "https://github.com/user/repo",
            "https://github.com/user/repo.git",
            "ssh://git@github.com/user/repo",
            "git:https://github.com/user/repo",
            "git:github.com/user/repo",
            "git:git@github.com:user/repo",
            "git:git@github.com:user/repo.git",
        ).map { plan.identity(it) }
        assertEquals(listOf("git:github.com/user/repo"), formats.distinct())
        assertEquals("git:github.com/user/repo1", plan.identity("https://github.com/user/repo1"))
        assertEquals("git:github.com/user/repo2", plan.identity("git:git@github.com:user/repo2"))
    }

    @Test
    fun keepsAutoloadDisabledProjectDeltaBesideTheUserPackage() {
        val project = listOf(obj("""{"source":"npm:pi-tools","autoload":false,"extensions":["-extensions/foo.ts"]}"""))
        val user = listOf(src("npm:pi-tools"))
        val merged = plan.mergeConfigured(project, user)
        assertEquals(2, merged.size)
        assertEquals(PackageScope.Project, merged[0].scope)
        assertEquals(PackageScope.User, merged[1].scope)
        assertEquals(
            PackageUpdateSource("npm:pi-tools", PackageScope.User),
            plan.autoloadDeltaBase(project[0], PackageScope.Project, merged),
        )
    }

    @Test
    fun listsConfiguredPackagesWithUserThenProjectAndFilterFlag() {
        val listed = plan.listConfigured(
            user = listOf(src("npm:user-pkg"), obj("""{"source":"npm:filtered","extensions":[]}""")),
            project = listOf(src("npm:project-pkg")),
        )
        assertEquals(
            listOf(
                ConfiguredPackageRef("npm:user-pkg", PackageScope.User, false),
                ConfiguredPackageRef("npm:filtered", PackageScope.User, true),
                ConfiguredPackageRef("npm:project-pkg", PackageScope.Project, false),
            ),
            listed,
        )
    }

    @Test
    fun updateListSkipsAutoloadDisabledProjectDeltasOverUserPackages() {
        val user = listOf(src("npm:pi-tools@1.0.0"))
        val project = listOf(obj("""{"source":"npm:pi-tools","autoload":false,"extensions":["-extensions/foo.ts"]}"""))
        assertEquals(
            listOf(PackageUpdateSource("npm:pi-tools@1.0.0", PackageScope.User)),
            plan.updateSources(user, project),
        )
        assertEquals(
            listOf(PackageUpdateSource("npm:pi-tools@1.0.0", PackageScope.User)),
            plan.updateSources(user, project, "npm:pi-tools"),
        )
        assertEquals(emptyList(), plan.checkSources(project, user))
    }

    @Test
    fun updatesAutoloadDisabledProjectPackagesWithoutAUserPackage() {
        val project = listOf(obj("""{"source":"npm:pi-tools","autoload":false}"""))
        assertEquals(
            listOf(PackageUpdateSource("npm:pi-tools", PackageScope.Project)),
            plan.updateSources(emptyList(), project),
        )
        assertEquals(
            listOf(PackageCheckSource("npm:pi-tools", "pi-tools", "npm", PackageScope.Project)),
            plan.checkSources(project, emptyList()),
        )
    }

    @Test
    fun checkListSkipsPinnedLocalAndMergedDuplicates() {
        val project = listOf(src("npm:example@1.0.0"), src("git:github.com/example/repo@v1"), src("../local-pkg"))
        val user = listOf(src("npm:example"), src("git:github.com/user/repo"), src("npm:tools"))
        assertEquals(
            listOf(
                PackageCheckSource("git:github.com/user/repo", "github.com/user/repo", "git", PackageScope.User),
                PackageCheckSource("npm:tools", "tools", "npm", PackageScope.User),
            ),
            plan.checkSources(project, user),
        )
    }

    @Test
    fun checkListReportsUnpinnedProjectNpmAfterIdentityMerge() {
        assertEquals(
            listOf(PackageCheckSource("npm:example", "example", "npm", PackageScope.Project)),
            plan.checkSources(listOf(src("npm:example")), listOf(src("npm:example@^1.0.0"))),
        )
    }

    @Test
    fun updatableSourcesKeepPinnedGitAndDropPinnedNpm() {
        val user = listOf(
            src("npm:user-old"),
            src("npm:user-pinned@1.0.0"),
            src("git:github.com/example/user-repo-pinned@v1"),
            src("../local-pkg"),
        )
        val project = listOf(src("npm:project-old"), src("git:github.com/example/project-repo-a"))
        assertEquals(
            listOf(
                PackageUpdateSource("npm:user-old", PackageScope.User),
                PackageUpdateSource("git:github.com/example/user-repo-pinned@v1", PackageScope.User),
                PackageUpdateSource("npm:project-old", PackageScope.Project),
                PackageUpdateSource("git:github.com/example/project-repo-a", PackageScope.Project),
            ),
            plan.updatableSources(user, project),
        )
    }

    @Test
    fun suggestsNpmAndGitPrefixesForUpdateLookups() {
        val npm = assertFailsWith<IllegalArgumentException> {
            plan.updateSources(emptyList(), listOf(src("npm:example")), "example")
        }
        assertEquals("No matching package found for example. Did you mean npm:example?", npm.message)
        val git = assertFailsWith<IllegalArgumentException> {
            plan.updateSources(emptyList(), listOf(src("git:github.com/example/repo")), "github.com/example/repo")
        }
        assertEquals(
            "No matching package found for github.com/example/repo. Did you mean git:github.com/example/repo?",
            git.message,
        )
    }

    @Test
    fun readsPackageArraysFromSettingsObjects() {
        val settings = obj("""{"packages":["npm:example",{"source":"npm:filtered","skills":[]}]}""")
        assertEquals(listOf("npm:example", "npm:filtered"), texts(plan.packagesFrom(settings)))
        assertEquals(emptyList(), plan.packagesFrom(obj("{}")))
    }
}
