package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.host.delegation.*
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.PrintStream
import java.net.URI
import java.nio.file.Path

internal suspend fun runExternal(
    args: List<String>, env: Map<String, String>, input: InputStream, out: PrintStream,
): Int {
    if (args == listOf("--help")) {
        out.println(label("externalHelp"))
        return 0
    }
    val command = args.getOrNull(1)
    require(when (command) {
        "list" -> args.size in 2..3
        "open", "history" -> args.size in 3..4
        "send", "status", "refresh", "cancel" -> args.size == 4
        else -> false
    }) { label("externalHelp") }

    fun config(key: String): String = env["AUTODEV_EXTERNAL_$key"]?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException(label("externalMissing") + " AUTODEV_EXTERNAL_$key")
    fun path(key: String) = Path.of(config(key)).toRealPath()
    fun page(index: Int) = PageRequest(args.getOrNull(index), env["AUTODEV_EXTERNAL_LIMIT"]?.toInt() ?: 20)
    val state = path("STATE")
    val revision = config("REVISION")
    val driver = when (args.first()) {
        "codex" -> {
            val workspace = path("WORKSPACE")
            val home = path("CODEX_HOME")
            val binary = path("CODEX_BIN")
            require(!state.startsWith(workspace))
            val instance = Json.encodeToString(listOf("codex", binary.toString(), home.toString()))
            CodexConversationProvider(BindingRef(instance, workspace.toString(), revision), binary, workspace, home)
        }
        "t3" -> {
            val url = URI.create(config("T3_URL"))
            val token = config("T3_TOKEN")
            val model = config("T3_MODEL")
            val provider = config("T3_PROVIDER")
            val instance = Json.encodeToString(listOf("t3", url.toString(), provider, model))
            val binding = BindingRef(instance, config("T3_PROJECT"), revision)
            T3AgentProvider(binding, T3HttpClient(url) { token }, provider, model)
        }
        else -> throw IllegalArgumentException(label("externalHelp"))
    }
    try {
        val binding = driver.binding
        val origin = Origin(System.getProperty("user.name"), binding.target, "external-cli")
        val actions = setOf(Action.OBSERVE, Action.OPEN, Action.SEND, Action.RESULT, Action.CANCEL)
        val registry = AgentProviderRegistry(listOf(driver)) { listOf(Grant(binding, actions)) }
        SqliteDurableStore.open(state.resolve("external.sqlite")).use { store ->
            val service = DelegationService(store, registry)
            when (command) {
                "list" -> out.println(Json.encodeToString(service.threads(origin, binding, page(2))))
                "open" -> out.println(Json.encodeToString(service.open(origin, binding, args[2], page(3))))
                "history" -> out.println(Json.encodeToString(service.history(origin, ConversationRef(args[2]), page(3))))
                else -> {
                    val chat = ConversationRef(args[2])
                    val ref = if (command == "send") {
                        val prompt = input.bufferedReader().readText()
                        service.send(origin, chat, args[3], prompt).also { out.println(Json.encodeToString(it)) }
                    } else ExecutionRef(args[3], chat)
                    var view = when (command) {
                        "status" -> service.status(origin, ref)
                        "cancel" -> if (driver is CodexConversationProvider) {
                            service.requestCancellation(origin, ref)
                            service.status(origin, ref)
                        } else service.cancel(origin, ref)
                        else -> service.refresh(origin, ref)
                    }
                    // A manual refresh can start the queued head. Keep its local app-server alive.
                    val wait = command == "send" || (command == "refresh" && driver is CodexConversationProvider)
                    while (wait && view.state in setOf(State.ACCEPTED, State.RUNNING)) {
                        delay(500)
                        view = service.refresh(origin, ref)
                    }
                    if (view.state == State.COMPLETED) view = service.result(origin, ref)
                    out.println(Json.encodeToString(view))
                    if (view.state == State.FAILED || view.state == State.UNCONFIRMED) return 1
                }
            }
        }
        return 0
    } finally {
        (driver as? AutoCloseable)?.close()
    }
}
