package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.host.Attempt
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.jvm.LocalCodingAgent
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One CLI-owned session graph. Shutdown stops its attempts, then closes hosts and JARs. */
internal interface CliShutdownTarget {
    fun liveHosts(): List<ExecutionHost>
    fun closeForShutdown()
}

internal fun ExecutionHost.cliShutdownTarget(): CliShutdownTarget = SingleHost(this, ::close)

internal fun LocalCodingAgent.cliShutdownTarget(): CliShutdownTarget = SingleHost(runtime, ::close)

private class SingleHost(private val host: ExecutionHost, private val close: () -> Unit) : CliShutdownTarget {
    override fun liveHosts() = listOf(host)
    override fun closeForShutdown() = close()
}

/**
 * JVM shutdown hook for CLI hosts owned by this process.
 * SIGINT/SIGTERM start JVM shutdown without aborting the active attempt, so this
 * stops attached attempts, waits a bounded time for cooperative abort, then closes.
 * Install only from the real CLI main. Embedded callers keep their own lifetime.
 */
internal class CliShutdown(
    host: ExecutionHost? = null,
    private val timeoutMs: Long = 2_000,
) {
    private val hook = Thread({ halt() }, "autodev-command")
    private val installed = AtomicBoolean(false)
    private val finishing = Any()
    private val targets = mutableListOf<CliShutdownTarget>()
    private var halted = false

    init {
        if (host != null) attach(host.cliShutdownTarget())
    }

    fun attach(target: CliShutdownTarget) {
        synchronized(finishing) {
            if (halted) {
                target.closeForShutdown()
                error("CLI is shutting down")
            }
            if (target !in targets) targets.add(target)
        }
    }

    fun hold(target: CliShutdownTarget): AutoCloseable {
        attach(target)
        return AutoCloseable {
            synchronized(finishing) {
                if (targets.remove(target)) target.closeForShutdown()
            }
        }
    }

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
            finish()
        } finally {
            uninstall()
        }
    }

    fun halt() {
        // A foreign callback or disposer can block. Do not hold JVM shutdown indefinitely.
        val worker = Thread({ finish() }, "autodev-dispose").apply {
            isDaemon = true
            start()
        }
        try {
            worker.join(timeoutMs.coerceAtLeast(1))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun finish() {
        synchronized(finishing) {
            halted = true
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val stopped = mutableSetOf<Pair<ExecutionHost, Attempt>>()
            while (targets.isNotEmpty()) {
                // Signal every session before waiting for any individual session to finish.
                for (host in targets.flatMap { it.liveHosts() }) {
                    val expected = host.attempts.value ?: continue
                    if (expected.sessionId == host.binding.sessionId && stopped.add(host to expected)) {
                        runBlocking { host.stop(expected) }
                    }
                }
                for (target in targets.toList()) {
                    if (target.liveHosts().any { it.attempts.value != null }) continue
                    try {
                        target.closeForShutdown()
                        targets.remove(target)
                    } catch (_: IllegalStateException) {
                        // An attempt may have begun between the idle check and close.
                    }
                }
                if (targets.isEmpty() || System.nanoTime() >= deadline) return
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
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
