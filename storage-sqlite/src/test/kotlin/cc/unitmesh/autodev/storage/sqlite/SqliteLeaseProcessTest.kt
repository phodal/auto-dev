package cc.unitmesh.autodev.storage.sqlite

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteLeaseProcessTest {
    @Test fun aSecondProcessIsRejectedUntilTheOwnerReleases() = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-proc-")
        val path = dir.resolve("autodev.sqlite")
        try {
            SqliteDurableStore.open(path).use { store ->
                store.acquire("sess1", "parent", 30_000).release()
            }
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val process = ProcessBuilder(
                java, "-cp", System.getProperty("java.class.path"),
                LeaseContender::class.java.name, path.toString(), "sess1", "child", "4000",
            ).redirectErrorStream(true).start()
            try {
                val reader = process.inputStream.bufferedReader()
                var line: String?
                var acquired = false
                val deadline = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < deadline) {
                    line = reader.readLine() ?: break
                    if (line.startsWith("ACQUIRED")) {
                        acquired = true
                        break
                    }
                }
                assertTrue(acquired, "child process did not acquire the lease")
                SqliteDurableStore.open(path).use { store ->
                    assertFailsWith<IllegalStateException> { store.acquire("sess1", "parent", 30_000) }
                }
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                SqliteDurableStore.open(path).use { store ->
                    val lease = store.acquire("sess1", "parent", 30_000)
                    assertEquals(3, lease.token.value)
                    lease.release()
                }
            } finally {
                process.destroyForcibly()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
