package cc.unitmesh.autodev.storage.sqlite

import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Child process used to prove two JVMs cannot own the same SQLite session lease. */
object LeaseContender {
    @JvmStatic
    fun main(args: Array<String>) {
        val path = Path.of(args[0])
        val sessionId = args[1]
        val owner = args[2]
        val holdMillis = args[3].toLong()
        SqliteDurableStore.open(path).use { store ->
            runBlocking {
                val lease = store.acquire(sessionId, owner, 30_000)
                println("ACQUIRED ${lease.token.value}")
                System.out.flush()
                Thread.sleep(holdMillis)
                lease.release()
            }
        }
    }
}
