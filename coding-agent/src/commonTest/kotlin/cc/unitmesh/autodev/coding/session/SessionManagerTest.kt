package cc.unitmesh.autodev.coding.session

import kotlin.test.*
import kotlinx.serialization.json.*

class SessionManagerTest {
    private fun obj(source: String) = Json.parseToJsonElement(source).jsonObject
    private fun user(text: String) = buildJsonObject {
        put("role", "user")
        put("content", text)
        put("timestamp", 1)
    }

    @Test
    fun conversationKeepsEarlierTurnsAndAppliesOnlyTheSelectedBranchEdits() {
        val session = SessionManager.inMemory()
        val original = session.appendMessage(user("old"))
        session.appendMessage(user("sibling"))
        session.branch(original)
        session.appendContextEdit(original, user("revised"))
        val removed = session.appendMessage(user("omitted"))
        session.appendContextEdit(removed, null)
        session.appendMessage(obj("""{"role":"toolResult","content":"private result"}"""))
        val kept = session.appendMessage(user("recent"))
        val tip = session.appendCompaction("summary", kept, 30)
        val entries = session.getEntries()
        assertEquals(listOf(user("revised"), user("recent")), buildConversationMessages(entries, tip))
        assertEquals(listOf(user("old")), buildConversationMessages(entries, original))
        assertTrue(buildConversationMessages(entries, null).isEmpty())
        assertTrue(buildConversationMessages(entries, "missing").isEmpty())
    }

    @Test
    fun invalidNewIdDoesNotReplaceTheCurrentTree() {
        val session = SessionManager.inMemory("/work", "a.2-b_3")
        val root = session.appendMessage(user("keep"))
        for (id in listOf("", ".a", "a-", "_a", "a/b", "a\\b", "a b", "a\nb")) {
            assertFailsWith<IllegalArgumentException> { session.newSession(id) }
            assertEquals("a.2-b_3", session.sessionId)
            assertEquals(root, session.leafId)
        }
    }

    @Test
    fun listingCountsMessagesAndIndexesOnlyConversationText() {
        val session = SessionManager.inMemory()
        session.appendSessionInfo("title")
        val first = session.appendMessage(user("question"))
        val custom = session.appendCustomEntry("state", JsonPrimitive("private"))
        val answer = session.appendMessage(obj(
            """{"role":"assistant","timestamp":20,"content":[{"type":"text","text":"one"},{"type":"text","text":"two"}]}"""
        ))
        session.appendMessage(obj("""{"role":"toolResult","content":"output","timestamp":50}"""))
        session.appendSessionInfo(" ")
        val summary = SessionSummary()
        session.getEntries().forEach(summary::accept)
        assertEquals(first, session.getEntry(custom)?.text("parentId"))
        assertEquals(custom, session.getEntry(answer)?.text("parentId"))
        assertEquals(3, session.buildSessionContext().messages.size)
        assertNull(summary.name)
        assertEquals(3, summary.messageCount)
        assertEquals("question", summary.firstMessage)
        assertEquals("question one two", summary.allMessagesText)
        assertEquals(20L, summary.lastActivity)
    }

    @Test
    fun restoredBranchRetainsSiblingsAndAppendsFromLastRecord() {
        val original = SessionManager.inMemory("/work", "a-1")
        val root = original.appendMessage(user("question"))
        val abandoned = original.appendMessage(user("first answer"))
        val usage = obj("""{"input":12,"output":9}""")
        val summary = original.branchWithSummary(root, "first attempt", usage = usage)
        val records = listOf(original.header) + original.getEntries()

        val restored = SessionManager.inMemory("/other", "ignored", records)
        assertEquals("a-1", restored.sessionId)
        assertEquals("/work", restored.header.text("cwd"))
        assertEquals(summary, restored.leafId)
        assertEquals(abandoned, restored.leafEntry?.text("fromId"))
        assertEquals(usage, restored.leafEntry?.get("usage"))
        assertEquals(setOf(abandoned, summary), restored.getTree().single().children.map { it.entry.entryId }.toSet())
        val next = restored.appendMessage(user("another approach"))
        assertEquals(listOf(root, summary, next), restored.getBranch().map { it.entryId })
        assertEquals(listOf("user", "branchSummary", "user"), restored.buildSessionContext().messages.map { it.text("role") })
        assertEquals(3, original.entryCount)
    }

    @Test
    fun forkRewiresLabelBoundariesAndKeepsOnlyResolvedLabels() {
        val session = SessionManager.inMemory()
        val initial = session.sessionId
        val root = session.appendMessage(user("before"))
        val label = session.appendLabelChange(root, "old")
        val kept = session.appendMessage(user("retained"))
        val end = session.appendCompaction("brief", label, 30)
        val offPath = session.appendMessage(user("later"))
        session.appendLabelChange(offPath, "discard")
        val latest = session.appendLabelChange(root, "new")
        val time = session.getEntry(latest)?.text("timestamp")

        session.createBranchedSession(end)
        assertNotEquals(initial, session.sessionId)
        assertEquals(root, session.getEntry(kept)?.text("parentId"))
        assertEquals(kept, session.getEntry(end)?.text("firstKeptEntryId"))
        assertEquals("new", session.getLabel(root))
        assertEquals(time, session.getTree().single().labelTimestamp)
        assertNull(session.getLabel(offPath))
        assertEquals(1, session.getEntries().count { it.type == "label" })
        assertEquals("retained", session.buildSessionContext().messages.last().text("content"))
        session.appendLabelChange(root, null)
        assertNull(session.getTree().single().label)
        assertNull(session.getTree().single().labelTimestamp)
    }

    @Test
    fun replacementResetsDerivedStateAndHeaderlessDataStaysCurrent() {
        val session = SessionManager.inMemory()
        session.appendSessionInfo("  title\r\nline  ")
        session.appendCustomEntry("state")
        assertEquals("title line", session.sessionName)
        session.appendSessionInfo("  ")
        assertNull(session.sessionName)
        session.appendSessionInfo("title")
        val hook = obj("""{"type":"message","id":"x","parentId":null,"message":{"role":"hookMessage"}}""")
        session.loadEntries(listOf(hook), "copy")
        assertNull(session.sessionName)
        assertEquals(hook, session.leafEntry)
        val label = session.appendLabelChange("x", "checkpoint")
        session.loadEntries(session.getEntries())
        assertEquals(label, session.leafId)
        assertEquals("checkpoint", session.getLabel("x"))
        session.newSession()
        assertNull(session.getLabel("x"))
        assertNull(session.leafEntry)
        assertTrue(Regex("[a-f0-9]{8}-[a-f0-9]{4}-7[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}").matches(session.sessionId))
        assertFailsWith<IllegalArgumentException> { session.newSession("../bad") }
    }

    @Test
    fun migrationConvertsFileOffsetsAndPreservesV2Links() {
        val legacy = parseSessionEntries(
            """
            {"type":"session","id":"old"}
            {"type":"message","message":{"role":"hookMessage","content":"extension"}}
            {"type":"compaction","firstKeptEntryIndex":1,"summary":"brief"}
            incomplete
            """.trimIndent()
        )
        val upgraded = migrateSessionEntries(legacy)
        val first = upgraded[1].entryId
        assertEquals(8, first.length)
        assertEquals(JsonNull, upgraded[1]["parentId"])
        assertEquals(first, upgraded[2].text("parentId"))
        assertEquals(first, upgraded[2].text("firstKeptEntryId"))
        assertFalse("firstKeptEntryIndex" in upgraded[2])
        assertEquals(JsonPrimitive(3), upgraded.first()["version"])
        assertEquals("custom", upgraded[1].message?.text("role"))
        assertEquals("hookMessage", legacy[1].message?.text("role"))
        assertEquals(upgraded, migrateSessionEntries(upgraded))

        val v2 = listOf(
            obj("""{"type":"session","id":"old","version":2}"""),
            obj("""{"type":"message","id":"saved","parentId":null,"message":{"role":"hookMessage"}}"""),
        )
        val restored = SessionManager.inMemory(entries = v2)
        assertEquals("saved", restored.leafId)
        assertEquals("custom", restored.leafEntry?.message?.text("role"))
    }

    @Test
    fun checkpointReplaysSystemDeltasAndKeepsSettingsOutsideRetainedRange() {
        val session = SessionManager.inMemory()
        session.appendModelChange("old", "a")
        session.appendThinkingLevelChange("high")
        session.appendMessage(obj("""{"role":"system","content":"base","toolsAdded":[{"name":"a"}],"sections":{"x":"1"}}"""))
        session.appendMessage(obj("""{"role":"assistant","provider":"new","model":"b","content":[]}"""))
        val keep = session.appendCustomEntry("state")
        session.appendMessage(obj("""{"role":"system","content":"extra","toolsRemoved":[{"name":"a"}],"sections":{"x":null}}"""))
        session.appendCompaction("first", keep, 20)
        session.appendMessage(user("next"))
        session.appendCompaction("second", keep, 10)
        val context = session.buildSessionContext()
        assertEquals("high", context.thinkingLevel)
        assertEquals(obj("""{"provider":"new","modelId":"b"}"""), context.model)
        assertEquals(listOf("system", "compactionSummary", "user"), context.messages.map { it.text("role") })
        assertEquals("second", context.messages[1].text("summary"))
        assertEquals("base\n\nextra", context.messages.first().text("content"))
        assertFalse("toolsAdded" in context.messages.first())
        assertFalse("sections" in context.messages.first())
        assertEquals(keep, session.buildContextEntries()[1].entryId)
    }

    @Test
    fun editsAreBranchLocalAndPreserveRawSources() {
        val session = SessionManager.inMemory()
        val a = session.appendMessage(user("start"))
        val b = session.appendMessage(obj("""{"role":"assistant","content":null}"""))
        session.appendContextEdit(b, obj("""{"content":"edited"}"""))
        session.appendContextEdit(a, null)
        val projection = session.buildSessionProjection()
        assertEquals(JsonNull, projection.entries[1].sourceEntry.message?.get("content"))
        assertEquals(obj("""{"type":"text","text":"edited"}"""), projection.context.messages.single()["content"]?.jsonArray?.single())
        session.branch(b)
        assertEquals(2, session.buildSessionContext().messages.size)
        session.branch(a)
        assertFailsWith<IllegalArgumentException> { session.appendContextEdit(b, null) }
        session.resetLeaf()
        assertTrue(session.buildSessionContext().messages.isEmpty())
        assertTrue(buildContextEntries(session.getEntries(), null).isEmpty())
        session.appendMessage(user("new root"))
        assertEquals(2, session.getTree().size)
    }

    @Test
    fun failedWritesDoNotAdvanceTheLogOrPublishMetadata() {
        val session = SessionManager.inMemory()
        val root = session.appendMessage(user("original"))
        session.beforeAppend = { error("write failed") }
        assertFailsWith<IllegalStateException> { session.appendSessionInfo("pending") }
        assertFailsWith<IllegalStateException> { session.appendLabelChange(root, "pending") }
        assertFailsWith<IllegalStateException> { session.branchWithSummary(null, "pending") }
        assertEquals(root, session.leafId)
        assertEquals(1, session.entryCount)
        assertNull(session.sessionName)
        assertNull(session.getLabel(root))
        session.beforeAppend = null
        session.appendMessage(user("retry"))
        assertEquals(root, session.leafEntry?.text("parentId"))
    }

    @Test
    fun deepHistoryUsesIterativeTraversalAndStopsAtBrokenLinks() {
        val entries = List(12000) { i ->
            buildJsonObject {
                put("id", i.toString())
                put("parentId", (i - 1).toString())
                put("type", if (i == 1) "compaction" else "custom")
                if (i == 1) put("firstKeptEntryId", "0")
            }
        }
        assertEquals(entries.size, buildContextEntries(entries, "unknown").size)
        assertEquals("compactionSummary", buildSessionContext(entries).messages.single().text("role"))
        val cycle = obj("""{"id":"self","parentId":"self","type":"custom"}""")
        assertEquals(listOf(cycle), buildContextEntries(listOf(cycle)))
    }
}
