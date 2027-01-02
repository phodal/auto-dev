package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.session.isValidSessionId
import cc.unitmesh.autodev.gateway.isPersonalSessionId
import cc.unitmesh.autodev.gateway.servePersonalSessions
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.LocalJvmExecutionEnv
import cc.unitmesh.autodev.host.jvm.supervisor.HostCapabilities
import cc.unitmesh.autodev.host.jvm.supervisor.HostFactory
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.host.jvm.toolsFrom
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.InputStream
import java.io.PrintStream
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal val remoteCommands = setOf("server", "sessions", "attach", "pair", "logout")

internal fun requireRemoteRequestId(id: String) {
    require(id.length <= 128 && isValidSessionId(id)) { label("invalidOption") }
}

internal class RemoteArguments(args: List<String>) {
    val command = if (args.take(2) == listOf("server", "pair")) "server pair" else args.first()
    val session = if (command == "attach") args.getOrNull(1) else null
    private val values = mutableMapOf<String, String>()
    operator fun get(key: String) = values[key]
    val home get() = get("--state-dir")?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"), ".autodev3", "remote")
    val port get() = get("--port")?.toInt() ?: 18080
    val json get() = "--json" in values
    val action get() = values.keys.singleOrNull { it in actions }
    private val actions = setOf("--once", "--send", "--status", "--approve", "--deny")

    init {
        val options = when (command) {
            "server" -> setOf("--env-file", "--workspace", "--approval", "--port")
            "server pair", "logout" -> emptySet()
            "pair" -> setOf("--server")
            "sessions" -> setOf("--create", "--json")
            "attach" -> actions + setOf("--request-id", "--json")
            else -> throw IllegalArgumentException(label("invalidOption"))
        }
        var index = if (command in listOf("server pair", "attach")) 2 else 1
        while (index < args.size) {
            val key = args[index++]
            require((key in options || key == "--state-dir") && key !in values) { label("invalidOption") }
            values[key] = if (key in setOf("--approval", "--json", "--once")) "true" else {
                val value = args.getOrNull(index++)
                require(!value.isNullOrBlank() && !value.startsWith("--")) { label("invalidOption") }
                value
            }
        }
        require(get("--port") == null || get("--port")?.toIntOrNull() in 0..65535) { label("invalidOption") }
        require(command != "pair" || get("--server") != null) { label("remoteHelp") }
        require(command != "attach" || (session != null && isPersonalSessionId(session) && values.keys.count { it in actions } <= 1 &&
            (action == "--send" || get("--request-id") == null) && (!json || action != null))) { label("remoteHelp") }
        get("--create")?.let { require(isPersonalSessionId(it)) { label("invalidOption") } }
        for (key in listOf("--approve", "--deny", "--status", "--request-id")) {
            get(key)?.let(::requireRemoteRequestId)
        }
    }
}

internal fun checkedOrigin(value: String): String {
    val uri = runCatching { URI(value) }.getOrNull()
    require(uri != null && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.rawQuery == null &&
        uri.rawFragment == null && uri.rawPath in listOf("", "/") && (uri.port == -1 || uri.port in 1..65535) &&
        (uri.scheme == "https" || uri.scheme == "http" && uri.host in listOf("127.0.0.1", "localhost", "[::1]"))) {
        label("remoteOrigin")
    }
    return value.removeSuffix("/")
}

internal class RemoteState(home: Path) {
    val root: Path
    private val posix = "posix" in home.fileSystem.supportedFileAttributeViews()
    private val ownerOnly = PosixFilePermissions.fromString("rwx------")
    private val fileMode = PosixFilePermissions.fromString("rw-------")
    val local get() = root.resolve("owner.json")
    val device get() = root.resolve("device.json")

    init {
        if (posix) Files.createDirectories(home, PosixFilePermissions.asFileAttribute(ownerOnly)) else Files.createDirectories(home)
        require(Files.isDirectory(home, NOFOLLOW_LINKS) && (!posix || Files.getPosixFilePermissions(home).all { it in ownerOnly })) {
            label("remotePrivate")
        }
        root = home.toRealPath()
    }

    fun save(path: Path, origin: String, token: String) {
        val temp = if (posix) Files.createTempFile(root, "remote-", ".tmp", PosixFilePermissions.asFileAttribute(fileMode))
            else Files.createTempFile(root, "remote-", ".tmp")
        try {
            Files.writeString(temp, buildJsonObject { put("origin", origin); put("token", token) }.toString())
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }

    fun connect(path: Path = if (Files.exists(local, NOFOLLOW_LINKS)) local else device): RemoteClient {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && (!posix || Files.getPosixFilePermissions(path).all { it in fileMode })) {
            label("remoteMissing")
        }
        // Avoid echoing bytes from a truncated or malformed credential file in parser diagnostics.
        val saved = try {
            Json.parseToJsonElement(Files.readString(path)).jsonObject
        } catch (_: Exception) { throw IllegalArgumentException(label("remoteMissing")) }
        val origin = checkedOrigin((saved["origin"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        require(path != local || origin.startsWith("http://127.0.0.1:")) { label("remoteOrigin") }
        val token = (saved["token"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        require(token.matches(Regex("[a-zA-Z0-9_-]{43}"))) { label("remoteMissing") }
        return RemoteClient(origin, token)
    }
}

internal suspend fun runRemote(
    args: List<String>, env: Map<String, String>, input: InputStream, out: PrintStream, err: PrintStream,
): Int {
    if (args.drop(1) == listOf("--help") || args == listOf("server", "pair", "--help")) {
        out.println(label("remoteHelp"))
        return 0
    }
    val cli = RemoteArguments(args)
    val state = RemoteState(cli.home)
    when (cli.command) {
        "server" -> {
            require(!Files.exists(state.device, NOFOLLOW_LINKS)) { label("remoteDevice") }
            startServer(cli, state, env, out, err)
        }
        "server pair" -> out.println(state.connect(state.local).post("/pair/code").string("code"))
        "pair" -> {
            require(!Files.exists(state.local, NOFOLLOW_LINKS)) { label("remoteOwner") }
            val origin = checkedOrigin(cli["--server"]!!)
            err.println(label("remotePair"))
            val code = System.console()?.takeIf { input === System.`in` }?.readPassword()?.concatToString()
                ?: input.bufferedReader().readLine().orEmpty()
            val response = RemoteClient(origin, null).post("/pair", buildJsonObject { put("code", code) })
            val token = response.string("token")
            require(token != null && token.matches(Regex("[A-Za-z0-9_-]{43}"))) { label("remoteAuth") }
            state.save(state.device, origin, token)
            out.println(label("remotePaired"))
        }
        "logout" -> {
            state.connect(state.device).post("/logout")
            Files.deleteIfExists(state.device)
            out.println(label("remoteLoggedOut"))
        }
        "sessions" -> {
            val client = state.connect()
            cli["--create"]?.let { client.post("/sessions", buildJsonObject { put("id", it) }) }
            val listing = client.get("/sessions")
            if (cli.json) out.println(listing) else listing.getValue("sessions").jsonArray.forEach {
                out.println(terminal(checkNotNull(it.jsonObject.string("id"))))
            }
        }
        "attach" -> state.connect().attach(cli, input, out, err)
    }
    return 0
}

private suspend fun startServer(cli: RemoteArguments, state: RemoteState, env: Map<String, String>, out: PrintStream, err: PrintStream) {
    val configFile = cli["--env-file"]?.let { Path.of(it) }
    val config = modelConfig(env, configFile)
    val workspace = cli["--workspace"]?.let { Path.of(it).toRealPath() }
    require(workspace == null || Files.isDirectory(workspace) && !state.root.startsWith(workspace) &&
        configFile?.toRealPath()?.startsWith(workspace) != true) { label("remoteWorkspace") }
    fun workspaceKey() = workspace?.let { Files.readAttributes(it, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey() }
    val identity = workspaceKey()
    val compaction = config.limits.settings()
    val binding = buildString {
        append("${config.model.fields}|$identity")
        compaction?.let { append("|reserve=${it.reserveTokens}|keep=${it.keepRecentTokens}") }
    }
    val version = MessageDigest.getInstance("SHA-256").digest(binding.toByteArray())
    val spec = SessionSpec("main", "personal", "local-jvm", workspace?.toString() ?: "/no-workspace",
        Base64.getUrlEncoder().encodeToString(version), config.model.id, if (workspace == null) "chat" else "read-only",
        approvalTimeoutMillis = if (cli["--approval"] != null) 15 * 60_000L else null)
    val factory = HostFactory {
        check(workspace == null || workspace.toRealPath() == workspace && workspaceKey() == identity)
        val execution = workspace?.let { LocalJvmExecutionEnv(it) }
        val tools = execution?.let { toolsFrom(it, setOf(Effect.READ)) }.orEmpty()
        HostCapabilities(config.model, ModelStreams.builtIn().boundTo(config.model), tools,
            Authorizer { if (it.effect == Effect.READ) Permission.Allow else Permission.Deny("Read only") },
            environment = execution, options = config.options, automaticCompaction = compaction)
    }
    val owner = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    val finished = CountDownLatch(1)
    val stop = CompletableDeferred<Unit>()
    val hook = Thread({ stop.complete(Unit); finished.await(10, TimeUnit.SECONDS) }, "autodev-session-shutdown")
    Runtime.getRuntime().addShutdownHook(hook)
    try {
        FileChannel.open(state.root.resolve("server.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            checkNotNull(channel.tryLock()) { label("remoteBusy") }.use {
                val path = state.root.resolve("remote.sqlite")
                require(!Files.isSymbolicLink(path)) { label("remotePrivate") }
                SqliteDurableStore.open(path).use { store ->
                    try {
                        servePersonalSessions(store, spec, factory, cli.port, owner, stop, ready = { port ->
                            val origin = "http://127.0.0.1:$port"
                            state.save(state.local, origin, owner)
                            out.println(origin)
                            err.println(label("remoteReady"))
                        }, onFailure = { _, failure -> err.println(label("remoteDispatch") + " " + failure.javaClass.simpleName) })
                    } catch (_: IllegalArgumentException) {
                        throw IllegalArgumentException(label("remoteMismatch"))
                    } finally { Files.deleteIfExists(state.local) }
                }
            }
        }
    } finally {
        finished.countDown()
        try { Runtime.getRuntime().removeShutdownHook(hook) } catch (_: IllegalStateException) { /* JVM shutdown */ }
    }
}
