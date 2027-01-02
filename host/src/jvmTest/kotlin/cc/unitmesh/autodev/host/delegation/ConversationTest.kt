package cc.unitmesh.autodev.host.delegation

import cc.unitmesh.autodev.durable.InboxConflict
import cc.unitmesh.autodev.durable.MemoryDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.Path
import kotlin.test.*

class ConversationTest {
    private val origin = Origin("u", "workspace", "cli")
    private val binding = BindingRef("t3", "project", "v1")
    private val store = MemoryDurableStore()
    private var actions = Action.entries.toSet()
    private val calls = mutableListOf<Pair<String, JsonObject>>()
    private var readOnly = false
    private var revoke = false
    private var lost = false
    private var wrong = false
    private var sends = 0

    private val client = T3Client { method, params ->
        calls.add(method to params)
        val response = when (method) {
            "t3_thread_list" -> """{"projectId":"project","threads":[{"projectId":"project","threadId":"T"}],"nextCursor":2}"""
            "t3_thread_read" -> {
                if (revoke) actions = actions - Action.SEND
                """{"thread":{"projectId":"project","threadId":"T","providerInstanceId":"p","model":"m",
                    "readOnly":$readOnly,"archived":false},"earlierPosition":3,"items":[
                    {"sourceThreadId":"T","visibility":"local","runId":"2","type":"assistant_message","text":"two","status":"completed"},
                    {"sourceThreadId":"T","visibility":"local","runId":"1","type":"assistant_message","text":"late one","status":"completed"},
                    {"sourceThreadId":"X","visibility":"local","type":"assistant_message","text":"foreign"},
                    {"sourceThreadId":"T","visibility":"inherited","type":"user_message","text":"parent"}
                ]}"""
            }
            "t3_thread_send" -> {
                sends++
                if (lost) throw IOException("response lost")
                """{"threadId":"${if (wrong) "X" else "T"}","runId":"$sends","delivery":"started","status":"running"}"""
            }
            "t3_thread_wait" -> """{"threadId":"T","runId":${params["runId"]},"status":"completed"}"""
            else -> error(method)
        }
        Json.parseToJsonElement(response).jsonObject
    }
    private fun host() = DelegationService(store, AgentProviderRegistry(
        listOf(T3AgentProvider(binding, client, "p", "m")),
    ) { listOf(Grant(binding, actions)) })

    @Test fun openingIsReadOnlyAndHistoryIsScopedAndPaged() = runBlocking<Unit> {
        actions = setOf(Action.OBSERVE, Action.OPEN)
        val page = host().threads(origin, binding, PageRequest("1", 1))
        assertEquals("2", page.next)
        assertEquals(JsonPrimitive(1), calls.single().second["cursor"])
        val (chat, first) = host().open(origin, binding, page.threads.single().id)
        assertEquals(listOf("two", "late one"), first.messages.map { it.text })
        host().history(origin, chat, PageRequest(first.earlier))
        assertEquals(JsonPrimitive(3), calls.last().second["beforePosition"])
        assertFailsWith<AccessDenied> { host().send(origin, chat, "a", "one") }
        assertFailsWith<AccessDenied> { host().history(origin.copy(source = "other"), chat) }
        assertFailsWith<InvalidReceipt> { host().open(origin, binding, "foreign") }
        assertEquals(0, sends)
    }

    @Test fun queuedTurnsCannotLeapfrogAndLateAnswersStayWithTheirRun() = runBlocking<Unit> {
        val chat = host().open(origin, binding, "T").ref
        val a = host().send(origin, chat, "a", "one")
        val b = host().send(origin, chat, "b", "two")
        assertEquals(State.QUEUED, host().refresh(origin, b).state)
        assertEquals(1, host().drainOnce { _, error -> throw error })
        assertEquals(State.QUEUED, host().refresh(origin, b).state)
        assertEquals(State.COMPLETED, host().refresh(origin, a).state)
        List(4) { async(Dispatchers.Default) { host().refresh(origin, b) } }.awaitAll()
        assertEquals(2, sends)
        assertEquals(listOf(a.id, b.id), calls.filter { it.first == "t3_thread_send" }.map { it.second.text("clientRequestId") })
        assertEquals("two", host().result(origin, b).answer)
        assertEquals("late one", host().result(origin, a).answer)
        assertEquals("two", host().result(origin, b).answer)
        actions = actions - Action.OPEN
        assertFailsWith<AccessDenied> { host().result(origin, b) }
        assertFailsWith<AccessDenied> { host().history(origin, chat) }
    }

    @Test fun lostSecondReceiptBlocksNewTurnsAndNeverLooksUpLaunch() = runBlocking<Unit> {
        val chat = host().open(origin, binding, "T").ref
        val a = host().send(origin, chat, "a", "one")
        host().refresh(origin, a)
        host().refresh(origin, a)
        lost = true
        val b = host().send(origin, chat, "b", "two")
        assertFailsWith<IOException> { host().refresh(origin, b) }
        assertEquals(b, host().send(origin, chat, "b", "two"))
        assertFailsWith<InboxConflict> { host().send(origin, chat, "b", "different") }
        assertEquals(State.UNCONFIRMED, host().refresh(origin, b).state)
        val c = host().send(origin, chat, "c", "three")
        assertEquals(State.QUEUED, host().refresh(origin, c).state)
        assertTrue(calls.none { it.first == "t3_thread_list" })
        assertEquals(2, sends)
    }

    @Test fun guardRejectsRevocationReadOnlyAndForeignReceipt() = runBlocking<Unit> {
        val chat = host().open(origin, binding, "T").ref
        val ref = host().send(origin, chat, "a", "one")
        readOnly = true
        assertFailsWith<AccessDenied> { host().refresh(origin, ref) }
        readOnly = false
        revoke = true
        assertFailsWith<AccessDenied> { host().refresh(origin, ref) }
        assertEquals(0, sends)
        revoke = false
        actions = Action.entries.toSet()
        wrong = true
        assertFailsWith<InvalidReceipt> { host().refresh(origin, ref) }
        assertEquals(State.UNCONFIRMED, host().refresh(origin, ref).state)
        assertEquals(1, sends)
    }

    @Test fun codexChecksCwdBeforeResumeAndAgainBeforeStart() = runBlocking<Unit> {
        val methods = mutableListOf<String>()
        var cwd = "/other"
        val provider = CodexConversationProvider(binding, Path.of("/work"), CodexRpc { method, _ ->
            methods.add(method)
            buildJsonObject {
                putJsonObject("thread") {
                    put("id", "T")
                    put("cwd", if (method == "thread/resume") "/other" else cwd)
                    put("source", "cli")
                    put("ephemeral", false)
                }
            }
        })
        val key = ExecutionRef("ext-" + "1".repeat(64))
        assertFailsWith<AccessDenied> { provider.send("T", key, "x") { fail() } }
        cwd = "/work"
        assertFailsWith<AccessDenied> { provider.send("T", key, "x") { fail() } }
        assertEquals(listOf("thread/read", "thread/read", "thread/resume"), methods)
    }
}
