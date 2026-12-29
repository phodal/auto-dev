package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

// portable-loop.spec.mjs reads this same data and runs the TypeScript loop independently.
// The script supplies provider responses. Only the test assertions read "expected".
private const val PORTABLE_CASES = """
{
  "streamDeltas": {
    "prompt":"join", "steps":[{"tokens":["ab","cd"]}],
    "expected":["turn","user join","request base/low","delta ab=ab","delta cd=abcd","assistant abcd","end stop"]
  },
  "continuePending": {
    "history":"resume me", "steps":[{"text":"resumed"}],
    "expected":["turn","request base/low","assistant resumed","end stop"]
  },
  "steeringBeforeFollowUp": {
    "prompt":"go", "steering":[["urgent"],["again"]], "followUp":[["last"]],
    "steps":[{"text":"one"},{"text":"two"},{"text":"three"}],
    "expected":["turn","user go","user urgent","request base/low","assistant one","end stop",
                "turn","user again","request base/low","assistant two","end stop",
                "turn","user last","request base/low","assistant three","end stop"]
  },
  "steeringDuringPreparation": {
    "prompt":"go", "steering":[[],[],["during"]],
    "steps":[{"text":"one","action":"continue","next":{"message":"prepared","model":"second","level":"high"}},
             {"text":"two"}],
    "expected":["turn","user go","request base/low","assistant one","end stop",
                "turn","user prepared","user during","request second/high","assistant two","end stop"]
  },
  "requestOverridePersists": {
    "prompt":"go", "steps":[{"text":"one","request":{"model":"fast","level":"off"},"action":"continue"},{"text":"two"}],
    "expected":["turn","user go","request fast/off","assistant one","end stop",
                "turn","request fast/off","assistant two","end stop"]
  },
  "finishEarly": {
    "prompt":"go", "followUp":[["later"]], "steps":[{"text":"final","action":"end"}],
    "expected":["turn","user go","request base/low","assistant final","end stop","queued later"]
  },
  "providerFailure": {
    "prompt":"go", "followUp":[["later"]], "steps":[{"stop":"error","error":"offline","action":"continue"}],
    "expected":["turn","user go","request base/low","assistant offline","end error","queued later"]
  },
  "providerAbort": {
    "history":"pending", "steering":[[],["later"]], "steps":[{"stop":"aborted","error":"cancelled"}],
    "expected":["turn","request base/low","assistant cancelled","end aborted","queued later"]
  },
  "sequentialTools": {
    "prompt":"scale", "mode":"sequential", "steps":[{"calls":[{"id":"a","n":"3"},{"id":"b","n":7}]},{"text":"done"}],
    "expected":["turn","tools double","user scale","request base/low","calls a,b",
                "start a","progress a=3","finish a","result a=6","start b","progress b=7","finish b","result b=14",
                "end toolUse","turn","request base/low","assistant done","end stop"]
  },
  "parallelTools": {
    "prompt":"scale", "waitForPeer":"x", "steps":[{"calls":[{"id":"x","n":5},{"id":"y","n":6}]},{"text":"done"}],
    "expected":["turn","tools double","user scale","request base/low","calls x,y",
                "start x","start y","progress y=6","finish y","progress x=5","finish x","result x=10","result y=12",
                "end toolUse","turn","request base/low","assistant done","end stop"]
  },
  "blockedCallAndFollowUp": {
    "prompt":"go", "block":"a", "followUp":[["retry"]], "steps":[{"calls":[{"id":"a","n":9}]},{"text":"safe"}],
    "expected":["turn","tools double","user go","request base/low","calls a","start a","finish a","failure a=denied",
                "end toolUse","turn","user retry","request base/low","assistant safe","end stop"]
  },
  "toolException": {
    "prompt":"go", "fail":"b", "steps":[{"calls":[{"id":"b","n":2}]},{"text":"recovered"}],
    "expected":["turn","tools double","user go","request base/low","calls b","start b","finish b","failure b=failed",
                "end toolUse","turn","request base/low","assistant recovered","end stop"]
  },
  "missingTool": {
    "prompt":"go", "steps":[{"calls":[{"id":"c","name":"other","n":4}]},{"text":"retry"}],
    "expected":["turn","tools double","user go","request base/low","calls c","start c","finish c",
                "failure c=Tool other not found","end toolUse","turn","request base/low","assistant retry","end stop"]
  },
  "terminateAfterTool": {
    "prompt":"go", "terminate":true, "steps":[{"calls":[{"id":"z","n":11}]}],
    "expected":["turn","tools double","user go","request base/low","calls z","start z","progress z=11","finish z",
                "result z=22","end toolUse"]
  },
  "truncatedTool": {
    "prompt":"go", "steps":[{"calls":[{"id":"t","n":1}],"stop":"length"},{"text":"repair"}],
    "expected":["turn","tools double","user go","request base/low","calls t","start t","finish t",
                "failure t=Tool call \"double\" was not executed: the response hit the output token limit, so its arguments may be truncated. Re-issue the tool call with complete arguments.",
                "end length","turn","request base/low","assistant repair","end stop"]
  }
}
"""

private val scenarios = Json.parseToJsonElement(PORTABLE_CASES).jsonObject
private fun JsonObject.strings(name: String) = get(name)?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
private fun JsonObject.queue(name: String) = ArrayDeque(get(name)?.jsonArray.orEmpty().map { batch ->
    batch.jsonArray.map { Message.user(it.jsonPrimitive.content) }
})
private fun model(id: String) = Model(id, "fixture", "local")
private fun update(fields: JsonElement?): TurnUpdate? = fields?.jsonObject?.let {
    TurnUpdate(messages = listOfNotNull(it.string("message")?.let { text -> Message.user(text) }),
        model = it.string("model")?.let(::model), thinkingLevel = it.string("level"))
}

private class PortableLoop(private val input: JsonObject) {
    private val steps = input.objects("steps")
    private val history = listOfNotNull(input.string("history")?.let { Message.user(it) })
    private val steering = input.queue("steering")
    private val followUp = input.queue("followUp")
    private val peer = CompletableDeferred<Unit>()
    private val committed = mutableListOf<Message>()
    private val results = mutableListOf<Message>()
    private val outcomes = mutableMapOf<String, ToolOutcome>()
    private val trace = mutableListOf<String>()
    private var openRole: String? = null
    private var pendingRequest: ModelRequest? = null
    private var requestIndex = 0
    private var finished = false

    private val tool = AgentTool(ToolDeclaration("double", "Double a number", Json.parseToJsonElement(
        """{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}"""
    ).jsonObject)) { id, args, _, progress ->
        if (id == input.string("waitForPeer")) peer.await()
        if (id == input.string("fail")) error("failed")
        val n = args.getValue("n").jsonPrimitive
        check(!n.isString)
        progress(ToolResult.text(n.content))
        ToolResult(buildJsonObject {
            put("content", JsonArray(listOf(textBlock((n.int * 2).toString()))))
            put("terminate", input["terminate"] == JsonPrimitive(true))
        })
    }

    private val provider = ModelStream { request, emit ->
        assertNull(pendingRequest)
        pendingRequest = request
        assertEquals(history + committed, request.messages)
        trace += "request ${request.model.id}/${request.thinkingLevel}"
        val step = steps[requestIndex++]
        val calls = step.objects("calls").map { call ->
            ToolCall(call.getValue("id").jsonPrimitive.content, call.string("name") ?: "double",
                buildJsonObject { put("n", call.getValue("n")) }).fields
        }
        var text = step.string("text").orEmpty()
        if ("tokens" in step) {
            emit(AssistantFrame("start", Message.assistant(request.model, emptyList())))
            for (token in step.strings("tokens")) {
                text += token
                val partial = Message.assistant(request.model, listOf(textBlock(text)))
                emit(AssistantFrame("text_delta", partial, buildJsonObject { put("delta", token) }))
            }
        }
        val stop = step.string("stop") ?: if (calls.isEmpty()) "stop" else "toolUse"
        Message.assistant(request.model, calls.ifEmpty { listOf(textBlock(text)) },
            StopReason.entries.single { it.wire == stop }, error = step.string("error"))
    }

    private val config = LoopConfig(
        model("base"), provider, thinkingLevel = "low",
        toolExecution = if (input.string("mode") == "sequential") ExecutionMode.SEQUENTIAL else ExecutionMode.PARALLEL,
        steering = { steering.removeFirstOrNull().orEmpty() },
        followUp = { followUp.removeFirstOrNull().orEmpty() },
        prepareRequest = { _, _, _, _ -> update(steps[requestIndex]["request"]) },
        prepareNextTurn = { _, _ -> update(steps[requestIndex - 1]["next"]) },
        hooks = ToolHooks(before = {
            if (it.call.id == input.string("block")) BeforeTool(true, "denied", terminate = true) else null
        }),
        finishTurn = { turn, _ ->
            val request = assertNotNull(pendingRequest)
            pendingRequest = null
            assertEquals(request.model.id, turn.message.fields.string("model"))
            assertEquals(request.thinkingLevel, turn.message.fields.string("thinkingLevel"))
            assertEquals(committed, turn.newMessages)
            assertEquals(history + committed, turn.context.messages)
            assertEquals(results, turn.toolResults)
            when (steps[requestIndex - 1].string("action")) {
                "continue" -> TurnAction.CONTINUE
                "end" -> TurnAction.END
                else -> null
            }
        }
    )

    private fun record(message: Message): String = when (message.role) {
        "system" -> "tools " + message.fields.objects("toolsAdded").joinToString(",") { it.string("name").orEmpty() }
        "user" -> "user ${message.text}"
        "assistant" -> if (message.calls.isEmpty()) "assistant ${message.fields.string("errorMessage") ?: message.text}"
            else "calls " + message.calls.joinToString(",") { it.id }
        "toolResult" -> {
            val id = message.fields.getValue("toolCallId").jsonPrimitive.content
            val outcome = outcomes.getValue(id)
            assertEquals(outcome.result.content, message.content)
            assertEquals(JsonPrimitive(outcome.isError), message.fields["isError"])
            results += message
            (if (outcome.isError) "failure " else "result ") + id + "=" + message.text
        }
        else -> error("Unexpected role: ${message.role}")
    }

    private fun observe(event: AgentEvent) {
        assertFalse(finished)
        when (event) {
            AgentEvent.AgentStart -> trace += "start"
            AgentEvent.TurnStart -> {
                results.clear()
                trace += "turn"
            }
            is AgentEvent.MessageStart -> {
                assertNull(openRole)
                openRole = event.message.role
            }
            is AgentEvent.MessageUpdate -> {
                assertEquals("assistant", openRole)
                assertEquals("text_delta", event.frame.type)
                trace += "delta ${event.frame.fields.string("delta")}=${event.frame.partial.text}"
            }
            is AgentEvent.MessageEnd -> {
                assertEquals(openRole, event.message.role)
                openRole = null
                committed += event.message
                trace += record(event.message)
            }
            is AgentEvent.ToolStart -> trace += "start ${event.call.id}"
            is AgentEvent.ToolUpdate -> trace += "progress ${event.call.id}=${contentText(event.partial.content)}"
            is AgentEvent.ToolEnd -> {
                val id = event.outcome.call.id
                outcomes[id] = event.outcome
                trace += "finish $id"
                if (id != input.string("waitForPeer")) peer.complete(Unit)
            }
            is AgentEvent.TurnEnd -> {
                assertNull(pendingRequest)
                assertEquals(results, event.toolResults)
                assertEquals(committed.last { it.role == "assistant" }, event.message)
                trace += "end ${event.message.stopReason?.wire}"
            }
            is AgentEvent.AgentEnd -> {
                assertNull(openRole)
                assertEquals(committed, event.messages)
                finished = true
            }
        }
    }

    suspend fun execute(): List<String> {
        val context = AgentContext(history, if (steps.any { "calls" in it }) listOf(tool) else emptyList())
        val prompt = input.string("prompt")
        val added = if (prompt == null) runAgentLoopContinue(context, config, emit = ::observe)
            else runAgentLoop(listOf(Message.user(prompt)), context, config, emit = ::observe)
        assertTrue(finished)
        assertEquals(steps.size, requestIndex)
        assertEquals(committed, added)
        for (message in (steering + followUp).flatten()) trace += "queued ${message.text}"
        return trace
    }
}

class PiPortableLoopTest {
    private fun verify(name: String) = runTest {
        val scenario = scenarios.getValue(name).jsonObject
        val actual = PortableLoop(JsonObject(scenario - "expected")).execute()
        assertEquals(listOf("start") + scenario.strings("expected"), actual, name)
    }

    @Test fun streamDeltas() = verify("streamDeltas")
    @Test fun continuePending() = verify("continuePending")
    @Test fun steeringBeforeFollowUp() = verify("steeringBeforeFollowUp")
    @Test fun steeringDuringPreparation() = verify("steeringDuringPreparation")
    @Test fun requestOverridePersists() = verify("requestOverridePersists")
    @Test fun finishEarly() = verify("finishEarly")
    @Test fun providerFailure() = verify("providerFailure")
    @Test fun providerAbort() = verify("providerAbort")
    @Test fun sequentialTools() = verify("sequentialTools")
    @Test fun parallelTools() = verify("parallelTools")
    @Test fun blockedCallAndFollowUp() = verify("blockedCallAndFollowUp")
    @Test fun toolException() = verify("toolException")
    @Test fun missingTool() = verify("missingTool")
    @Test fun terminateAfterTool() = verify("terminateAfterTool")
    @Test fun truncatedTool() = verify("truncatedTool")
}
