package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.context.MemoryKind
import cc.unitmesh.autodev.context.MemoryRecallRequest
import cc.unitmesh.autodev.context.TaskContextRequest
import cc.unitmesh.autodev.host.jvm.openLocalContext
import java.io.PrintStream
import java.nio.file.Path

internal fun runContextCommand(args: List<String>, out: PrintStream): Int {
    val parsed = ContextArguments(args)
    val engine = openLocalContext(parsed.workspace, parsed.memoryFile)
    when (parsed.action) {
        ContextAction.TASK -> {
            out.println(
                engine.assembleText(
                    TaskContextRequest(
                        query = parsed.query,
                        intent = parsed.intent,
                        budgetBytes = parsed.budgetBytes,
                        budgetTokens = parsed.budgetTokens,
                    ),
                ),
            )
        }
        ContextAction.STORE -> {
            val record = engine.memoryStore().store(parsed.query, parsed.kind)
            out.println("${record.id}\t${record.state.name.lowercase()}\t${record.content}")
        }
        ContextAction.RECALL -> {
            out.println(engine.recallText(MemoryRecallRequest(parsed.query, budget = parsed.budgetBytes ?: 4096)))
        }
        ContextAction.INBOX -> {
            engine.memoryStore().list()
                .filter { it.state.name == "PENDING" }
                .forEach { out.println("${it.id}\t${it.kind.name.lowercase()}\t${it.content}") }
        }
        ContextAction.REVIEW -> {
            val record = engine.memoryStore().review(parsed.memoryId, parsed.approve)
            out.println("${record.id}\t${record.state.name.lowercase()}")
        }
    }
    return 0
}

internal enum class ContextAction { TASK, STORE, RECALL, INBOX, REVIEW }

internal class ContextArguments(args: List<String>) {
    val action: ContextAction
    val query: String
    val workspace: Path
    val memoryFile: Path
    val intent: String
    val budgetBytes: Int?
    val budgetTokens: Int?
    val kind: MemoryKind
    val memoryId: Long
    val approve: Boolean

    init {
        require(args.isNotEmpty()) { label("invalidOption") }
        val values = mutableMapOf<String, String>()
        val flags = mutableSetOf<String>()
        val rest = mutableListOf<String>()
        var index = 0
        val head = args[index++]
        while (index < args.size) {
            val token = args[index]
            when {
                token == "--json" -> {
                    require(flags.add(token)) { label("invalidOption") }
                    index++
                }
                token in setOf("--workspace", "--state-dir", "--intent", "--budget", "--budget-tokens", "--kind") -> {
                    val value = args.getOrNull(index + 1)
                    require(!value.isNullOrBlank() && !value.startsWith("--") && token !in values) { label("invalidOption") }
                    values[token] = value
                    index += 2
                }
                token.startsWith("--") -> throw IllegalArgumentException(label("invalidOption"))
                else -> {
                    rest += token
                    index++
                }
            }
        }
        workspace = Path.of(values["--workspace"] ?: ".")
        val state = if (values["--state-dir"] != null) {
            Path.of(values.getValue("--state-dir"))
        } else {
            val key = workspace.toAbsolutePath().normalize().toString()
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
            Path.of(System.getProperty("user.home"), ".autodev3", "context", digest)
        }
        memoryFile = state.resolve("memory.json")
        intent = values["--intent"] ?: "auto"
        budgetBytes = values["--budget"]?.toIntOrNull()
        budgetTokens = values["--budget-tokens"]?.toIntOrNull()
        require(values["--budget"] == null || budgetBytes != null) { label("invalidOption") }
        require(values["--budget-tokens"] == null || budgetTokens != null) { label("invalidOption") }
        if (head == "memory" && rest.firstOrNull() == "recall" && budgetTokens != null) {
            throw IllegalArgumentException(label("invalidOption"))
        }
        kind = when (values["--kind"] ?: "procedural") {
            "procedural" -> MemoryKind.PROCEDURAL
            "decision" -> MemoryKind.DECISION
            "constraint" -> MemoryKind.CONSTRAINT
            "fact" -> MemoryKind.FACT
            else -> throw IllegalArgumentException(label("invalidOption"))
        }
        when (head) {
            "task-context" -> {
                action = ContextAction.TASK
                query = rest.joinToString(" ").trim()
                require(query.isNotEmpty()) { label("missingContextQuery") }
                memoryId = 0
                approve = false
            }
            "memory" -> {
                val verb = rest.firstOrNull() ?: throw IllegalArgumentException(label("invalidOption"))
                val tail = rest.drop(1)
                when (verb) {
                    "store" -> {
                        action = ContextAction.STORE
                        query = tail.joinToString(" ").trim()
                        require(query.isNotEmpty()) { label("missingContextQuery") }
                        memoryId = 0
                        approve = false
                    }
                    "recall" -> {
                        action = ContextAction.RECALL
                        query = tail.joinToString(" ").trim()
                        require(query.isNotEmpty()) { label("missingContextQuery") }
                        memoryId = 0
                        approve = false
                    }
                    "inbox" -> {
                        action = ContextAction.INBOX
                        require(tail.isEmpty()) { label("invalidOption") }
                        query = ""
                        memoryId = 0
                        approve = false
                    }
                    "review" -> {
                        action = ContextAction.REVIEW
                        require(tail.size == 2) { label("invalidOption") }
                        memoryId = tail[0].toLongOrNull() ?: throw IllegalArgumentException(label("invalidOption"))
                        approve = when (tail[1]) {
                            "approve" -> true
                            "revoke", "deny" -> false
                            else -> throw IllegalArgumentException(label("invalidOption"))
                        }
                        query = ""
                    }
                    else -> throw IllegalArgumentException(label("invalidOption"))
                }
            }
            else -> throw IllegalArgumentException(label("invalidOption"))
        }
    }
}
