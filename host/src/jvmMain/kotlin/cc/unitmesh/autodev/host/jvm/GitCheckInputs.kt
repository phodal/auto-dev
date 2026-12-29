package cc.unitmesh.autodev.host.jvm

import kotlinx.serialization.Serializable
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The digest identifies HEAD and the actual files, including uncommitted and non-ignored untracked bytes. */
@Serializable
data class ArtifactVersion(val commit: String, val sha256: String, val files: Int, val changed: List<String>)

internal object GitCheckInputs {
    fun observe(root: Path): ArtifactVersion = capture(root, null)
    fun copy(root: Path, destination: Path): ArtifactVersion = capture(root, destination)

    private fun capture(root: Path, destination: Path?): ArtifactVersion {
        require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "Missing repository root" }
        val worktree = root.toRealPath()
        require(Files.exists(worktree.resolve(".git"), NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(worktree.resolve(".git"))) { "Expected a Git repository root" }
        val commit = git(worktree, "rev-parse", "--verify", "HEAD^{commit}").trimEnd()
        require(commit.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}"))) { "Invalid HEAD commit" }
        val target = destination?.let { emptyDestination(worktree, it) }
        // Compare with raw HEAD blobs. `git diff` may invoke configured filters and miss assume-unchanged files.
        val baseline = git(worktree, "ls-tree", "-rz", commit).records().associate { line ->
            val (mode, type, hash) = line.substringBefore('\t').split(' ')
            require(type == "blob") { "Nested repositories are not supported" }
            line.substringAfter('\t') to (mode to hash)
        }.toMutableMap()
        val paths = git(worktree, "ls-files", "-z", "--cached", "--others", "--exclude-standard").records().sorted()
        val digest = MessageDigest.getInstance("SHA-256")
        digest.segment("autodev-artifact-v1")
        digest.segment(commit)
        val changed = mutableListOf<String>()
        var files = 0
        for ((index, name) in paths.withIndex()) {
            require(index == 0 || paths[index - 1] != name) { "Unmerged index entry" }
            val path = checkedFile(worktree, name) ?: continue
            val executable = Files.isExecutable(path)
            val mode = if (executable) "100755" else "100644"
            val size = Files.size(path)
            val blob = MessageDigest.getInstance(if (commit.length == 40) "SHA-1" else "SHA-256")
            blob.update("blob $size\u0000".encodeToByteArray())
            digest.segment(name)
            digest.segment(mode)
            digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(size).array())
            val copy = target?.resolve(name)
            if (copy != null) Files.createDirectories(copy.parent)
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                // Hash exactly the stream delivered to the isolated copy, without retaining repository contents.
                val source = DigestInputStream(DigestInputStream(input, blob), digest)
                val output = if (copy == null) OutputStream.nullOutputStream() else Files.newOutputStream(copy, CREATE_NEW)
                val count = output.use { source.transferTo(it) }
                check(count == size) { "Check input changed during capture" }
            }
            if (copy != null && Files.isExecutable(copy) != executable) {
                val permissions = Files.getPosixFilePermissions(copy).toMutableSet()
                if (executable) permissions.add(OWNER_EXECUTE) else permissions.remove(OWNER_EXECUTE)
                Files.setPosixFilePermissions(copy, permissions)
                check(Files.isExecutable(copy) == executable) { "Cannot reproduce input mode" }
            }
            if (baseline.remove(name) != (mode to blob.digest().toHexString())) changed.add(name)
            files++
        }
        return ArtifactVersion(commit, digest.digest().toHexString(), files, (changed + baseline.keys).sorted())
    }

    private fun checkedFile(root: Path, name: String): Path? {
        val parts = name.split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." || it.equals(".git", ignoreCase = true) })
        require(!Path.of(name).isAbsolute && root.resolve(name).normalize().startsWith(root))
        var path = root
        for ((index, part) in parts.withIndex()) {
            path = path.resolve(part)
            if (Files.notExists(path, NOFOLLOW_LINKS)) return null // Tracked deletion, including a removed parent.
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (index == parts.lastIndex) require(attrs.isRegularFile) { "Unsupported check input: $name" }
            else require(attrs.isDirectory && !Files.exists(path.resolve(".git"), NOFOLLOW_LINKS)) {
                "Linked or nested check input: $name"
            }
        }
        return path
    }

    private fun emptyDestination(worktree: Path, destination: Path): Path {
        val absolute = destination.toAbsolutePath().normalize()
        val target = absolute.parent.toRealPath().resolve(absolute.fileName)
        require(!target.startsWith(worktree)) { "Snapshot must be outside the workspace" }
        if (Files.notExists(target, NOFOLLOW_LINKS)) Files.createDirectory(target)
        require(Files.isDirectory(target, NOFOLLOW_LINKS) && Files.list(target).use { it.findAny().isEmpty }) {
            "Expected a private empty snapshot directory"
        }
        return target
    }

    private fun MessageDigest.segment(text: String) {
        val bytes = text.encodeToByteArray()
        update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        update(bytes)
    }

    private fun String.records() = removeSuffix("\u0000").takeIf { it.isNotEmpty() }?.split('\u0000').orEmpty()

    private fun git(root: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "--no-optional-locks", "-c", "core.fsmonitor=false", "-C", root.toString()) + args)
            .redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                environment().keys.removeIf { it.startsWith("GIT_") }
                environment()["GIT_TERMINAL_PROMPT"] = "0"
            }.start()
        try {
            process.outputStream.close()
            val read = CompletableFuture.supplyAsync { process.inputStream.use { it.readNBytes(MAX_LIST_BYTES + 1) } }
            val bytes = read.get(60, TimeUnit.SECONDS)
            check(bytes.size <= MAX_LIST_BYTES) { "Git file listing exceeds limit" }
            check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0) { "Git ${args.first()} failed" }
            return bytes.decodeToString(throwOnInvalidSequence = true)
        } finally {
            if (process.isAlive) process.stopTree()
        }
    }

    private const val MAX_LIST_BYTES = 32 * 1024 * 1024
}
