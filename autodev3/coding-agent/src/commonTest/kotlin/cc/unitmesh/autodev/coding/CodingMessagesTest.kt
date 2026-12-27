package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.textBlock
import kotlin.test.*
import kotlinx.serialization.json.*

class CodingMessagesTest {
    private val timestamp = "1970-01-01T01:00:00.123+01:00"
    private fun obj(source: String) = Json.parseToJsonElement(source).jsonObject

    @Test fun summaryFactoriesKeepSourceFieldsAndProjectDistinctClosingTags() {
        val branch = createBranchSummaryMessage("fork", "previous", timestamp)
        val compact = createCompactionSummaryMessage("history", 4500, timestamp)
        assertEquals(obj("""{"role":"branchSummary","summary":"fork","fromId":"previous","timestamp":123}"""), branch.fields)
        assertEquals(JsonNull, createBranchSummaryMessage("", null, timestamp).fields["fromId"])
        assertEquals(obj("""{"role":"compactionSummary","summary":"history","tokensBefore":4500,"timestamp":123}"""), compact.fields)

        val users = convertToLlm(listOf(branch, compact))
        assertEquals(BRANCH_SUMMARY_PREFIX + "fork</summary>", users[0].text)
        assertEquals(COMPACTION_SUMMARY_PREFIX + "history\n</summary>", users[1].text)
        for (user in users) {
            assertEquals(setOf("role", "content", "timestamp"), user.fields.keys)
            assertEquals("user", user.role)
            assertEquals(JsonPrimitive(123), user.fields["timestamp"])
        }
    }

    @Test fun customContentSurvivesWithoutExtensionMetadata() {
        val details = obj("""{"private":"state"}""")
        val blocks = JsonArray(listOf(textBlock("caption"), obj("""{"type":"image","data":"AQ==","mimeType":"image/png"}""")))
        val hidden = createCustomMessage("note", JsonPrimitive("hello"), false, details, timestamp)
        val visible = createCustomMessage("image", blocks, true, null, timestamp)
        assertEquals("custom", hidden.role)
        assertEquals(JsonPrimitive("note"), hidden.fields["customType"])
        assertEquals(JsonPrimitive(false), hidden.fields["display"])
        assertSame(details, hidden.fields["details"])
        assertFalse("details" in visible.fields)

        val users = codingMessages(listOf(hidden, visible))
        assertEquals(obj("""{"role":"user","content":[{"type":"text","text":"hello"}],"timestamp":123}"""), users[0].fields)
        assertSame(blocks, users[1].content)
        assertEquals(setOf("role", "content", "timestamp"), users[1].fields.keys)
    }

    @Test fun modelRolesKeepIdentityAndOrderAroundExcludedAndUnknownMessages() {
        val model = listOf("system", "user", "assistant", "toolResult").map {
            Message(buildJsonObject { put("role", it); put("providerField", "kept") })
        }
        val hidden = Message(obj("""{"role":"bashExecution","excludeFromContext":true,"command":"private"}"""))
        val unknown = Message(obj("""{"role":"journal","content":"private"}"""))
        val bash = Message(obj("""{"role":"bashExecution","command":"pwd","output":"/work","exitCode":0,"timestamp":9}"""))
        val history = model.take(2) + hidden + model.drop(2) + unknown + bash
        val result = convertToLlm(history)
        assertEquals(result, codingMessages(history))
        assertEquals(5, result.size)
        model.forEachIndexed { i, message -> assertSame(message, result[i]) }
        assertEquals("Ran `pwd`\n```\n/work\n```", result.last().text)
        assertEquals(JsonPrimitive(9), result.last().fields["timestamp"])
    }

    @Test fun cancellationOverridesExitCodeAndTruncationPrefersANonemptyPath() {
        val failed = obj("""{"command":"build","output":"","exitCode":7}""")
        assertEquals("Ran `build`\n(no output)\n\nCommand exited with code 7", bashExecutionToText(failed))
        val cancelled = obj("""{"command":"build","cancelled":true,"exitCode":7,"truncated":true,"fullOutputPath":"","fullOutputError":"disk full"}""")
        assertEquals(
            "Ran `build`\n(no output)\n\n(command cancelled)\n\n[Output truncated. Could not save the full output: disk full]",
            bashExecutionToText(cancelled),
        )
        assertEquals("Output truncated", bashTruncationNote(obj("""{"fullOutputError":""}""")))
        assertEquals("Output truncated. Full output: log", bashTruncationNote(
            obj("""{"fullOutputPath":"log","fullOutputError":"ignored"}""")
        ))
    }
}
