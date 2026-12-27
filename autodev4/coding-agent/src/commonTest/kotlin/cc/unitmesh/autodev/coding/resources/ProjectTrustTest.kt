package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TrustDisk(private val windows: Boolean = false) : ProjectContextFs {
    private val originals = mutableMapOf<String, String>()

    init {
        remember("/")
    }

    fun add(path: String) {
        remember(path)
    }

    override fun exists(path: String): Boolean = locate(path) != null

    override fun read(path: String): String = error("trust tests do not read $path")

    override fun realpath(path: String): String = locate(path) ?: error("missing $path")

    override fun stat(path: String): ProjectContextStat? =
        locate(path)?.let { ProjectContextStat(file = true, directory = true) }

    private fun locate(path: String): String? = originals[key(SlashProjectPaths().resolve(path))]

    private fun remember(path: String) {
        var current = "/"
        originals[key("/")] = "/"
        for (part in SlashProjectPaths().resolve(path).trim('/').split('/').filter { it.isNotEmpty() }) {
            current = if (current == "/") "/$part" else "$current/$part"
            originals.getOrPut(key(current)) { current }
        }
    }

    private fun key(path: String): String = if (windows) path.lowercase() else path
}

private fun trustOf(
    disk: TrustDisk,
    windows: Boolean = false,
    homeDir: String? = "/home",
) = ProjectTrust(disk, SlashProjectPaths(windows = windows, cwd = "/"), homeDir)

private fun storeOf(disk: TrustDisk, windows: Boolean = false) = ProjectTrustStore(trustOf(disk, windows))

class ProjectTrustTest {
    @Test
    fun storesDecisionsAndInheritsFromParentDirectories() {
        val disk = TrustDisk()
        disk.add("/tmp/trusted-parent/project")
        val store = storeOf(disk)
        val parentDir = "/tmp/trusted-parent"
        val childDir = "/tmp/trusted-parent/project"

        assertNull(store.get(childDir))
        store.set(parentDir, true)
        assertEquals(true, store.get(childDir))
        store.set(childDir, false)
        assertEquals(false, store.get(childDir))
        store.set(childDir, null)
        assertEquals(true, store.get(childDir))
    }

    @Test
    fun detectsTrustRequiringProjectResources() {
        val disk = TrustDisk()
        val home = "/tmp/home"
        val cwd = "/tmp/home/project"
        disk.add("$home/.pi/agent")
        disk.add("$home/.agents/skills")
        disk.add(cwd)
        val trust = trustOf(disk, homeDir = home)

        assertFalse(trust.hasTrustRequiringProjectResources(home))
        assertFalse(trust.hasTrustRequiringProjectResources(cwd))

        disk.add("$home/.pi/settings.json")
        assertTrue(trust.hasTrustRequiringProjectResources(home))

        val diskWithoutHomeSettings = TrustDisk()
        diskWithoutHomeSettings.add("$home/.pi/agent")
        diskWithoutHomeSettings.add("$home/.agents/skills")
        diskWithoutHomeSettings.add("$cwd/.pi/settings.json")
        val projectTrust = trustOf(diskWithoutHomeSettings, homeDir = home)
        assertTrue(projectTrust.hasTrustRequiringProjectResources(cwd))

        val skillsDisk = TrustDisk()
        skillsDisk.add("$home/.agents/skills")
        skillsDisk.add("$cwd/.agents/skills")
        assertTrue(trustOf(skillsDisk, homeDir = home).hasTrustRequiringProjectResources(cwd))
    }

    @Test
    fun ignoresUserAgentsSkillsWhenHomeDiffersOnlyByCaseOnWindows() {
        val disk = TrustDisk(windows = true)
        val mixedCaseHome = "/tmp/Home"
        val projectDir = "/tmp/Home/project"
        disk.add("$mixedCaseHome/.agents/skills")
        disk.add(projectDir)
        val trust = trustOf(disk, windows = true, homeDir = mixedCaseHome.lowercase())
        assertFalse(trust.hasTrustRequiringProjectResources(projectDir))
    }

    @Test
    fun matchesSavedDecisionsRegardlessOfCasingOnWindows() {
        val disk = TrustDisk(windows = true)
        val projectDir = "/tmp/Project-Mixed"
        disk.add(projectDir)
        val store = storeOf(disk, windows = true)
        store.set(projectDir, true)
        assertEquals(true, store.get(projectDir.lowercase()))
        store.set(projectDir.lowercase(), false)
        val saved = decodeProjectTrustStore(store.encode())
        assertEquals(listOf<Boolean?>(false), saved.values.toList())
        assertEquals(false, store.get(projectDir))
    }

    @Test
    fun prefersNearestDecisionAndDoesNotTrustPrefixSiblings() {
        val disk = TrustDisk()
        disk.add("/trusted-parent/project")
        disk.add("/trusted-parent-evil/project")
        val store = storeOf(disk)
        store.set("/trusted-parent", true)
        store.set("/trusted-parent/project", false)
        assertEquals(false, store.get("/trusted-parent/project"))
        assertEquals(true, store.get("/trusted-parent/other"))
        assertNull(store.get("/trusted-parent-evil/project"))
    }

    @Test
    fun storedNullDoesNotBlockParentInheritance() {
        val disk = TrustDisk()
        disk.add("/repo/app")
        val trust = trustOf(disk)
        val store = ProjectTrustStore(trust)
        store.load("""{"/repo":true,"/repo/app":null}""")
        assertEquals(true, store.get("/repo/app"))
        assertEquals("/repo", store.getEntry("/repo/app")?.path)
    }

    @Test
    fun conflictingWindowsCaseKeysDenyRatherThanTrust() {
        val disk = TrustDisk(windows = true)
        disk.add("/tmp/Project")
        val trust = trustOf(disk, windows = true)
        val entry = trust.findNearestTrustEntry(
            mapOf("/tmp/Project" to true, "/tmp/project" to false),
            "/tmp/Project",
        )
        assertEquals(false, entry?.decision)
    }

    @Test
    fun parentTrustOptionClearsChildDecisionWithoutWideningOtherTrees() {
        val disk = TrustDisk()
        disk.add("/work/app")
        val trust = trustOf(disk)
        val options = trust.getProjectTrustOptions("/work/app")
        assertEquals(listOf("Trust", "Trust parent folder (/work)", "Do not trust"), options.map { it.label })
        val parent = options[1]
        assertEquals(
            listOf(ProjectTrustUpdate("/work", true), ProjectTrustUpdate("/work/app", null)),
            parent.updates,
        )
        val store = ProjectTrustStore(trust)
        store.set("/work/app", false)
        store.set("/other", true)
        store.setMany(parent.updates)
        assertEquals(true, store.get("/work/app"))
        assertEquals(true, store.get("/other"))
        assertNull(trust.getProjectTrustParentPath("/"))
        assertEquals(
            listOf("Trust", "Trust (this session only)", "Do not trust", "Do not trust (this session only)"),
            trust.getProjectTrustOptions("/", includeSessionOnly = true).map { it.label },
        )
    }

    @Test
    fun jsonRoundTripRejectsCorruptStoresAndKeepsSortedKeys() {
        val encoded = encodeProjectTrustStore(linkedMapOf("/b" to false, "/a" to true, "/c" to null))
        assertEquals("{\n  \"/a\": true,\n  \"/b\": false,\n  \"/c\": null\n}\n", encoded)
        assertEquals(mapOf("/a" to true, "/b" to false, "/c" to null), decodeProjectTrustStore("\uFEFF$encoded"))
        assertFailsWith<IllegalArgumentException> { decodeProjectTrustStore("[]") }
        assertFailsWith<IllegalArgumentException> { decodeProjectTrustStore("""{"/a":"yes"}""") }
        assertFailsWith<IllegalArgumentException> { decodeProjectTrustStore("{") }
        val store = storeOf(TrustDisk())
        store.set("/keep", false)
        assertFailsWith<IllegalArgumentException> { store.load("""{"/keep":1}""") }
        assertEquals(false, store.get("/keep"))
    }

    @Test
    fun missingHomeDoesNotTreatUserSkillsAsTrustedSkip() {
        val disk = TrustDisk()
        disk.add("/home/.agents/skills")
        disk.add("/home/project")
        assertTrue(trustOf(disk, homeDir = null).hasTrustRequiringProjectResources("/home/project"))
        assertFalse(trustOf(disk, homeDir = "/home").hasTrustRequiringProjectResources("/home/project"))
    }

    @Test
    fun agentsMdAloneDoesNotRequireTrust() {
        val disk = TrustDisk()
        disk.add("/home/project/AGENTS.md")
        assertFalse(trustOf(disk, homeDir = "/home").hasTrustRequiringProjectResources("/home/project"))
    }

    @Test
    fun ancestorProjectSkillsRequireTrust() {
        val disk = TrustDisk()
        disk.add("/home/src/.agents/skills")
        disk.add("/home/src/app")
        assertTrue(trustOf(disk, homeDir = "/home").hasTrustRequiringProjectResources("/home/src/app"))
    }
}
