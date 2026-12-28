package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.resources.ProjectContextFs
import cc.unitmesh.autodev.coding.resources.ProjectContextStat
import cc.unitmesh.autodev.coding.resources.ProjectTrust
import cc.unitmesh.autodev.coding.resources.ProjectTrustStore
import cc.unitmesh.autodev.coding.resources.ProjectTrustStoreEntry
import cc.unitmesh.autodev.coding.resources.ProjectTrustUpdate
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

private const val TRUST_STORE_MAX_BYTES = 1024 * 1024
private const val TRUST_LOCK_ATTEMPTS = 400

/**
 * Optional JVM host store for agentDir/trust.json.
 * Decision lookup, parent inheritance, and deny-first matching stay in [ProjectTrust].
 * Path canonicalization uses real paths so parent and symlink aliases are not
 * forced through a workspace-scoped [JvmWorkspace] root.
 */
class JvmProjectTrustStore(
    agentDir: Path,
    homeDir: Path? = null,
) {
    private val agentDir = agentDir.toAbsolutePath().normalize()
    private val trustPath = this.agentDir.resolve("trust.json")
    private val lockPath = this.agentDir.resolve("trust.json.lock")
    private val homeDir = homeDir?.toAbsolutePath()?.normalize()?.toString()
    private val paths = JvmProjectContextPaths(this.agentDir)
    private val trust = ProjectTrust(JvmTrustFs, paths, this.homeDir)

    fun get(cwd: Path): Boolean? = getEntry(cwd)?.decision

    fun getEntry(cwd: Path): ProjectTrustStoreEntry? {
        if (Files.notExists(agentDir)) return null
        return withStoreLock { readStore().getEntry(pathOf(cwd)) }
    }

    fun set(cwd: Path, decision: Boolean?) {
        setMany(listOf(cwd to decision))
    }

    fun setMany(updates: List<Pair<Path, Boolean?>>) {
        if (updates.isEmpty()) return
        withStoreLock {
            val store = readStore()
            store.setMany(updates.map { (path, decision) -> ProjectTrustUpdate(pathOf(path), decision) })
            writeStore(store.encode())
        }
    }

    fun hasTrustRequiringProjectResources(cwd: Path): Boolean =
        trust.hasTrustRequiringProjectResources(pathOf(cwd))

    private fun pathOf(path: Path): String = path.toAbsolutePath().normalize().toString()

    private fun readStore(): ProjectTrustStore {
        val store = ProjectTrustStore(trust)
        store.load(readRaw(), trustPath.toString())
        return store
    }

    private fun readRaw(): String? {
        if (Files.notExists(trustPath, NOFOLLOW_LINKS)) return null
        require(!Files.isSymbolicLink(trustPath) && Files.isRegularFile(trustPath, NOFOLLOW_LINKS)) {
            "Trust store must be a regular file"
        }
        val data = FileChannel.open(trustPath, READ, NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            require(size in 0..TRUST_STORE_MAX_BYTES.toLong()) { "Trust store exceeds the configured limit" }
            val bytes = ByteArray(size.toInt())
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                require(channel.read(buffer) >= 0) { "Trust store changed while reading" }
            }
            require(channel.size() == size) { "Trust store changed while reading" }
            bytes
        }
        require(0.toByte() !in data) { "Binary trust store cannot be read as text" }
        return data.decodeToString(throwOnInvalidSequence = true)
    }

    private fun writeStore(encoded: String) {
        Files.createDirectories(agentDir)
        require(Files.isDirectory(agentDir)) { "Trust store directory must be a directory" }
        require(Files.notExists(trustPath, NOFOLLOW_LINKS) || Files.isRegularFile(trustPath, NOFOLLOW_LINKS)) {
            "Trust store must be a regular file"
        }
        val bytes = encoded.encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= TRUST_STORE_MAX_BYTES) { "Trust store exceeds the configured limit" }
        val temp = Files.createTempFile(agentDir, ".trust-", ".part")
        try {
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(bytes)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            Files.move(temp, trustPath, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun <T> withStoreLock(block: () -> T): T {
        Files.createDirectories(agentDir)
        // Node's proper-lockfile uses mkdir. Never unlink a lock acquired by another writer.
        repeat(TRUST_LOCK_ATTEMPTS) { attempt ->
            try {
                Files.createDirectory(lockPath)
            } catch (busy: FileAlreadyExistsException) {
                // The owner can release the lock between mkdir and this check. Retry instead of failing closed.
                if (attempt == TRUST_LOCK_ATTEMPTS - 1) throw busy
                Thread.sleep(10)
                return@repeat
            }
            val owner = lockPath.resolve("owner")
            val token = UUID.randomUUID().toString()
            var published = false
            try {
                Files.writeString(owner, token)
                published = true
                return block()
            } finally {
                // A failed owner write never published this lock, so release the directory we created.
                val recorded = if (!published) null else runCatching {
                    if (Files.isRegularFile(owner, NOFOLLOW_LINKS)) Files.readString(owner) else null
                }.getOrNull()
                if (!published || recorded == token) {
                    Files.deleteIfExists(owner)
                    Files.deleteIfExists(lockPath)
                }
            }
        }
        error("Trust store remained locked")
    }
}

/** Real-path trust FS. Missing targets keep the resolved path, matching Pi canonicalize. */
private object JvmTrustFs : ProjectContextFs {
    override fun exists(path: String): Boolean {
        val target = Path.of(path)
        return try {
            when {
                Files.exists(target) -> true
                Files.notExists(target) -> false
                else -> true
            }
        } catch (_: Exception) {
            true
        }
    }

    override fun read(path: String): String = error("Trust probes do not read $path")

    override fun realpath(path: String): String {
        val target = Path.of(path)
        return try {
            target.toRealPath().toString()
        } catch (_: Exception) {
            target.toAbsolutePath().normalize().toString()
        }
    }

    override fun stat(path: String): ProjectContextStat? {
        val target = Path.of(path)
        return try {
            when {
                Files.isRegularFile(target) -> ProjectContextStat(file = true, directory = false)
                Files.isDirectory(target) -> ProjectContextStat(file = false, directory = true)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
