package cc.unitmesh.autodev.coding.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Reserve all aliases together, in registration order. Only the host knows path equivalence. */
class FileMutationQueue {
    private val lock = Mutex()
    private val tails = mutableMapOf<String, CompletableDeferred<Unit>>()

    suspend fun <T> withPaths(paths: Collection<String>, action: suspend () -> T): T {
        val keys = paths.toSet()
        require(keys.isNotEmpty()) { "Expected at least one file path" }
        val done = CompletableDeferred<Unit>()
        val previous = lock.withLock { keys.mapNotNull { tails.put(it, done) }.distinct() }
        try {
            // A cancelled waiter must not let its successors overtake a still-running writer.
            withContext(NonCancellable) { previous.forEach { it.await() } }
            currentCoroutineContext().ensureActive()
            return action()
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    for (key in keys) if (tails[key] === done) tails.remove(key)
                }
                done.complete(Unit)
            }
        }
    }
}
