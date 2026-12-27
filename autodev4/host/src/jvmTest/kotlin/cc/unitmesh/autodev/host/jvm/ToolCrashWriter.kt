package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.STABLE_OPERATION_ATTEMPT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path

/** Child process that journals an unfinished tool call, then dies without releasing the lease. */
object ToolCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) {
        val home = Path.of(args[0])
        val workspace = Path.of(args[1])
        val sessionId = args[2]
        val effect = args[3]
        val binding = ExecutionBinding("owner", sessionId, "local", workspace.toString())
        val model = Model("fixture", "local", "test")
        val (store, session) = openSqliteSession(home, binding, createIfMissing = true, ttlMillis = 2_000)
        session.manager.appendMessage(Message.user("go").fields)
        val tool = when (effect) {
            "READ" -> "lookup"
            "PROCESS" -> "run"
            else -> "change"
        }
        val arguments = buildJsonObject { put("target", "note") }
        val call = ToolCall("call-1", tool, arguments)
        session.manager.appendMessage(Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields)
        if (effect == "WRITE" || effect == "PROCESS") {
            runBlocking {
                store.commit(session.lease) {
                    putUnknownReceipt(
                        DurableReceipt(
                            STABLE_OPERATION_ATTEMPT, "call-1", "sig",
                            buildJsonObject {
                                put("tool", tool)
                                put("arguments", arguments)
                            },
                        )
                    )
                }
            }
        }
        println("CRASHED $effect")
        System.out.flush()
        Runtime.getRuntime().halt(137)
        store.close()
    }
}
