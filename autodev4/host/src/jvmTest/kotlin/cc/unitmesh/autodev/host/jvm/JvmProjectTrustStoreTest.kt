package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.resources.ProjectTrustStage
import cc.unitmesh.autodev.coding.resources.decodeProjectTrustStore
import cc.unitmesh.autodev.coding.resources.encodeProjectTrustStore
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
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

    @Test
    fun aStaleEmptyDirectoryLockIsReclaimed() = fixture { _, agentDir, cwd ->
        val lock = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        val store = JvmProjectTrustStore(agentDir)
        store.set(cwd, false)
        assertEquals(false, store.get(cwd))
        assertFalse(Files.exists(lock))
    }

    @Test
    fun aRecentlyTouchedForeignLockIsNotTreatedAsStale() = fixture { _, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir)
        val lock = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 2_000))
        val writer = thread { store.set(cwd, true) }
        try {
            writer.join(100)
            assertTrue(writer.isAlive)
            assertTrue(Files.isDirectory(lock, NOFOLLOW_LINKS))
            assertFalse(Files.exists(agentDir.resolve("trust.json")))
        } finally {
            Files.deleteIfExists(lock)
            writer.join()
        }
        assertEquals(true, store.get(cwd))
    }

    @Test
    fun aRefreshingForeignLockIsNotReclaimed() = fixture { _, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir)
        val lock = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val running = AtomicBoolean(true)
        val refresher = thread {
            while (running.get()) {
                if (Files.isDirectory(lock, NOFOLLOW_LINKS)) {
                    Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis()))
                }
                Thread.sleep(30)
            }
        }
        val writer = thread { store.set(cwd, true) }
        try {
            writer.join(150)
            assertTrue(writer.isAlive)
            assertTrue(Files.isDirectory(lock, NOFOLLOW_LINKS))
            assertFalse(Files.exists(agentDir.resolve("trust.json")))
        } finally {
            running.set(false)
            refresher.join()
            Files.deleteIfExists(lock)
            writer.join()
        }
        assertEquals(true, store.get(cwd))
    }

    @Test
    fun regularFileSymlinkAndNonEmptyLockPathsAreLeftUntouched() = fixture { root, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir)
        val lock = agentDir.resolve("trust.json.lock")

        Files.writeString(lock, "foreign-file")
        assertFails { store.set(cwd, true) }
        assertEquals("foreign-file", Files.readString(lock))
        Files.delete(lock)

        Files.createDirectory(lock)
        Files.writeString(lock.resolve("owner"), "node")
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        assertFails { store.set(cwd, false) }
        assertEquals("node", Files.readString(lock.resolve("owner")))
        Files.delete(lock.resolve("owner"))
        Files.delete(lock)

        if (!windows) {
            val target = Files.createDirectory(root.resolve("lock-target"))
            Files.createSymbolicLink(lock, target)
            assertFails { store.set(cwd, true) }
            assertTrue(Files.isSymbolicLink(lock))
            assertTrue(Files.isDirectory(target, NOFOLLOW_LINKS))
            Files.delete(lock)
        }
        assertFalse(Files.exists(agentDir.resolve("trust.json")))
    }

    @Test
    fun heldLockKeepsMtimeFreshAndRefusesCommitAfterReplacement() = fixture { _, agentDir, _ ->
        val lockPath = agentDir.resolve("trust.json.lock")
        val tick = CountDownLatch(1)
        val lock = JvmTrustDirectoryLock(lockPath, staleMs = 5000, updateMs = 50, beforeSetTimes = { tick.countDown() })
        var replacementKey: Any? = null
        var markedMtime = 0L
        assertFailsWith<IllegalStateException> {
            lock.withLock { held ->
                val acquired = Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis()
                assertTrue(tick.await(3, TimeUnit.SECONDS))
                held.ensureHeld()
                val refreshed = Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS)
                assertTrue(refreshed.toMillis() > acquired)
                Files.delete(lockPath)
                Files.createDirectory(lockPath)
                Files.setLastModifiedTime(lockPath, FileTime.fromMillis(System.currentTimeMillis() - 60_000))
                markedMtime = Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis()
                replacementKey = lockKey(lockPath)
                held.prepareCommit()
            }
        }
        assertTrue(Files.isDirectory(lockPath, NOFOLLOW_LINKS))
        assertEquals(replacementKey, lockKey(lockPath))
        assertEquals(markedMtime, Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis())
        Files.delete(lockPath)
    }

    @Test
    fun prepareCommitDoesNotRefreshALockWhoseMtimeIsNoLongerOurs() = fixture { _, agentDir, _ ->
        val lockPath = agentDir.resolve("trust.json.lock")
        val lock = JvmTrustDirectoryLock(lockPath, staleMs = 1_000, updateMs = 400, waitMs = 400, retryMs = 10)
        var markedMtime = 0L
        assertFailsWith<IllegalStateException> {
            lock.withLock { held ->
                Files.setLastModifiedTime(lockPath, FileTime.fromMillis(System.currentTimeMillis() - 3_000))
                markedMtime = Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis()
                held.prepareCommit()
            }
        }
        assertEquals(markedMtime, Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis())
        Files.deleteIfExists(lockPath)
    }

    @Test
    fun refreshRejectsAReplacementInsertedBeforeSetTimes() = fixture { _, agentDir, _ ->
        val lockPath = agentDir.resolve("trust.json.lock")
        var replacementKey: Any? = null
        var markedMtime = 0L
        val lock = JvmTrustDirectoryLock(lockPath, beforeSetTimes = {
            Files.delete(lockPath)
            Files.createDirectory(lockPath)
            Files.setLastModifiedTime(lockPath, FileTime.fromMillis(System.currentTimeMillis() - 60_000))
            markedMtime = Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis()
            replacementKey = lockKey(lockPath)
        })
        assertFailsWith<IllegalStateException> {
            lock.withLock { held -> held.prepareCommit() }
        }
        assertEquals(replacementKey, lockKey(lockPath))
        assertEquals(markedMtime, Files.getLastModifiedTime(lockPath, NOFOLLOW_LINKS).toMillis())
        Files.delete(lockPath)
    }

    @Test
    fun reclaimRetriesWhenTheStaleDirectoryDisappearsDuringInspection() = fixture { _, agentDir, _ ->
        val lockPath = agentDir.resolve("trust.json.lock")
        Files.createDirectory(lockPath)
        Files.setLastModifiedTime(lockPath, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        val lock = JvmTrustDirectoryLock(lockPath, duringReclaim = { Files.delete(lockPath) })
        lock.withLock { held -> held.ensureHeld() }
        assertFalse(Files.exists(lockPath))
    }

    @Test
    fun concurrentStaleLockReclaimRetriesInsteadOfFailingOnAMissingDirectory() = fixture { tempDir, agentDir, _ ->
        val lockPath = agentDir.resolve("trust.json.lock")
        repeat(12) { round ->
            Files.createDirectory(lockPath)
            when (round % 3) {
                1 -> Files.writeString(lockPath.resolve(ProjectTrustStage.createName()), "crashed")
                2 -> Files.createFile(lockPath.resolve(ProjectTrustStage.RESERVATION))
            }
            Files.setLastModifiedTime(lockPath, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
            val store = JvmProjectTrustStore(agentDir)
            val errors = ConcurrentLinkedQueue<Throwable>()
            val workers = (0 until 4).map { index ->
                thread {
                    try {
                        val dir = Files.createDirectories(tempDir.resolve("stale-$round-$index"))
                        store.set(dir, index == 0)
                    } catch (error: Throwable) {
                        errors.add(error)
                    }
                }
            }
            workers.forEach { it.join() }
            assertTrue(errors.isEmpty(), errors.joinToString { it.toString() })
            assertFalse(Files.exists(lockPath))
            repeat(4) { index ->
                assertEquals(index == 0, store.get(tempDir.resolve("stale-$round-$index")))
            }
        }
    }

    @Test
    fun aStaleLockWithOneCrashStageFileIsReclaimed() = fixture { _, agentDir, cwd ->
        val lock = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val stage = lock.resolve(".autodev-trust-${UUID.randomUUID()}.part")
        Files.writeString(stage, "crash-residue")
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        val store = JvmProjectTrustStore(agentDir)
        store.set(cwd, true)
        assertEquals(true, store.get(cwd))
        assertFalse(Files.exists(lock))
        assertFalse(Files.exists(stage))
    }

    @Test
    fun staleLocksWithForeignStageShapesAreLeftUntouched() = fixture { root, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir)
        val lock = agentDir.resolve("trust.json.lock")
        Files.createDirectory(lock)

        val first = lock.resolve(".autodev-trust-${UUID.randomUUID()}.part")
        val second = lock.resolve(".autodev-trust-${UUID.randomUUID()}.part")
        Files.writeString(first, "one")
        Files.writeString(second, "two")
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        assertFails { store.set(cwd, true) }
        assertEquals("one", Files.readString(first))
        assertEquals("two", Files.readString(second))
        Files.delete(first)
        Files.delete(second)

        val bogus = lock.resolve(".autodev-trust-not-a-uuid.part")
        Files.writeString(bogus, "bogus")
        Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        assertFails { store.set(cwd, false) }
        assertEquals("bogus", Files.readString(bogus))
        Files.delete(bogus)

        if (!windows) {
            val target = Files.writeString(root.resolve("stage-target"), "linked")
            val linked = lock.resolve(".autodev-trust-${UUID.randomUUID()}.part")
            Files.createSymbolicLink(linked, target)
            Files.setLastModifiedTime(lock, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
            assertFails { store.set(cwd, true) }
            assertTrue(Files.isSymbolicLink(linked))
            assertEquals("linked", Files.readString(target))
            Files.delete(linked)
        }
        Files.delete(lock)
        assertFalse(Files.exists(agentDir.resolve("trust.json")))
    }

    @Test
    fun pausedWriterCannotOverwriteASuccessorAfterStaleReclaim() = fixture { tempDir, agentDir, _ ->
        val dirA = Files.createDirectory(tempDir.resolve("writer-a"))
        val dirB = Files.createDirectory(tempDir.resolve("writer-b"))
        val lockPath = agentDir.resolve("trust.json.lock")
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val storeA = JvmProjectTrustStore(agentDir, null) { stage, target ->
            paused.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
        }
        val error = AtomicReference<Throwable>()
        val writer = thread {
            try {
                storeA.set(dirA, true)
            } catch (failure: Throwable) {
                error.set(failure)
            }
        }
        try {
            assertTrue(paused.await(3, TimeUnit.SECONDS))
            val staged = Files.newDirectoryStream(lockPath).use { stream -> stream.map { it.fileName.toString() } }
            assertEquals(1, staged.size)
            assertTrue(ProjectTrustStage.matches(staged.single()))
            Files.setLastModifiedTime(lockPath, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
            JvmProjectTrustStore(agentDir).set(dirB, false)
            assertEquals(false, JvmProjectTrustStore(agentDir).get(dirB))
        } finally {
            resume.countDown()
            writer.join(5_000)
        }
        assertTrue(error.get() is java.nio.file.NoSuchFileException, error.get().toString())
        val saved = decodeProjectTrustStore(Files.readString(agentDir.resolve("trust.json")))
        assertEquals(false, saved[dirB.toString()])
        assertNull(saved[dirA.toString()])
        assertFalse(Files.exists(lockPath))
    }

    @Test
    fun successfulPublishDoesNotFailOrDeleteASuccessorLock() = fixture { _, agentDir, cwd ->
        val lockPath = agentDir.resolve("trust.json.lock")
        val store = JvmProjectTrustStore(agentDir, null) { stage, target ->
            Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
            Files.delete(lockPath)
            Files.createDirectory(lockPath)
            Files.writeString(lockPath.resolve("owner"), "B")
        }
        store.set(cwd, true)
        val saved = decodeProjectTrustStore(Files.readString(agentDir.resolve("trust.json")))
        assertEquals(true, saved[cwd.toString()])
        assertTrue(Files.isDirectory(lockPath, NOFOLLOW_LINKS))
        assertEquals("B", Files.readString(lockPath.resolve("owner")))
        Files.delete(lockPath.resolve("owner"))
        Files.delete(lockPath)
    }

    @Test
    fun staleRecoveryKeepsTheObservedDirectoryAndRevokesThePreviousStage() = fixture { _, agentDir, _ ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val expired = Files.writeString(path.resolve(ProjectTrustStage.createName()), "abandoned")
        val key = lockKey(path)
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        JvmTrustDirectoryLock(path).withLock { held ->
            held.ensureHeld()
            assertEquals(key, lockKey(path))
            assertFalse(Files.exists(expired))
            val marker = Files.newDirectoryStream(path).use { it.single() }
            assertTrue(ProjectTrustStage.matches(marker.fileName.toString()))
        }
        assertFalse(Files.exists(path))
    }

    @Test
    fun aPausedReclaimerCannotDeleteAFreshReplacement() = fixture { _, agentDir, _ ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        var replacement: Any? = null
        val lock = JvmTrustDirectoryLock(path, waitMs = 100, duringReclaim = {
            Files.delete(path)
            Files.createDirectory(path)
            replacement = lockKey(path)
        })
        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            lock.withLock { error("A live replacement must stay locked") }
        }
        assertTrue(Files.isDirectory(path, NOFOLLOW_LINKS))
        assertEquals(replacement, lockKey(path))
        assertTrue(Files.newDirectoryStream(path).use { it.none() })
        Files.delete(path)
    }

    @Test
    fun changedReservationIsLeftInPlaceEvenWhenDirectoryMtimeDoesNotChange() = fixture { _, agentDir, _ ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val marker = Files.createFile(path.resolve(ProjectTrustStage.RESERVATION))
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        val lock = JvmTrustDirectoryLock(path, waitMs = 100, duringReclaim = {
            Files.writeString(marker, "other")
        })
        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            lock.withLock { error("A changed reservation cannot be reclaimed") }
        }
        assertEquals("other", Files.readString(marker))
    }

    @Test
    fun recoveryOnlyAdoptsAnEmptyReservation() = fixture { _, agentDir, cwd ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val marker = Files.writeString(path.resolve(ProjectTrustStage.RESERVATION), "other")
        val past = FileTime.fromMillis(System.currentTimeMillis() - 11_000)
        Files.setLastModifiedTime(path, past)
        val store = JvmProjectTrustStore(agentDir)
        assertFails { store.set(cwd, true) }
        assertEquals("other", Files.readString(marker))
        Files.writeString(marker, "")
        Files.setLastModifiedTime(path, past)
        store.set(cwd, false)
        assertEquals(false, store.get(cwd))
        assertFalse(Files.exists(path))
    }

    @Test
    fun swappedReservationIsRetriedBeforeTheStoreIsRead() = fixture { _, agentDir, _ ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val claim = path.resolve(ProjectTrustStage.RESERVATION)
        val retired = agentDir.resolve("retired")
        val key = lockKey(path)
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        var attempts = 0
        val lock = JvmTrustDirectoryLock(path, duringTransfer = {
            if (++attempts == 1) {
                Files.move(claim, retired)
                Files.createFile(claim)
            }
        })
        lock.withLock(writing = true) { held ->
            assertEquals(2, attempts)
            assertEquals(key, lockKey(path))
            held.ensureHeld()
        }
        assertTrue(Files.exists(retired))
        assertFalse(Files.exists(path))
    }

    @Test
    fun lastContenderReusesTheEmptyLockAfterTheWinnerCommits() = fixture { _, agentDir, cwd ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val winner = path.resolve(ProjectTrustStage.createName())
        val trust = agentDir.resolve("trust.json")
        val key = lockKey(path)
        val past = FileTime.fromMillis(System.currentTimeMillis() - 11_000)
        Files.setLastModifiedTime(path, past)
        var attempts = 0
        val lock = JvmTrustDirectoryLock(path, duringReclaim = {
            // A competitor placed its stage after we observed an empty stale lock.
            Files.writeString(winner, encodeProjectTrustStore(mapOf(cwd.toString() to false)))
            Files.setLastModifiedTime(path, past)
        }, duringTransfer = {
            if (++attempts == 1) {
                Files.move(winner, trust, ATOMIC_MOVE)
                assertFailsWith<java.nio.file.DirectoryNotEmptyException> { Files.delete(path) }
            }
        })
        lock.withLock(writing = true) { held ->
            assertEquals(2, attempts)
            assertEquals(key, lockKey(path))
            assertEquals(false, decodeProjectTrustStore(Files.readString(trust))[cwd.toString()])
            held.ensureHeld()
        }
        assertFalse(Files.exists(path))
    }

    @Test
    fun abandoningAClaimNeverAdoptsAReplacementDirectory() = fixture { _, agentDir, _ ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val claim = path.resolve(ProjectTrustStage.RESERVATION)
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        var replacement: Any? = null
        val lock = JvmTrustDirectoryLock(path, waitMs = 100, duringTransfer = {
            Files.move(path, agentDir.resolve("retired"))
            Files.createDirectory(path)
            Files.createFile(claim)
            replacement = lockKey(path)
        })
        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            lock.withLock { error("A fresh successor still owns this lock") }
        }
        assertTrue(Files.exists(claim, NOFOLLOW_LINKS))
        assertEquals(replacement, lockKey(path))
    }

    @Test
    fun aTransferredNonEmptyClaimIsNeverUsedOrUnlinked() = fixture { _, agentDir, _ ->
        val path = Files.createDirectory(agentDir.resolve("trust.json.lock"))
        val claim = path.resolve(ProjectTrustStage.RESERVATION)
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 11_000))
        val lock = JvmTrustDirectoryLock(path, waitMs = 100, duringTransfer = {
            Files.writeString(claim, "foreign")
        })
        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            lock.withLock { error("A non-empty reservation cannot be used") }
        }
        val remaining = Files.newDirectoryStream(path).use { it.single() }
        assertEquals("foreign", Files.readString(remaining))
    }

    @Test
    fun readsDoNotLeaveStageFilesInsideTheLock() = fixture { _, agentDir, cwd ->
        val store = JvmProjectTrustStore(agentDir)
        store.set(cwd, true)
        assertEquals(true, store.get(cwd))
        assertFalse(Files.exists(agentDir.resolve("trust.json.lock")))
        Files.newDirectoryStream(agentDir).use { stream ->
            assertTrue(stream.none { ProjectTrustStage.matches(it.fileName.toString()) || it.fileName.toString().startsWith(".trust-") })
        }
    }

    private fun lockKey(lockPath: Path): Any? =
        Files.readAttributes(lockPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
}
