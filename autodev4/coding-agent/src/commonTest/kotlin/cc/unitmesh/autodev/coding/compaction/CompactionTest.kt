package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class CompactionTest {
    private val model = Model("local", "test", "test")
    private val small = CompactionSettings(reserveTokens = 10, keepRecentTokens = 1)
    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun answer(text: String, tokens: Int = 0, reason: StopReason = StopReason.STOP) =
        Message.assistant(model, listOf(textBlock(text)), reason, buildJsonObject { put("totalTokens", tokens) })

    private fun session() = SessionManager.inMemory().apply {
        appendMessage(Message.user("start").fields)
        appendMessage(answer("answer", 90).fields)
    }

    @Test fun estimatesOnlyMessagesAfterTrustworthyUsage() {
        val usage = obj("""{"input":7,"cacheWrite":1,"cacheRead":4,"output":2,"totalTokens":0}""")
        assertEquals(14, calculateContextTokens(usage))
        val s = session()
        s.appendMessage(answer("drop", 500, StopReason.ABORTED).fields)
        s.appendMessage(answer("oops", 600, StopReason.ERROR).fields)
        s.appendMessage(answer("zero").fields)
        s.appendMessage(obj("""{"role":"bashExecution","excludeFromContext":true,"output":"hidden"}"""))
        assertEquals(ContextUsageEstimate(93, 90, 3, 1), estimateContextTokens(s.buildSessionContext().messages))
        assertEquals(90, calculateContextTokens(assertNotNull(getLastAssistantUsage(s.getBranch()))))
        assertEquals(1200, estimateTokens(obj("""{"role":"user","content":[{"type":"image"}]}""")))
        assertEquals(1, estimateTokens(obj("""{"role":"assistant","content":[{"type":"thinking","thinking":"abcd"}]}""")))
    }

    @Test fun projectedUsageFollowsEditsAndCheckpoints() {
        val s = session()
        fun estimate() = estimateProjectedContextTokens(s.buildSessionProjection(), s.getBranch())
        val first = s.getBranch().first().string("id")!!
        s.appendContextEdit(first, null)
        assertEquals(ContextUsageEstimate(2, 0, 2, null), estimate())
        s.appendMessage(obj("""{"role":"system","sections":{"old":"abc","active":"abcd"}}"""))
        s.appendMessage(obj("""{"role":"system","sections":{"old":null}}"""))
        assertEquals(3, estimate().tokens)
        val keep = s.appendMessage(answer("next", 500).fields)
        assertEquals(500, estimate().usageTokens)
        s.appendCompaction("brief", keep, 500)
        assertEquals(ContextUsageEstimate(4, 0, 4, null), estimate())
        assertNull(prepareCompaction(s.getBranch(), small))
    }

    @Test fun cutRetainsAssistantWithOversizedResultsAndMetadata() {
        val s = session()
        s.appendMessage(Message.user("read it").fields)
        val metadata = s.appendCustomEntry("metadata")
        val call = ToolCall("c", "read", obj("""{"path":"big.txt"}"""))
        s.appendMessage(Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields)
        s.appendMessage(buildJsonObject {
            put("role", "toolResult")
            put("toolCallId", "c")
            put("content", "x".repeat(10000))
        })
        val entries = s.getBranch()
        assertEquals(CutPointResult(3, 2, true), findCutPoint(entries, 1, entries.size, 50))
        val p = assertNotNull(prepareCompaction(entries, small))
        assertEquals(metadata, p.firstKeptEntryId)
        assertEquals("read it", Message(p.turnPrefixMessages.single()).text)
        assertTrue(p.fileOps.read.isEmpty())
        assertNull(prepareCompaction(entries))
    }

    @Test fun closedRecoverySuffixCanMovePastInputButReplacementCannot() {
        val s = session()
        val input = s.appendMessage(Message.user("request").fields)
        val failed = s.appendMessage(answer("failed", reason = StopReason.ERROR).fields)
        s.appendContextEdit(failed, null)
        s.appendCustomEntry("note")
        val recovery = assertNotNull(prepareCompaction(s.getBranch(), small))
        assertEquals(failed, recovery.firstKeptEntryId)
        assertEquals("request", Message(recovery.turnPrefixMessages.single()).text)
        s.appendContextEdit(input, obj("""{"content":"pending"}"""))
        val pending = assertNotNull(prepareCompaction(s.getBranch(), small))
        assertEquals(input, pending.firstKeptEntryId)
        assertFalse(pending.isSplitTurn)
        assertFalse(serializeConversation(pending.messagesToSummarize).contains("pending"))
    }

    @Test fun serializationFiltersPrivateBlocksAndPreservesSurrogatePairs() {
        val assistant = obj("""{"role":"assistant","content":[{"type":"thinking","thinking":"private"},
            {"type":"text","text":"visible"},{"type":"toolCall","name":"read","arguments":{"path":"a"}}]}""")
        val result = buildJsonObject {
            put("role", "toolResult")
            put("content", "x".repeat(1999) + "\uD83D\uDE00")
        }
        val text = serializeConversation(listOf(assistant, result,
            obj("""{"role":"bashExecution","output":"hidden","excludeFromContext":true}""")))
        assertEquals("[Assistant]: visible\n\n[Assistant tool calls]: read(path=\"a\")\n\n[Tool result]: " +
            "x".repeat(1999) + "\n\n[... 1 more characters truncated]", text)
    }

    @Test fun fileTrackingUsesVisibleCallsAndNativeCheckpointDetails() {
        val s = session()
        val kept = s.appendMessage(Message.user("work").fields)
        val details = CompactionDetails(listOf("a", "b"), listOf("d"))
        s.appendCompaction("prior", kept, 90, details.toJson())
        val hidden = s.appendMessage(obj("""{"role":"assistant","content":[
            {"type":"toolCall","name":"write","arguments":{"path":"hidden"}}]}"""))
        s.appendContextEdit(hidden, null)
        s.appendMessage(obj("""{"role":"assistant","content":[
            {"type":"toolCall","name":"read","arguments":{"path":"e"}}]}"""))
        s.appendMessage(obj("""{"role":"toolResult","nestedCalls":{"calls":[
            {"name":"edit","status":"ok","arguments":{"path":"a"}},
            {"name":"write","status":"ok","arguments":{"path":"c"}},
            {"name":"write","status":"error","arguments":{"path":"denied"}},
            {"name":"read","status":"ok","argumentsBytes":40000}]}}"""))
        s.appendMessage(Message.user("next").fields)
        val p = assertNotNull(prepareCompaction(s.getBranch(), small))
        assertEquals("prior", p.previousSummary)
        assertEquals(CompactionDetails(listOf("b", "e"), listOf("a", "c", "d")), computeFileLists(p.fileOps))
        assertFalse(computeFileLists(p.fileOps).modifiedFiles.contains("denied"))
        assertFalse(serializeConversation(p.messagesToSummarize).contains("prior"))
    }

    @Test fun automaticCompactionHonorsThresholdAndReplaysSystemState() = runTest {
        val s = SessionManager.inMemory()
        s.appendMessage(obj("""{"role":"system","content":"rules"}"""))
        s.appendMessage(Message.user("work").fields)
        val keep = s.appendMessage(answer("reply", 90).fields)
        val prompts = mutableListOf<String>()
        val provider = Summarizer { prompt, _ -> prompts.add(prompt); answer("saved", 8) }
        assertNull(s.compactSession(provider, small, 100))
        assertNull(s.compactSession(provider, small.copy(enabled = false), 99))
        assertTrue(prompts.isEmpty())
        val result = assertNotNull(s.compactSession(provider, small, 99))
        assertEquals(keep, result.firstKeptEntryId)
        assertEquals(90, result.tokensBefore)
        assertEquals(result.usage, s.leafEntry?.get("usage"))
        assertEquals(listOf("system", "compactionSummary", "assistant"), s.buildSessionContext().messages.map { it.string("role") })
        assertFalse(prompts.single().contains("rules"))
        assertNull(s.compactSession(provider, small, 1))
    }

    @Test fun splitSummaryUsesIsolatedRequestsAndCombinesUsage() = runTest {
        val s = session()
        s.appendMessage(Message.user("continue").fields)
        s.appendMessage(answer("latest").fields)
        val calls = mutableListOf<ModelRequest>()
        val provider = modelSummarizer(model, ModelStream { request, _ ->
            calls.add(request)
            answer("summary " + calls.size, 5)
        }, thinkingLevel = "high")
        val result = assertNotNull(s.compactSession(provider, small, customInstructions = "record decisions"))
        assertEquals(2, calls.size)
        assertNotEquals(calls.first().sessionId, calls.last().sessionId)
        for (call in calls) {
            assertEquals("off", call.thinkingLevel)
            assertEquals("none", call.options.string("cacheRetention"))
            assertEquals(listOf("system", "user"), call.messages.map { it.role })
            assertContains(call.messages.last().text, "Additional focus: record decisions")
        }
        assertContains(result.summary, "summary 1")
        assertContains(result.summary, "summary 2")
        assertEquals(10, calculateContextTokens(assertNotNull(result.usage)))
    }

    @Test fun prefixOnlyPreservesExistingSummaryWithoutTrustingHookMetadata() = runTest {
        val s = SessionManager.inMemory()
        val keep = s.appendMessage(Message.user("continued work").fields)
        s.appendCompaction("prior checkpoint", keep, 100,
            CompactionDetails(listOf("foreign"), emptyList()).toJson(), fromHook = true)
        s.appendMessage(answer("retained").fields)
        val prompts = mutableListOf<String>()
        val result = assertNotNull(s.compactSession(Summarizer { prompt, _ ->
            prompts.add(prompt)
            answer("progress")
        }, small))
        assertContains(prompts.single(), "[User]: continued work")
        assertContains(result.summary, "prior checkpoint")
        assertContains(result.summary, "progress")
        assertTrue(result.details.readFiles.isEmpty())
    }

    @Test fun failedPrefixDoesNotCommitSuccessfulHistory() = runTest {
        val s = session()
        s.appendMessage(Message.user("follow-up").fields)
        val leaf = s.appendMessage(answer("tail").fields)
        var count = 0
        assertFailsWith<IllegalStateException> {
            s.compactSession(Summarizer { _, _ ->
                if (++count == 1) answer("history") else answer("partial", reason = StopReason.LENGTH)
            }, small)
        }
        assertEquals(2, count)
        assertEquals(leaf, s.leafId)
    }

    @Test fun rejectsIncompleteOrStaleSummariesBeforeAppend() = runTest {
        val s = session()
        val leaf = s.leafId
        val call = ToolCall("c", "read", obj("{}"))
        for (response in listOf(answer("partial", reason = StopReason.LENGTH), answer("", reason = StopReason.ERROR),
            answer("  "), Message.assistant(model, listOf(call.fields)))) {
            assertFailsWith<IllegalStateException> { s.compactSession(Summarizer { _, _ -> response }, small) }
            assertEquals(leaf, s.leafId)
        }
        assertFailsWith<CancellationException> {
            s.compactSession(Summarizer { _, _ -> answer("partial", reason = StopReason.ABORTED) }, small)
        }
        assertEquals(leaf, s.leafId)
        assertFailsWith<IllegalStateException> {
            s.compactSession(Summarizer { _, _ ->
                s.appendMessage(Message.user("changed").fields)
                answer("stale")
            }, small)
        }
        assertEquals(3, s.getBranch().size)
    }

    @Test fun cancellationStopsSuspendedSummarizerAndLeavesNoCheckpoint() = runTest {
        val s = session()
        val signal = AbortSignal()
        val started = CompletableDeferred<Unit>()
        var released = false
        val job = async {
            s.compactSession(Summarizer { _, _ ->
                started.complete(Unit)
                try { awaitCancellation() } finally { released = true }
            }, small, signal = signal)
        }
        started.await()
        signal.abort()
        assertFailsWith<CancellationException> { job.await() }
        assertTrue(released)
        assertEquals(2, s.getBranch().size)
    }

    @Test fun branchCollectionStopsAtSharedAncestorAndTreatsNullAsRoot() {
        val s = session()
        val old = s.leafId
        val root = s.getBranch().first().string("id")!!
        s.branch(root)
        val next = s.appendMessage(Message.user("alternative").fields)
        val result = collectEntriesForBranchSummary(s, old, next)
        assertEquals(root, result.commonAncestorId)
        assertEquals(old, result.entries.single().string("id"))
        assertEquals(2, collectEntriesForBranchSummary(s, old, null).entries.size)
        assertTrue(collectEntriesForBranchSummary(s, null, next).entries.isEmpty())
    }

    @Test fun branchSummaryHonorsEditsAndBudget() = runTest {
        val s = session()
        s.appendContextEdit(s.leafId!!, obj("""{"content":"done"}"""))
        val prepared = prepareBranchEntries(s.getBranch(), 1)
        assertEquals("done", Message(prepared.messages.single()).text)
        val summary = generateBranchSummary(s.getBranch(), Summarizer { prompt, _ ->
            assertContains(prompt, "[Assistant]: done")
            assertFalse(prompt.contains("answer"))
            answer("updated")
        })
        assertContains(summary.summary, "updated")
    }
}
