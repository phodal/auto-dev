package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.durable.SessionLease
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Renew the SQLite lease while this process still owns the session. */
internal fun startLeaseHeartbeat(
    lease: SessionLease,
    ttlMillis: Long,
    onLost: () -> Unit = {},
): AutoCloseable {
    val running = AtomicBoolean(true)
    val worker = thread(name = "autodev-lease-${lease.sessionId}", isDaemon = true) {
        val interval = (ttlMillis / 3).coerceAtLeast(50)
        while (running.get()) {
            try {
                Thread.sleep(interval)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break
            val renewed = runCatching { runBlocking { lease.renew() } }.getOrDefault(false)
            if (!renewed) {
                onLost()
                break
            }
        }
    }
    return AutoCloseable {
        running.set(false)
        worker.interrupt()
    }
}
