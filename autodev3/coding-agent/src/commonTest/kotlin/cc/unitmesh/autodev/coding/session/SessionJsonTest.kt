package cc.unitmesh.autodev.coding.session

import kotlin.test.*
import kotlinx.serialization.json.*

class SessionJsonTest {
    private val header = """{"type":"session","version":3,"id":"s"}"""
    private val root = """{"type":"message","id":"a","parentId":null,"message":{"role":"user","content":"before"}}"""

    private fun custom(value: String) =
        """{"type":"custom","id":"b","parentId":"a","customType":"state","data":$value}"""

    @Test
    fun invalidTokensCannotBecomeAnAppendParent() {
        val badValues = listOf(
            "oops", "NaN", "-Infinity", "undefined", "TRUE", "nul", "01", "-00", "+2", "0x1",
            ".4", "2.", "2e", "1E-", "[true,]", "[false null]", """{"k":oops,"k":1}""",
            """{"k":[false,{"v":invalid}]}""", "\"raw\tcontrol\"", "\"\u0000\"",
            "\"\\u123x\"", "\"\\q\"", "{\"bad\rkey\":true}", "\"unterminated",
        )
        for (value in badValues) assertNull(parseSessionLine(custom(value)), value)

        val records = parseSessionEntries(
            (listOf(header, root, "42", "[]", "null") + badValues.map(::custom)).joinToString("\r\n")
        )
        val session = SessionManager.inMemory(entries = records)
        assertEquals("a", session.leafId)
        val next = session.appendMessage(buildJsonObject {
            put("role", "user")
            put("content", "after")
        })
        assertEquals(listOf("a", next), session.getBranch().map { it.entryId })
        assertEquals(listOf("before", "after"), session.buildSessionContext().messages.map { it.text("content") })
    }

    @Test
    fun invalidVersionsNeverFallBackToReassigningIds() {
        for (version in listOf("null", "true", "{}", "0", "1.5", "\"old\"")) {
            val records = parseSessionEntries(header.replace(":3", ":$version") + "\n$root")
            assertFailsWith<IllegalArgumentException> { migrateSessionEntries(records) }
        }
        val current = parseSessionEntries(header.replace(":3", ":3e0") + "\n$root")
        assertSame(current, migrateSessionEntries(current))
    }

    @Test
    fun validEscapesAndNumbersSurvivePhysicalLineParsing() {
        val data = """[true,false,null,-0,1.2E+03,-1e-300,123456789012345678901,"\\\"\/\b\f\n\r\t\u0000\uD83C\uDF10",{"oops":"NaN"}]"""
        val record = custom(data)
        val records = parseSessionEntries("$header\r\n$root\n$record\r$record\n \t$record\r")
        assertEquals(listOf("s", "a", "b"), records.map { it.entryId })
        val values = records.last().getValue("data").jsonArray
        assertEquals("123456789012345678901", values[6].jsonPrimitive.content)
        assertEquals("\\\"/\b\u000c\n\r\t\u0000\uD83C\uDF10", values[7].jsonPrimitive.content)
        assertSame(records, migrateSessionEntries(records))
    }

    @Test
    fun syntacticallyValidButBrokenIdentitiesCannotReplaceTheTree() {
        val session = SessionManager.inMemory(entries = parseSessionEntries("$header\n$root"))
        for (record in listOf(
            "{}", header, root,
            """{"type":"custom","id":42,"parentId":"a"}""",
            """{"type":"custom","id":"b","parentId":true}""",
            """{"type":"custom","id":"b","parentId":"missing"}""",
        )) {
            val records = parseSessionEntries("$header\n$root\n$record")
            assertEquals(3, records.size)
            assertFailsWith<IllegalArgumentException> { session.loadEntries(records) }
            assertEquals("a", session.leafId)
        }
    }

    @Test
    fun legacyMigrationKeepsOffsetsAndBranchIdsAcrossBadLines() {
        val legacy = parseSessionEntries(
            """
            {"type":"session","id":"legacy"}
            {"type":"message","message":{"role":"hookMessage","content":"hook"}}
            {"type":"custom","data":oops}
            {"type":"compaction","firstKeptEntryIndex":1.0}
            """.trimIndent()
        )
        val upgraded = migrateSessionEntries(legacy)
        assertEquals("custom", upgraded[1].message?.text("role"))
        assertEquals("hookMessage", legacy[1].message?.text("role"))
        assertEquals(upgraded[1].entryId, upgraded[2].text("firstKeptEntryId"))
        assertEquals(upgraded[1].entryId, upgraded[2].text("parentId"))

        val v2 = parseSessionEntries(
            """{"type":"session","id":"legacy","version":2.0}""" + "\n$root\n" +
                custom("oops") + "\n" + custom("null")
        )
        assertEquals(listOf("a", "b"), SessionManager.inMemory(entries = v2).getBranch().map { it.entryId })
    }
}
