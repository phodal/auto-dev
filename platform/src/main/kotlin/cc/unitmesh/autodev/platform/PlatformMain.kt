package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) = runBlocking {
    if (args.firstOrNull() == "cli") {
        platformCli(args.drop(1))
        return@runBlocking
    }
    val options = parsePlatformOptions(args.toList())
    Files.createDirectories(options.dataDir)
    val keyFile = options.dataDir.resolve("secret.key")
    if (!Files.exists(keyFile)) {
        Files.write(keyFile, newToken("key_").toByteArray())
        runCatching {
            Files.setPosixFilePermissions(keyFile, setOf(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            ))
        }
    }
    val store = PlatformStore.open(options.dataDir.resolve("platform.db"))
    val sessions = SqliteDurableStore.open(options.dataDir.resolve("sessions.db"))
    val replicaId = options.replicaId ?: loadReplicaId(options.dataDir)
    val service = PlatformService(
        store, SecretBox(Files.readAllBytes(keyFile)), MachineHub(store, replicaId), options.dataDir,
        options.allowPrivate, options.allowLocalShell, options.allowedRepoRoots,
    )
    val stream = if (options.faux) ModelStream { _, _ ->
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("faux platform reply")))
    } else null
    val runtime = PlatformRuntime(service, sessions, HttpFetch(options.allowPrivate), stream)
    val http = HttpFetch(options.allowPrivate)
    val maintenance = Maintenance(service, runtime, http, options.retention)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch {
        while (true) {
            try {
                runtime.drainOnce()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep draining later inputs after one delivery failure.
            }
            kotlinx.coroutines.delay(250)
        }
    }
    scope.launch { maintenance.run() }
    val server = embeddedServer(CIO, host = options.host, port = options.port) { platformApi(service, runtime) }
    server.start(wait = false)
    println("AUTODEV4_PLATFORM_READY ${server.engine.resolvedConnectors().single().port}")
    System.out.flush()
    Runtime.getRuntime().addShutdownHook(Thread {
        server.stop(500, 3_000)
        runtime.close()
        store.close()
        http.close()
    })
    awaitCancellation()
}

internal data class PlatformOptions(
    val dataDir: Path,
    val host: String,
    val port: Int,
    val allowPrivate: Boolean,
    val faux: Boolean,
    val allowLocalShell: Boolean,
    val allowedRepoRoots: List<Path>,
    val replicaId: String?,
    val retention: RetentionPolicy,
)

internal fun parsePlatformOptions(args: List<String>): PlatformOptions {
    var dataDir = Path.of(System.getProperty("user.home"), ".autodev4", "platform")
    var host = "127.0.0.1"
    var port = 8080
    var allowPrivate = false
    var faux = false
    var allowLocalShell = false
    val allowedRepoRoots = mutableListOf<Path>()
    var replicaId: String? = System.getenv("AUTODEV4_REPLICA_ID")
    var eventTtl = 30L * 24 * 60 * 60 * 1000
    var logTtl = eventTtl
    var artifactTtl = eventTtl
    var retentionDryRun = false
    var retentionEnabled = true
    var index = 0
    while (index < args.size) {
        when (val flag = args[index++]) {
            "--data-dir" -> dataDir = Path.of(args[index++])
            "--host" -> host = args[index++]
            "--port" -> port = args[index++].toInt()
            "--allow-private-network" -> allowPrivate = true
            "--allow-local-shell" -> allowLocalShell = true
            "--allowed-repo-root" -> allowedRepoRoots.add(Path.of(args[index++]))
            "--replica-id" -> replicaId = args[index++]
            "--retention-event-ttl-ms" -> eventTtl = args[index++].toLong()
            "--retention-log-ttl-ms" -> logTtl = args[index++].toLong()
            "--retention-artifact-ttl-ms" -> artifactTtl = args[index++].toLong()
            "--retention-dry-run" -> retentionDryRun = true
            "--disable-retention" -> retentionEnabled = false
            "--faux" -> faux = true
            else -> error("Unknown option $flag")
        }
    }
    return PlatformOptions(
        dataDir, host, port, allowPrivate, faux, allowLocalShell, allowedRepoRoots, replicaId,
        RetentionPolicy(eventTtl, logTtl, artifactTtl, retentionDryRun, retentionEnabled),
    )
}

internal fun loadReplicaId(dataDir: Path): String {
    val file = dataDir.resolve("replica.id")
    if (Files.exists(file)) return Files.readString(file).trim().ifBlank { newId("rpl") }
    val id = newId("rpl")
    Files.writeString(file, id)
    return id
}
