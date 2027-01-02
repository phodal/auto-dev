package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.tools.FileMutationQueue
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.exceedsReadImageLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributeView

/** Trusted workspace boundary shared by the text and search adapters. */
internal class JvmWorkspace(root: Path, private val access: Access = Access.RESOURCE) {
    enum class Access { RESOURCE, FILE, SEARCH }

    private val base = root.toAbsolutePath().normalize()
    val real = root.toRealPath().also { require(Files.isDirectory(it)) }

    // Only exact template names are public. A suffix such as ".local" makes them private again.
    fun isPrivateConfig(part: Path): Boolean {
        val name = part.toString()
        if (!name.startsWith('.')) return false
        return when (val lower = name.lowercase()) {
            ".env.example", ".env.sample", ".env.template" -> false
            else -> lower == ".env" || lower.startsWith(".env.")
        }
    }

    fun resolve(path: String, createParents: Boolean = false): Path {
        val input = Path.of(path)
        require(input.none { it.toString() == ".." }) { "Parent traversal is not allowed" }
        val absolute = base.resolve(input).normalize()
        val relative = when {
            absolute.startsWith(base) -> base.relativize(absolute)
            absolute.startsWith(real) -> real.relativize(absolute)
            else -> throw IllegalArgumentException("Path outside workspace")
        }
        // Check the full tool path before creating even the first missing parent.
        if (access != Access.RESOURCE) {
            require(relative.none(::isPrivateConfig)) { "Cannot access private environment files" }
        }
        if (access == Access.FILE) {
            require(relative.none { it.toString().equals(".git", ignoreCase = true) }) { "Cannot access .git" }
        }
        var current = real
        for ((index, part) in relative.withIndex()) {
            current = current.resolve(part)
            if (access == Access.SEARCH) {
                require(!part.toString().equals(".git", ignoreCase = true)) { "Cannot search .git" }
            }
            require(!Files.isSymbolicLink(current)) { "Symbolic links are not allowed" }
            if (createParents && index < relative.nameCount - 1 && Files.notExists(current, NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(current)
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    require(Files.isDirectory(current, NOFOLLOW_LINKS)) { "Invalid parent directory" }
                }
            }
        }
        return current
    }
}

class JvmFileOperations(
    root: Path, private val maxBytes: Int = 64 * 1024 * 1024
) : FileOperations {
    private val workspace = JvmWorkspace(root, JvmWorkspace.Access.FILE)

    init { require(maxBytes in 1 until Int.MAX_VALUE) }

    private companion object {
        // Keep read/compare/rename serialized across sessions within this host process.
        val writes = FileMutationQueue()
    }

    // One restricted open for both text and binary reads. Text checks stay in readFile.
    private suspend fun loadBytes(target: Path, context: OperationContext): ByteArray {
        context.checkActive()
        require(Files.isRegularFile(target, NOFOLLOW_LINKS)) { "Expected a regular file: $target" }
        val data = FileChannel.open(target, READ, NOFOLLOW_LINKS).use { file ->
            val length = file.size()
            require(length <= maxBytes) { "File exceeds the configured $maxBytes byte limit" }
            val stream = Channels.newInputStream(file)
            require(!exceedsReadImageLimit(length) { count ->
                stream.readNBytes(count).also { file.position(0) }
            }) { "Image exceeds the attachment byte limit" }
            context.checkActive()
            stream.readNBytes(maxBytes + 1).also {
                require(it.size <= maxBytes) { "File exceeds the configured $maxBytes byte limit" }
            }
        }
        context.checkActive()
        return data
    }

    private suspend fun readFile(target: Path, context: OperationContext): String {
        val data = loadBytes(target, context)
        require(0.toByte() !in data) { "Binary data cannot be edited as text" }
        return data.decodeToString(throwOnInvalidSequence = true)
    }

    override suspend fun read(path: String, context: OperationContext) = withContext(Dispatchers.IO) {
        readFile(workspace.resolve(path), context)
    }

    override suspend fun readBytes(path: String, context: OperationContext) = withContext(Dispatchers.IO) {
        loadBytes(workspace.resolve(path), context)
    }

    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
        withContext(Dispatchers.IO) {
            context.checkActive()
            require(path.isNotBlank() && '\u0000' !in content) { "Invalid text file" }
            val bytes = content.encodeToByteArray(throwOnInvalidSequence = true)
            require(bytes.size <= maxBytes) { "File exceeds the configured $maxBytes byte limit" }
            val target = workspace.resolve(path, createParents = expectedContent == null)
            require(target != workspace.real) { "Expected a file path" }
            writes.withPaths(listOf(target.toString())) {
                val existing = Files.exists(target, NOFOLLOW_LINKS)
                require(!existing || Files.isRegularFile(target, NOFOLLOW_LINKS)) { "Expected a regular file" }
                val temp = Files.createTempFile(target.parent, ".autodev-", ".part")
                try {
                    FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { channel ->
                        val data = ByteBuffer.wrap(bytes)
                        while (data.hasRemaining()) {
                            context.checkActive()
                            channel.write(data)
                        }
                        channel.force(true)
                    }
                    if (existing && Files.getFileAttributeView(target, PosixFileAttributeView::class.java) != null) {
                        Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target, NOFOLLOW_LINKS))
                    }
                    check(workspace.resolve(path) == target)
                    if (expectedContent != null) {
                        check(readFile(target, context) == expectedContent) { "File changed during edit: $path" }
                    }
                    context.checkActive()
                    Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
        }
    }
}
