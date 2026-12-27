package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.host.Attempt
import cc.unitmesh.autodev.host.ExecutionHost
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JVM shutdown hook for one offline CLI command host.
 * SIGINT starts JVM shutdown without aborting the active attempt, so this
 * stops only that host, waits a bounded time for cooperative abort, then closes.
 */
internal class OfflineCommandShutdown(
    private val host: ExecutionHost,
    private val timeoutMs: Long = 2_000,
) {
    private val hook = Thread({ halt() }, "autodev-offline-command")
    private val installed = AtomicBoolean(false)
    private val finishing = Any()

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        try {
            Runtime.getRuntime().addShutdownHook(hook)
        } catch (_: IllegalStateException) {
            installed.set(false)
        }
    }

    fun release() {
        try {
            if (!finish()) host.close()
        } finally {
            uninstall()
        }
    }

    fun halt() {
        // A foreign callback or disposer can block. Do not hold JVM shutdown indefinitely.
        val worker = Thread({ finish() }, "autodev-offline-dispose").apply {
            isDaemon = true
            start()
        }
        try {
            worker.join(timeoutMs.coerceAtLeast(1))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun finish(): Boolean {
        synchronized(finishing) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            var stopped: Attempt? = null
            while (true) {
                val expected = host.attempts.value
                if (expected != null) {
                    if (expected.sessionId == host.binding.sessionId && stopped != expected) {
                        runBlocking { host.stop(expected) }
                        stopped = expected
                    }
                } else if (closeNow()) {
                    return true
                }
                if (System.nanoTime() >= deadline) return closeNow()
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return closeNow()
                }
            }
        }
    }

    private fun closeNow(): Boolean = try {
        host.close()
        true
    } catch (_: IllegalStateException) {
        false
    }

    private fun uninstall() {
        if (!installed.compareAndSet(true, false)) return
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // Shutdown already started; the hook is running or has run.
        }
    }
}
