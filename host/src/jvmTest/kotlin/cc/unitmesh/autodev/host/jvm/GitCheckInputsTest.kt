package cc.unitmesh.autodev.host.jvm

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Comparator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GitCheckInputsTest {
    private lateinit var workspace: Path
    private lateinit var repository: Path

    @BeforeTest
    fun setUp() {
        workspace = Files.createTempDirectory("autodev-git-check").toRealPath()
        repository = Files.createDirectory(workspace.resolve("repo"))
        git("init", "--quiet", "-b", "main")
        git("config", "user.email", "fixture@example.test")
        git("config", "user.name", "Fixture")
        git("config", "commit.gpgsign", "false")
        git("config", "core.autocrlf", "false")
    }

    @AfterTest
    fun tearDown() {
        Files.walk(workspace).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun git(vararg arguments: String, directory: Path = repository): String {
        val command = listOf("git", "-C", directory.toString()) + arguments
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.use { it.readAllBytes() }.toString(StandardCharsets.UTF_8)
        val exit = process.waitFor()
        check(exit == 0) { "git ${arguments.joinToString(" ")} failed: $output" }
        return output
    }

    private fun write(relative: String, contents: String) {
        val path = repository.resolve(relative)
        Files.createDirectories(path.parent)
        Files.writeString(path, contents)
    }

    private fun commitAll(message: String) {
        git("add", "-A")
        git("commit", "--quiet", "-m", message)
    }

    @Test
    fun observesDiskFilesAndCommits() {
        write("alpha.txt", "alpha\n")
        write("directory with space/two words.txt", "two\n")
        commitAll("first")
        val first = GitCheckInputs.observe(repository)
        assertEquals(first.commit, git("rev-parse", "HEAD").trim())
        assertEquals(2, first.files)
        assertTrue(first.changed.isEmpty(), "A clean tree has no changes: ${first.changed}")

        write("alpha.txt", "alpha changed\n")
        val modified = GitCheckInputs.observe(repository)
        assertEquals(listOf("alpha.txt"), modified.changed)
        assertEquals(first.commit, modified.commit)
        assertNotEquals(first.sha256, modified.sha256)

        commitAll("second")
        val committed = GitCheckInputs.observe(repository)
        assertNotEquals(modified.commit, committed.commit)
        assertNotEquals(modified.sha256, committed.sha256)
        assertTrue(committed.changed.isEmpty())
    }

    @Test
    fun reportsDeletionAndUntrackedButIgnoresExcludedFiles() {
        write(".gitignore", "*.log\n")
        write("kept.txt", "kept\n")
        write("removed.txt", "removed\n")
        commitAll("first")
        Files.delete(repository.resolve("removed.txt"))
        write("new file.txt", "new\n")
        write("debug.log", "ignored\n")

        val version = GitCheckInputs.observe(repository)
        assertEquals(listOf("new file.txt", "removed.txt"), version.changed)
        assertEquals(3, version.files)

        write("debug.log", "changed ignored content\n")
        assertEquals(version.sha256, GitCheckInputs.observe(repository).sha256)
    }

    @Test
    fun removedParentsAndStagedFilesUseActualBytes() {
        write("nested/removed.txt", "removed")
        write("tracked", "original")
        commitAll("first")
        Files.delete(repository.resolve("nested/removed.txt"))
        Files.delete(repository.resolve("nested"))
        write("tracked", "staged")
        git("add", "tracked")
        val staged = GitCheckInputs.observe(repository)
        write("tracked", "on disk")
        write("a\\b.txt", "literal backslash")
        val copy = workspace.resolve("snapshot")
        val version = GitCheckInputs.copy(repository, copy)
        assertNotEquals(staged.sha256, version.sha256)
        assertEquals(listOf("a\\b.txt", "nested/removed.txt", "tracked"), version.changed)
        assertEquals("on disk", Files.readString(copy.resolve("tracked")))
        assertEquals("literal backslash", Files.readString(copy.resolve("a\\b.txt")))
        assertEquals(version, GitCheckInputs.observe(repository))
    }

    @Test
    fun tracksExecutableBit() {
        write("script.sh", "#!/bin/sh\necho hi\n")
        commitAll("first")
        val plain = GitCheckInputs.observe(repository)
        val script = repository.resolve("script.sh")
        val permissions = Files.getPosixFilePermissions(script).toMutableSet()
        permissions += PosixFilePermission.OWNER_EXECUTE
        Files.setPosixFilePermissions(script, permissions)
        val executable = GitCheckInputs.observe(repository)
        assertNotEquals(plain.sha256, executable.sha256)
        assertEquals(listOf("script.sh"), executable.changed)
    }

    @Test
    fun rejectsSymbolicLinksAndNestedRepositories() {
        write("a.txt", "a\n")
        commitAll("first")
        val link = repository.resolve("link.txt")
        Files.createSymbolicLink(link, repository.resolve("a.txt"))
        git("add", "link.txt")
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.observe(repository) }
        git("rm", "--cached", "--quiet", "link.txt")
        Files.delete(link)

        val nested = repository.resolve("nested")
        Files.createDirectory(nested)
        git("init", "--quiet", directory = nested)
        write("nested/inside.txt", "inside\n")
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.observe(repository) }
        Files.delete(nested.resolve("inside.txt"))
        Files.walk(nested.resolve(".git")).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
        Files.delete(nested)
    }

    @Test
    fun rejectsSymbolicLinkParentPath() {
        write("real/b.txt", "b\n")
        commitAll("first")
        // Keep the tracked file in a real directory, then replace its parent with a link.
        Files.delete(repository.resolve("real/b.txt"))
        Files.delete(repository.resolve("real"))
        val outside = Files.createDirectory(workspace.resolve("outside"))
        Files.writeString(outside.resolve("b.txt"), "outside\n")
        Files.createSymbolicLink(repository.resolve("real"), outside)
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.observe(repository) }
    }

    @Test
    fun rejectsNonRootAndMissingPaths() {
        write("a.txt", "a\n")
        commitAll("first")
        val subdirectory = Files.createDirectory(repository.resolve("sub"))
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.observe(subdirectory) }
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.observe(workspace.resolve("missing")) }
    }

    @Test
    fun copyHashesWrittenBytesAndIgnoresLaterSourceChanges() {
        write("keep.txt", "keep\n")
        write("dir with space/file name.txt", "spaced\n")
        commitAll("first")
        write("untracked.txt", "untracked\n")

        val destination = workspace.resolve("copy-out")
        val copied = GitCheckInputs.copy(repository, destination)
        assertEquals(copied.sha256, GitCheckInputs.observe(repository).sha256)
        assertEquals("keep\n", Files.readString(destination.resolve("keep.txt")))
        assertEquals("spaced\n", Files.readString(destination.resolve("dir with space/file name.txt")))
        assertEquals("untracked\n", Files.readString(destination.resolve("untracked.txt")))

        write("keep.txt", "mutated after copy\n")
        // The copy keeps the version of the bytes that were written, not the mutated working tree.
        assertNotEquals(copied.sha256, GitCheckInputs.observe(repository).sha256)
        assertEquals("keep\n", Files.readString(destination.resolve("keep.txt")))
    }

    @Test
    fun copyRequiresAbsentOrEmptyDestinationOutsideTheWorkingTree() {
        write("a.txt", "a\n")
        commitAll("first")
        val inside = repository.resolve("copied")
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.copy(repository, inside) }

        val occupied = Files.createDirectory(workspace.resolve("occupied"))
        Files.writeString(occupied.resolve("existing.txt"), "existing\n")
        assertFailsWith<IllegalArgumentException> { GitCheckInputs.copy(repository, occupied) }

        val empty = Files.createDirectory(workspace.resolve("empty"))
        val version = GitCheckInputs.copy(repository, empty)
        assertEquals(1, version.files)
        assertTrue(Files.exists(empty.resolve("a.txt"), NOFOLLOW_LINKS))
    }
}
