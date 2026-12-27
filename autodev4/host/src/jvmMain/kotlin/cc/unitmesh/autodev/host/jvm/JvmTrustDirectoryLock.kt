package cc.unitmesh.autodev.host.jvm

import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val TRUST_LOCK_STALE_MS = 10_000L
internal const val TRUST_LOCK_UPDATE_MS = 5_000L
private const val TRUST_LOCK_WAIT_MS = 1_000L
private const val TRUST_LOCK_RETRY_MS = 10L

/**
 * Directory lock compatible with Node proper-lockfile mkdir locks.
 * Live holders refresh mtime only after confirming identity and mtime.
 * On SecureDirectoryStream filesystems the opened directory is updated so a
 * replaced path cannot receive the refresh. Path fallback rechecks identity
 * before and after setTimes; a replacement inside that window can still touch
 * a foreign mtime. Missing locks during reclaim are retried until waitMs.
 */
internal class JvmTrustDirectoryLock(
    private val lockPath: Path,
    private val staleMs: Long = TRUST_LOCK_STALE_MS,
    private val updateMs: Long = TRUST_LOCK_UPDATE_MS,
    private val waitMs: Long = TRUST_LOCK_WAIT_MS,
    private val retryMs: Long = TRUST_LOCK_RETRY_MS,
    private val beforeSetTimes: (() -> Unit)? = null,
    private val duringReclaim: (() -> Unit)? = null,
) {
    init {
        require(staleMs > 0L && updateMs > 0L && updateMs <= staleMs / 2 && waitMs > 0L && retryMs > 0L)
    }

    fun <T> withLock(block: (Held) -> T): T {
        val held = acquire()
        try {
            val result = block(held)
            held.ensureHeld()
            return result
        } finally {
            held.close()
        }
    }

    private fun acquire(): Held {
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        while (true) {
            try {
                Files.createDirectory(lockPath)
                snapshot()?.let { return Held(it) }
            } catch (busy: FileAlreadyExistsException) {
                try {
                    if (isLockDirectory()) reclaimStale()
                    else if (!Files.notExists(lockPath, NOFOLLOW_LINKS)) throw busy
                } catch (_: NoSuchFileException) {
                    // A cooperating owner released the directory while we were inspecting it.
                }
            }
            if (System.nanoTime() - deadline >= 0) throw FileAlreadyExistsException(lockPath.toString())
            sleep(retryMs)
        }
    }

    private fun isLockDirectory(): Boolean =
        Files.isDirectory(lockPath, NOFOLLOW_LINKS) && !Files.isSymbolicLink(lockPath)

    private fun reclaimStale() {
        val first = snapshot() ?: return
        if (!isStale(first)) return
        duringReclaim?.invoke()
        requireEmptyLockDirectory()
        val second = snapshot() ?: return
        if (second != first || !isStale(second)) return
        requireEmptyLockDirectory()
        try {
            Files.delete(lockPath)
        } catch (notEmpty: DirectoryNotEmptyException) {
            throw FileAlreadyExistsException(lockPath.toString(), null, notEmpty.message)
        }
    }

    private fun requireEmptyLockDirectory() {
        if (!isLockDirectory() || !isEmptyDirectory()) {
            if (Files.notExists(lockPath, NOFOLLOW_LINKS)) throw NoSuchFileException(lockPath.toString())
            throw FileAlreadyExistsException(lockPath.toString())
        }
    }

    private fun isEmptyDirectory(): Boolean =
        Files.newDirectoryStream(lockPath).use { stream -> !stream.iterator().hasNext() }

    private fun snapshot(): LockSnapshot? {
        if (!isLockDirectory()) return null
        val attrs = try {
            Files.readAttributes(lockPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        return snapshotOf(attrs)
    }

    private fun snapshotOf(attrs: BasicFileAttributes): LockSnapshot? {
        if (!attrs.isDirectory) return null
        return LockSnapshot(attrs.fileKey(), attrs.creationTime(), attrs.lastModifiedTime())
    }

    private fun isStale(snapshot: LockSnapshot): Boolean =
        snapshot.modified.toMillis() < System.currentTimeMillis() - staleMs

    private fun sleep(delayMs: Long) {
        try {
            Thread.sleep(delayMs)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    internal inner class Held(initial: LockSnapshot) {
        private var owned = initial
        private var lost = false
        private var closed = false

        // The usual short read/write schedules just a delay. No private thread per operation.
        private val heartbeat = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            while (isActive) {
                delay(updateMs)
                synchronized(this@Held) {
                    if (closed) return@launch
                    try {
                        prepareCommit()
                    } catch (_: Exception) {
                        lost = true
                        return@launch
                    }
                }
            }
        }

        @Synchronized
        fun ensureHeld() {
            check(!closed && !lost && snapshot() == owned && !isStale(owned)) { "Trust store lock was lost" }
        }

        @Synchronized
        fun prepareCommit() {
            check(!closed && !lost) { "Trust store lock was lost" }
            val refreshed = refreshOwned()
            check(refreshed != null && refreshed.sameLock(owned)) { "Trust store lock was replaced" }
            owned = refreshed
        }

        @Synchronized
        fun close() {
            closed = true
            heartbeat.cancel()
            if (!lost && snapshot() == owned) {
                try {
                    Files.delete(lockPath)
                } catch (_: NoSuchFileException) {
                    // A stale lock may already have been reclaimed.
                }
            }
        }

        private fun refreshOwned(): LockSnapshot? {
            if (!isLockDirectory()) return null
            return try {
                Files.newDirectoryStream(lockPath).use { stream ->
                    val secure = stream as? SecureDirectoryStream<Path>
                    val view = secure?.getFileAttributeView(BasicFileAttributeView::class.java)
                    if (view != null) refreshSecure(view) else refreshByPath()
                }
            } catch (_: NoSuchFileException) {
                null
            }
        }

        private fun refreshSecure(view: BasicFileAttributeView): LockSnapshot? {
            val current = snapshotOf(view.readAttributes()) ?: return null
            checkOwned(current)
            beforeSetTimes?.invoke()
            view.setTimes(nowTime(), null, null)
            val refreshed = snapshotOf(view.readAttributes()) ?: return null
            val path = snapshot()
            check(path != null && path.sameLock(owned) && path.modified == refreshed.modified) {
                "Trust store lock was replaced"
            }
            return refreshed
        }

        private fun refreshByPath(): LockSnapshot? {
            // Path fallback cannot pin the inode. Recheck immediately before and after setTimes.
            val current = snapshot() ?: return null
            checkOwned(current)
            beforeSetTimes?.invoke()
            val pre = snapshot() ?: return null
            checkOwned(pre)
            val view = Files.getFileAttributeView(lockPath, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                ?: return null
            view.setTimes(nowTime(), null, null)
            val refreshed = snapshot() ?: return null
            check(refreshed.sameLock(owned)) { "Trust store lock was replaced" }
            return refreshed
        }

        private fun checkOwned(current: LockSnapshot) {
            check(current == owned && !isStale(current)) { "Trust store lock was lost" }
        }

        private fun nowTime(): FileTime = FileTime.fromMillis(System.currentTimeMillis())
    }
    internal data class LockSnapshot(val fileKey: Any?, val created: FileTime, val modified: FileTime) {
        fun sameLock(other: LockSnapshot): Boolean = fileKey == other.fileKey && created == other.created
    }
}
