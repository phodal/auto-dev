package cc.unitmesh.autodev.ai.faux

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class FauxProviderTest {
    private val model = Model("local", "test", "script")
    private val request = ModelRequest(model, listOf(Message.user("work")), AbortSignal())
    private fun fixed(text: String) = FauxResponse.fixed(fauxAssistantMessage(text))
    private fun Message.usage(key: String) = fields.getValue("usage").jsonObject.getValue(key).jsonPrimitive.int

    @Test
    fun reservesStepsBeforeFactoriesSuspend() = runTest {
        val provider = FauxProvider(api = model.api, provider = model.provider)
        val gate = CompletableDeferred<Unit>()
        provider.setResponses(listOf(FauxResponse {
            gate.await()
            fauxAssistantMessage(it.model.id)
        }, fixed("second")))
        val first = async(start = CoroutineStart.UNDISPATCHED) { provider.stream(request) {} }
        assertEquals(1, provider.pendingResponseCount)
        provider.appendResponses(listOf(fixed("third")))
        assertEquals("second", provider.stream(request) {}.text)
        provider.setResponses(listOf(fixed("replacement")))
        gate.complete(Unit)
        assertEquals("local", first.await().text)
        assertEquals("replacement", provider.stream(request) {}.text)
        val empty = provider.stream(request) { fail("No content expected on exhaustion") }
        assertEquals(StopReason.ERROR, empty.stopReason)
        assertEquals("No more faux responses queued", empty.fields.string("errorMessage"))
        assertEquals(3, empty.usage("input"))
        assertEquals(4, provider.callCount)
    }

    @Test
    fun cacheTracksJoinedUtf16PrefixAndIgnoresDisabledCalls() = runTest {
        val provider = FauxProvider()
        provider.setResponses(List(5) { fixed("ok") })
        suspend fun send(text: String, id: String?, retention: String = "short") = provider.stream(request.copy(
            messages = listOf(Message.user(text)), sessionId = id,
            options = buildJsonObject { put("cacheRetention", retention) }
        )) {}
        val original = "ab\uD83D\uDE80-abc"
        assertEquals(4, send(original, "a").usage("cacheWrite"))
        assertEquals(4, send(original, "b").usage("cacheWrite"))
        assertEquals(2, send("x", "a", "none").usage("input"))
        val edit = send("ab\uD83D\uDE80+abc", "a")
        assertEquals(3, edit.usage("cacheRead"))
        assertEquals(1, edit.usage("cacheWrite"))
        assertEquals(5, edit.usage("totalTokens"))
        assertEquals(4, send(original, null).usage("input"))
    }

    @Test
    fun toolArgumentsGrowIndependentlyAndKeepEarlierSnapshots() = runTest {
        val provider = FauxProvider(minTokenSize = 1, maxTokenSize = 1)
        val args = buildJsonObject { put("a", "abcdefghijk") }
        val first = ToolCall("one", "print", args).fields
        val second = ToolCall("two", "print", buildJsonObject { put("b", 12) }).fields
        val response = fauxAssistantMessage(listOf(first, second), buildJsonObject { put("stopReason", "toolUse") })
        provider.setResponses(listOf(FauxResponse.fixed(response)))
        val frames = mutableListOf<AssistantFrame>()
        val result = provider.stream(request) { frames.add(it) }
        val deltas = frames.filter { it.type == "toolcall_delta" && it.fields.string("contentIndex") == "0" }
        assertEquals(args.toString(), deltas.joinToString("") { it.fields.string("delta")!! })
        assertTrue(deltas.any { it.partial.calls.single().arguments.string("a").orEmpty().length in 1..10 })
        assertEquals(emptyList(), frames.first().partial.calls)
        assertEquals(listOf(first, second), result.calls.map { it.fields })
        assertEquals(StopReason.TOOL_USE, result.stopReason)
        assertEquals(listOf(first, second), frames.filter { it.type == "toolcall_end" }.map { it.fields["toolCall"] })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun abortInterruptsPacingAndRetainsOnlyDeliveredText() = runTest {
        val provider = FauxProvider(minTokenSize = 1, maxTokenSize = 1, tokensPerSecond = 1.0)
        provider.setResponses(listOf(fixed("abcdefgh")))
        val received = mutableListOf<String>()
        val signal = AbortSignal()
        launch { delay(1250); signal.abort() }
        val result = provider.stream(request.copy(signal = signal)) { received.add(it.type) }
        assertEquals(listOf("start", "text_start", "text_delta"), received)
        assertEquals(StopReason.ABORTED, result.stopReason)
        assertEquals("abcd", result.text)
        assertEquals(1250L, testScheduler.currentTime)
    }

    @Test
    fun failuresAreTerminalAndConsumerExceptionsPropagate() = runTest {
        val provider = FauxProvider()
        val pending = fauxAssistantMessage(listOf(textBlock("")), buildJsonObject { put("stopReason", "pending") })
        provider.setResponses(listOf(FauxResponse { error("factory") }, FauxResponse.fixed(pending), fixed("ok")))
        assertEquals("factory", provider.stream(request) { fail() }.fields.string("errorMessage"))
        val frames = mutableListOf<AssistantFrame>()
        assertEquals(StopReason.ERROR, provider.stream(request) { frames.add(it) }.stopReason)
        assertEquals("", frames.single { it.type == "text_delta" }.fields.string("delta"))
        val exception = assertFailsWith<IllegalStateException> { provider.stream(request) { error("consumer") } }
        assertEquals("consumer", exception.message)
    }
}
