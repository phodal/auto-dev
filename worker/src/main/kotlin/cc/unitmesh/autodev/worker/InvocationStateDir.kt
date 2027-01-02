package cc.unitmesh.autodev.worker

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest

/** Default journal directory that does not depend on a writable workspace parent. */
internal fun defaultInvocationStateDir(workspace: Path, kind: String): Path {
    val real = workspace.toRealPath().toString()
    val digest = MessageDigest.getInstance("SHA-256").digest(real.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    return Path.of(System.getProperty("user.home"), ".autodev4", kind, digest)
}

/** Hold exclusive ownership of a SQLite invocation journal for this process. */
internal class InvocationDbLock(stateDir: Path) : AutoCloseable {
    private val channel: FileChannel
    private val lock: FileLock

    init {
        Files.createDirectories(stateDir)
        channel = FileChannel.open(stateDir.resolve("invocations.lock"), CREATE, WRITE)
        val acquired = channel.tryLock()
        if (acquired == null) {
            channel.close()
            error("Invocation database is already owned by another process")
        }
        lock = acquired
    }

    override fun close() {
        runCatching { lock.release() }
        runCatching { channel.close() }
    }
}
