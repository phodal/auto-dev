package cc.unitmesh.autodev.coding.usage

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlin.test.*
import kotlinx.serialization.json.*

class SessionStatsTest {
    private val model = Model("m", "p", "test")
    private val manager = SessionManager.inMemory(id = "stats")

    private fun answer(input: Int, reason: StopReason = StopReason.STOP, total: Int = input) =
        Message.assistant(model, listOf(textBlock("done")), reason, buildJsonObject {
            put("input", input)
            put("totalTokens", total)
        })

    @Test fun distinguishesMissingWindowFromAnEmptyContext() {
        assertNull(getSessionStats(manager).contextUsage)
        assertNull(getContextUsage(manager, 0))
        assertNull(getContextUsage(manager, -1))
        assertEquals(ContextUsage(0, 128, 0.0), getContextUsage(manager, 128))
        manager.appendMessage(Message.user("hello").fields)
        assertEquals(ContextUsage(2, 8, 25.0), getContextUsage(manager, 8))
    }

    @Test fun countsRawMessagesAndOnlyTopLevelAssistantCalls() {
        fun append(json: String) = manager.appendMessage(Json.parseToJsonElement(json).jsonObject)
        append("""{"role":"system","content":"policy"}""")
        append("""{"role":"user","content":"go","usage":{"input":1000}}""")
        append("""{"role":"assistant","content":[{"type":"toolCall"},{"type":"text"},{"type":"toolCall"}],
            "usage":{"input":10,"totalTokens":200}}""")
        append("""{"role":"toolResult","content":"ok","nestedCalls":{"calls":[{"type":"toolCall"}]},
            "usage":{"output":2,"cost":{"total":0.5}}}""")
        append("""{"role":"toolResult","content":[]}""")
        manager.appendCustomEntry("metadata", JsonPrimitive("ignored"))
        val stats = getSessionStats(manager, 100, "log.jsonl")
        assertEquals(SessionStats("log.jsonl", "stats", 1, 1, 2, 2, 5, SessionTokens(10, 2, 0, 0),
            0.5, ContextUsage(201, 100, (201.0 / 100) * 100)), stats)
        assertEquals(getContextUsage(manager, 100), stats.contextUsage)
    }

    @Test fun switchingBranchesOnlyChangesContext() {
        val root = manager.appendMessage(Message.user("go").fields)
        val first = manager.appendMessage(answer(200).fields)
        manager.branch(root)
        manager.appendMessage(answer(25).fields)
        val stats = getSessionStats(manager, 400)
        assertEquals(ContextUsage(25, 400, 6.25), stats.contextUsage)
        assertEquals(225L, stats.tokens.total)
        manager.branch(first)
        assertEquals(stats.copy(contextUsage = ContextUsage(200, 400, 50.0)), getSessionStats(manager, 400))
    }

    @Test fun compactionRequiresFreshVisibleUsageOnTheActiveBranch() {
        manager.appendMessage(answer(180000).fields)
        val keep = manager.appendMessage(Message.user("next").fields)
        manager.appendMessage(answer(195000).fields)
        manager.appendCompaction("short", keep, 195000)
        val unknown = ContextUsage(null, 200000, null)
        assertEquals(375000L, getSessionStats(manager).tokens.input)
        assertEquals(unknown, getSessionStats(manager, 200000).contextUsage)
        manager.appendMessage(answer(500, StopReason.ERROR).fields)
        manager.appendMessage(answer(600, StopReason.ABORTED).fields)
        manager.appendMessage(answer(0).fields)
        assertEquals(unknown, getContextUsage(manager, 200000))

        val fresh = manager.appendMessage(answer(25000, total = 0).fields)
        assertEquals(ContextUsage(25000, 200000, 12.5), getContextUsage(manager, 200000))
        manager.appendMessage(Message.user("continue").fields)
        manager.appendMessage(answer(0).fields)
        assertEquals(25003, getContextUsage(manager, 200000)?.tokens)
        manager.appendContextEdit(fresh, null)
        assertEquals(unknown, getContextUsage(manager, 200000))
        assertEquals(401100L, getSessionStats(manager).tokens.input)

        val latest = manager.appendMessage(answer(700).fields)
        manager.appendCompaction("again", latest, 700)
        assertEquals(unknown, getContextUsage(manager, 200000))
    }

    @Test fun editsInvalidateUsageWithoutRemovingCharges() {
        val user = manager.appendMessage(Message.user("long prompt").fields)
        val reply = answer(900)
        val assistant = manager.appendMessage(reply.fields)
        assertEquals(1, estimateMessagesTokens(listOf(reply)))
        manager.appendContextEdit(user, null)
        assertEquals(ContextUsage(1, 100, 1.0), getContextUsage(manager, 100))
        manager.appendContextEdit(assistant, null)
        assertEquals(ContextUsage(0, 100, 0.0), getContextUsage(manager, 100))
        assertEquals(900L, getSessionStats(manager).tokens.total)
    }
}
