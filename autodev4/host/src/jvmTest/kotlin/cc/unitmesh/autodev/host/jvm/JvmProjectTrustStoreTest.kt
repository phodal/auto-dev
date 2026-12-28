package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.resources.decodeProjectTrustStore
import cc.unitmesh.autodev.coding.resources.encodeProjectTrustStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmProjectTrustStoreTest {
    private val windows = java.io.File.separatorChar == '\\'

    private fun fixture(test: (tempDir: Path, agentDir: Path, cwd: Path) -> Unit) {
        val tempDir = Files.createTempDirectory("autodev-trust-").toRealPath()
        try {
            val agentDir = Files.createDirectory(tempDir.resolve("agent"))
            val cwd = Files.createDirectory(tempDir.resolve("project"))
            test(tempDir, agentDir, cwd)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun storesDecisionsAndInheritsFromParentDirectories() = fixture { tempDir, agentDir, _ ->
        val store = JvmProjectTrustStore(agentDir)
        val parentDir = tempDir.resolve("trusted-parent")
        val childDir = Files.createDirectories(parentDir.resolve("project"))

        assertNull(store.get(childDir))
        store.set(parentDir, true)
        assertEquals(true, store.get(childDir))
        store.set(childDir, false)
        assertEquals(false, store.get(childDir))
        store.set(childDir, null)
        assertEquals(true, store.get(childDir))
        assertEquals(parentDir.toString(), store.getEntry(childDir)?.path)
    }

    @Test
    fun detectsTrustRequiringProjectResources() = fixture { tempDir, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir, tempDir)
        Files.createDirectories(tempDir.resolve(".pi").resolve("agent"))
        Files.createDirectories(tempDir.resolve(".agents").resolve("skills"))
        assertFalse(store.hasTrustRequiringProjectResources(tempDir))
        assertFalse(store.hasTrustRequiringProjectResources(cwd))

        Files.writeString(tempDir.resolve(".pi").resolve("settings.json"), "{}")
        assertTrue(store.hasTrustRequiringProjectResources(tempDir))
        Files.deleteIfExists(tempDir.resolve(".pi").resolve("settings.json"))

        Files.createDirectories(cwd.resolve(".pi"))
        Files.writeString(cwd.resolve(".pi").resolve("settings.json"), "{}")
        assertTrue(store.hasTrustRequiringProjectResources(cwd))

        cwd.resolve(".pi").toFile().deleteRecursively()
        Files.createDirectories(cwd.resolve(".agents").resolve("skills"))
        assertTrue(store.hasTrustRequiringProjectResources(cwd))
    }

    @Test
    fun ignoresUserAgentsSkillsWhenHomeDiffersOnlyByCaseOnWindows() = fixture { tempDir, agentDir, _ ->
        if (!windows) return@fixture
        val mixedCaseHome = Files.createDirectory(tempDir.resolve("Home"))
        val projectDir = Files.createDirectory(mixedCaseHome.resolve("project"))
        Files.createDirectories(mixedCaseHome.resolve(".agents").resolve("skills"))
        val store = JvmProjectTrustStore(agentDir, mixedCaseHome.toString().lowercase().let(Path::of))
        assertFalse(store.hasTrustRequiringProjectResources(projectDir))
    }

    @Test
    fun matchesSavedDecisionsRegardlessOfCasingOnWindows() = fixture { tempDir, agentDir, _ ->
        if (!windows) return@fixture
        val projectDir = Files.createDirectory(tempDir.resolve("Project-Mixed"))
        val store = JvmProjectTrustStore(agentDir)
        store.set(projectDir, true)
        assertEquals(true, store.get(Path.of(projectDir.toString().lowercase())))
        store.set(Path.of(projectDir.toString().lowercase()), false)
        val saved = decodeProjectTrustStore(Files.readString(agentDir.resolve("trust.json")))
        assertEquals(listOf<Boolean?>(false), saved.values.toList())
        assertEquals(false, store.get(projectDir))
    }

    @Test
    fun denyWinsOverParentTrustAndPrefixSiblingsStayIndependent() = fixture { tempDir, agentDir, _ ->
        val store = JvmProjectTrustStore(agentDir)
        val parent = Files.createDirectory(tempDir.resolve("trusted-parent"))
        val child = Files.createDirectory(parent.resolve("project"))
        val siblingTree = Files.createDirectories(tempDir.resolve("trusted-parent-evil").resolve("project"))
        store.set(parent, true)
        store.set(child, false)
        assertEquals(false, store.get(child))
        assertEquals(true, store.get(parent.resolve("other")))
        assertNull(store.get(siblingTree))
    }

    @Test
    fun storedNullDoesNotBlockParentInheritance() = fixture { tempDir, agentDir, _ ->
        val repo = Files.createDirectory(tempDir.resolve("repo"))
        val app = Files.createDirectory(repo.resolve("app"))
        Files.writeString(
            agentDir.resolve("trust.json"),
            encodeProjectTrustStore(mapOf(repo.toString() to true, app.toString() to null)),
        )
        val store = JvmProjectTrustStore(agentDir)
        assertEquals(true, store.get(app))
        assertEquals(repo.toString(), store.getEntry(app)?.path)
    }

    @Test
    fun symlinkCwdUsesTheRealPathDecision() = fixture { tempDir, agentDir, _ ->
        if (windows) return@fixture
        val real = Files.createDirectory(tempDir.resolve("real-project"))
        val link = tempDir.resolve("link-project")
        Files.createSymbolicLink(link, real)
        val store = JvmProjectTrustStore(agentDir)
        store.set(real, true)
        assertEquals(true, store.get(link))
        store.set(link, false)
        assertEquals(false, store.get(real))
        val saved = decodeProjectTrustStore(Files.readString(agentDir.resolve("trust.json")))
        assertEquals(setOf(real.toString()), saved.keys)
    }

    @Test
    fun readsDoNotCreateTrustFilesAndMalformedStoresFailClosed() = fixture { _, agentDir, cwd ->
        val missingAgent = agentDir.resolveSibling("missing-agent")
        val missing = JvmProjectTrustStore(missingAgent)
        assertNull(missing.get(cwd))
        assertFalse(Files.exists(missingAgent))

        val store = JvmProjectTrustStore(agentDir)
        assertNull(store.get(cwd))
        assertFalse(Files.exists(agentDir.resolve("trust.json")))
        assertFalse(Files.exists(agentDir.resolve("trust.json.lock")))

        Files.writeString(agentDir.resolve("trust.json"), "{")
        assertFails { store.get(cwd) }
        assertFails { store.set(cwd, true) }
        assertEquals("{", Files.readString(agentDir.resolve("trust.json")))
    }

    @Test
    fun aForeignDirectoryLockIsRespectedUntilItsOwnerReleasesIt() = fixture { _, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir)
        val lock = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val writer = thread { store.set(cwd, true) }
        try {
            writer.join(100)
            assertTrue(writer.isAlive)
            assertTrue(Files.isDirectory(lock))
            assertFalse(Files.exists(agentDir.resolve("trust.json")))
        } finally {
            Files.delete(lock)
            writer.join()
        }
        assertEquals(true, store.get(cwd))
        assertFalse(Files.exists(lock))
    }

    @Test
    fun aSymlinkNeverGrantsTrustAndItsTargetIsUnchanged() = fixture { root, agentDir, cwd ->
        if (windows) return@fixture
        val target = Files.writeString(root.resolve("external"), encodeProjectTrustStore(mapOf(cwd.toString() to true)))
        val original = Files.readString(target)
        Files.createSymbolicLink(agentDir.resolve("trust.json"), target)
        val store = JvmProjectTrustStore(agentDir)
        assertFails { store.get(cwd) }
        assertFails { store.set(cwd, false) }
        assertEquals(original, Files.readString(target))
    }

    @Test
    fun concurrentWritesKeepEveryDecisionAndValidJson() = fixture { tempDir, agentDir, _ ->
        val store = JvmProjectTrustStore(agentDir)
        val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val workers = (0 until 16).map { index ->
            thread {
                try {
                    val dir = Files.createDirectories(tempDir.resolve("p$index"))
                    store.set(dir, index % 2 == 0)
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
        }
        workers.forEach { it.join() }
        failures.firstOrNull()?.let { throw it }
        val saved = decodeProjectTrustStore(Files.readString(agentDir.resolve("trust.json")))
        assertEquals(16, saved.size)
        for (index in 0 until 16) {
            assertEquals(index % 2 == 0, store.get(tempDir.resolve("p$index")))
        }
    }

    @Test
    fun setManyAppliesParentTrustWithoutDroppingUnrelatedDecisions() = fixture { tempDir, agentDir, _ ->
        val store = JvmProjectTrustStore(agentDir)
        val parent = Files.createDirectory(tempDir.resolve("work"))
        val child = Files.createDirectory(parent.resolve("app"))
        val other = Files.createDirectory(tempDir.resolve("other"))
        store.set(child, false)
        store.set(other, true)
        store.setMany(listOf(parent to true, child to null))
        assertEquals(true, store.get(child))
        assertEquals(true, store.get(other))
    }

    @Test
    fun agentsMdAloneDoesNotRequireTrustAndAncestorSkillsDo() = fixture { tempDir, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir, tempDir)
        Files.writeString(cwd.resolve("AGENTS.md"), "# project\n")
        assertFalse(store.hasTrustRequiringProjectResources(cwd))
        val nested = Files.createDirectories(tempDir.resolve("src").resolve("app"))
        Files.createDirectories(tempDir.resolve("src").resolve(".agents").resolve("skills"))
        assertTrue(store.hasTrustRequiringProjectResources(nested))
    }
}
