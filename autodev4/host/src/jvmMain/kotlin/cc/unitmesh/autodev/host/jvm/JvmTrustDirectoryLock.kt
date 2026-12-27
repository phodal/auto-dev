package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.resources.ProjectTrustStage
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.locks.LockSupport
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
 *
 * Stale takeover adopts the directory in place. Writers and adopters
 * stage a unique `.autodev-trust-<uuid>.part` file inside this
 * directory so a stale takeover must move that source away first. A paused
 * writer therefore cannot revive the staged bytes after reclaim. Native
 * third-party proper-lockfile cannot rmdir a non-empty stale lock; AutoDev
 * on either host must reclaim that crash residue first.
 */
internal class JvmTrustDirectoryLock(
    private val lockPath: Path,
    private val staleMs: Long = TRUST_LOCK_STALE_MS,
    private val updateMs: Long = TRUST_LOCK_UPDATE_MS,
    private val waitMs: Long = TRUST_LOCK_WAIT_MS,
    private val retryMs: Long = TRUST_LOCK_RETRY_MS,
    private val beforeSetTimes: (() -> Unit)? = null,
    private val duringReclaim: (() -> Unit)? = null,
    private val duringTransfer: (() -> Unit)? = null,
) {
    init {
        require(staleMs > 0L && updateMs > 0L && updateMs <= staleMs / 2 && waitMs > 0L && retryMs > 0L)
    }

    fun <T> withLock(writing: Boolean = false, block: (Held) -> T): T {
        val held = acquire(writing)
        try {
            val result = block(held)
            // ATOMIC_MOVE is the commit point. A later lock loss must not report write failure.
            if (!held.published) held.ensureHeld()
            return result
        } finally {
            try {
                held.close()
            } catch (error: IOException) {
                if (!held.published) throw error
            }
        }
    }

    private fun acquire(writing: Boolean): Held {
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        while (true) {
            try {
                Files.createDirectory(lockPath)
                claim(writing)?.let { return it }
            } catch (busy: FileAlreadyExistsException) {
                try {
                    val observed = Files.readAttributes(lockPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    adoptStale(snapshotOf(observed) ?: throw busy)?.let { return it }
                } catch (_: NoSuchFileException) {
                    // A cooperating owner released the directory while we were inspecting it.
                }
            }
            if (System.nanoTime() - deadline >= 0) throw FileAlreadyExistsException(lockPath.toString())
            sleep(retryMs)
        }
    }

    private fun createStage(path: Path) {
        val permissions = if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else emptyArray()
        Files.createFile(path, *permissions)
    }

    // Occupy the directory before reading trust.json, while it is safe to retry.
    private fun claim(writing: Boolean): Held? {
        val original = snapshot() ?: return null
        if (!writing) return Held(original)
        val stage = lockPath.resolve(ProjectTrustStage.createName())
        try {
            createStage(stage)
        } catch (_: NoSuchFileException) {
            return null
        } catch (failure: IOException) {
            if (snapshot() != original) return null
            Files.deleteIfExists(lockPath)
            throw failure
        }
        // A mkdir owner may have been suspended long enough for another
        // writer to adopt this same inode before our stage existed.
        if (!onlyEntry(stage)) {
            Files.deleteIfExists(stage)
            return null
        }
        return claimed(original, stage)
    }

    private fun claimed(original: LockSnapshot, stage: Path): Held? {
        val owner = snapshot()
        if (owner != null && owner.sameLock(original) && !isStale(owner)) return Held(owner, stage)
        Files.deleteIfExists(stage)
        return null
    }

    private fun isLockDirectory(): Boolean = Files.isDirectory(lockPath, NOFOLLOW_LINKS)

    // Never rmdir a stale path. Even a final stat before rmdir cannot prevent a
    // different process replacing that path between the two operations.
    private fun adoptStale(first: LockSnapshot): Held? {
        if (!isStale(first)) return null
        val previous = try {
            residue()
        } catch (busy: FileAlreadyExistsException) {
            if (snapshot() != first) return null
            throw busy
        }
        if (snapshot() != first) return null
        duringReclaim?.invoke()
        if (snapshot() != first) return null
        if (previous != null) {
            // Rename elects a single revoker. Concurrent unlink calls alone can
            // all succeed on the same stale pathname on some filesystems.
            val revoked = lockPath.resolve(ProjectTrustStage.createName())
            val current = Files.readAttributes(previous.path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!previous.matches(current)) return null
            try {
                Files.move(previous.path, revoked, ATOMIC_MOVE)
            } catch (failure: IOException) {
                // Concurrent renames can report an I/O error other than ENOENT.
                if (snapshot() != first || Files.notExists(previous.path, NOFOLLOW_LINKS)) return null
                throw failure
            }
            val moved = Files.readAttributes(revoked, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (snapshot()?.sameLock(first) != true || !moved.isRegularFile) return null
            if (!previous.matches(moved)) {
                // A concurrent takeover can replace an old claim just before the move.
                if (previous.path.fileName.toString() != ProjectTrustStage.RESERVATION || moved.size() != 0L) return null
            }
            Files.delete(revoked)
        }
        repeat(ProjectTrustStage.RESERVATION_ATTEMPTS) {
            if (snapshot()?.sameLock(first) != true) return null
            reserveGeneration(first)?.let { return it }
            // A delayed loser may be the last participant after the holder
            // committed. Adopt the same empty directory without a stale rmdir.
            if (snapshot()?.sameLock(first) != true || Files.newDirectoryStream(lockPath).use { it.any() }) return null
        }
        return null
    }

    private fun reserveGeneration(first: LockSnapshot): Held? {
        // An exclusive reservation serializes contenders. It is empty and is
        // renamed to a unique generation before any decision is read or written.
        val reservation = lockPath.resolve(ProjectTrustStage.RESERVATION)
        try {
            createStage(reservation)
        } catch (_: FileAlreadyExistsException) {
            return null
        } catch (failure: IOException) {
            if (snapshot()?.sameLock(first) != true) return null
            throw failure
        }
        val created = Files.readAttributes(reservation, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!created.isRegularFile || created.size() != 0L) return null
        val stage = lockPath.resolve(ProjectTrustStage.createName())
        var transferred = false
        try {
            val alone = onlyEntry(reservation)
            duringTransfer?.invoke()
            if (snapshot()?.sameLock(first) != true || !alone) return null
            Files.move(reservation, stage, ATOMIC_MOVE)
            transferred = true
        } catch (failure: IOException) {
            if (snapshot()?.sameLock(first) != true || Files.notExists(reservation, NOFOLLOW_LINKS)) return null
            throw failure
        } finally {
            if (!transferred) discardEmpty(reservation, created)
        }
        val moved = Files.readAttributes(stage, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (snapshot()?.sameLock(first) != true) return null
        if (!moved.isRegularFile || moved.size() != 0L) return null
        if (!sameFile(created, moved)) {
            discardEmpty(stage, moved)
            return null
        }
        return claimed(first, stage)
    }

    private fun sameFile(first: BasicFileAttributes, second: BasicFileAttributes): Boolean =
        first.fileKey() == second.fileKey() && first.creationTime() == second.creationTime()

    private fun discardEmpty(reservation: Path, created: BasicFileAttributes) {
        // A delayed CREATE_NEW may have landed in a replacement directory.
        // Unlink only the zero-byte file we just created, never that directory.
        if (!isLockDirectory()) return
        val current = try {
            Files.readAttributes(reservation, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return
        }
        if (sameFile(created, current) && current.isRegularFile && current.size() == 0L) Files.deleteIfExists(reservation)
    }

    private fun onlyEntry(expected: Path): Boolean =
        Files.newDirectoryStream(lockPath).use { it.singleOrNull() == expected }

    private data class Residue(val path: Path, val fileKey: Any?, val created: FileTime, val size: Long) {
        fun matches(current: BasicFileAttributes): Boolean = current.isRegularFile && current.fileKey() == fileKey &&
            current.creationTime() == created && current.size() == size
    }

    /** Only a single ordinary stage or empty reservation is reclaimable. */
    private fun residue(): Residue? {
        if (!isLockDirectory()) throw NoSuchFileException(lockPath.toString())
        return Files.newDirectoryStream(lockPath).use { stream ->
            val entries = stream.iterator()
            if (!entries.hasNext()) return@use null
            val stage = entries.next()
            val attrs = Files.readAttributes(stage, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (entries.hasNext() || !attrs.isRegularFile ||
                !ProjectTrustStage.canReclaim(stage.fileName.toString(), attrs.size())
            ) throw FileAlreadyExistsException(lockPath.toString())
            Residue(stage, attrs.fileKey(), attrs.creationTime(), attrs.size())
        }
    }

    private fun snapshot(): LockSnapshot? {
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

    internal inner class Held(initial: LockSnapshot, private val stage: Path? = null) {
        private var owned = initial
        private var lost = false
        private var closed = false
        @Volatile
        var published = false
            private set

        // Heartbeat uses a delayed coroutine, not a resident thread per operation.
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
            check(!closed && !lost) { "Trust store lock was lost" }
            checkOwned(snapshot() ?: error("Trust store lock was lost"))
        }

        @Synchronized
        fun prepareCommit() {
            check(!closed && !lost) { "Trust store lock was lost" }
            val refreshed = refreshOwned()
            check(refreshed != null && refreshed.sameLock(owned)) { "Trust store lock was replaced" }
            owned = refreshed
        }

        @Synchronized
        fun publish(write: (Path) -> Unit, move: (Path) -> Unit) {
            val source = checkNotNull(stage)
            ensureHeld()
            write(source)
            prepareCommit()
            move(source)
            published = true
        }

        @Synchronized
        fun close() {
            closed = true
            heartbeat.cancel()
            val current = snapshot() ?: return
            if (!current.sameLock(owned)) return
            if (stage != null && !published && !Files.deleteIfExists(stage)) return
            // Creating and moving a stage changes the directory mtime. For
            // reads we also require the exact timestamp observed or refreshed.
            if (lost || (stage == null && current != owned)) return
            // A losing contender may still be dropping its reservation when
            // the winner commits. Retry rmdir, never delete the other entry.
            repeat(ProjectTrustStage.RELEASE_ATTEMPTS) { attempt ->
                if (snapshot()?.sameLock(owned) != true) return
                try {
                    Files.delete(lockPath)
                    return
                } catch (_: NoSuchFileException) {
                    return
                } catch (_: DirectoryNotEmptyException) {
                    if (attempt + 1 == ProjectTrustStage.RELEASE_ATTEMPTS) return
                    LockSupport.parkNanos(ProjectTrustStage.RELEASE_DELAY_MS * 1_000_000L)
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
            // A losing contender can change mtime by briefly reserving the
            // directory. The unique stage remains proof of this generation.
            val valid = if (stage == null) current == owned
                else current.sameLock(owned) && Files.isRegularFile(stage, NOFOLLOW_LINKS)
            check(valid && !isStale(current)) { "Trust store lock was lost" }
        }

        private fun nowTime(): FileTime = FileTime.fromMillis(System.currentTimeMillis())
    }

    internal data class LockSnapshot(val fileKey: Any?, val created: FileTime, val modified: FileTime) {
        fun sameLock(other: LockSnapshot): Boolean = fileKey == other.fileKey && created == other.created
    }
}
