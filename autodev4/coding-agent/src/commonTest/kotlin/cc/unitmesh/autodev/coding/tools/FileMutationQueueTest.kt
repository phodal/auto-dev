package cc.unitmesh.autodev.coding.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FileMutationQueueTest {
    @Test fun overlappingReservationsSurviveCancellationAndFailure() = runTest {
        val queue = FileMutationQueue()
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val first = launch {
            assertFailsWith<IllegalStateException> {
                queue.withPaths(listOf("a", "a")) {
                    order.add("first")
                    release.await()
                    error("failed")
                }
            }
        }
        val waiting = launch { queue.withPaths(listOf("a", "b")) { order.add("cancelled") } }
        val last = launch { queue.withPaths(listOf("b")) { order.add("last") } }
        yield()
        waiting.cancel()
        queue.withPaths(listOf("c")) { order.add("independent") }
        yield()
        assertEquals(listOf("first", "independent"), order)
        release.complete(Unit)
        first.join()
        last.join()
        assertEquals(listOf("first", "independent", "last"), order)
    }
}
