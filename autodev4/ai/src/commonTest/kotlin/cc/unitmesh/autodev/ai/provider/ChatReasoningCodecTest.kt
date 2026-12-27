package cc.unitmesh.autodev.ai.provider

import kotlinx.serialization.json.*
import kotlin.test.*

class ChatReasoningCodecTest {
    private val encrypted = """{"type":"reasoning.encrypted","id":"c","data":"state","extra":{"keep":true}}"""

    @Test
    fun roundTripsStoredFormatsAndDetailExtensions() {
        fun checkStored(stored: String, value: ChatSignature) {
            assertEquals(value, decodeThinkingSignature(stored))
            assertEquals(stored, encodeThinkingSignature(value))
        }
        for (field in listOf("reasoning_content", "reasoning", "reasoning_text")) {
            checkStored(field, ChatSignature.Field(field))
        }
        checkStored("""{"reasoning_opaque":"o"}""", ChatSignature.Opaque("o"))
        checkStored("""{"field":"reasoning_text","reasoning_opaque":"o"}""", ChatSignature.Opaque("o", "reasoning_text"))
        val details = """[{"type":"reasoning.summary","summary":"s","id":null,"index":0},$encrypted]"""
        checkStored(details, ChatSignature.Details(Json.parseToJsonElement(details).jsonArray))
    }

    @Test
    fun rejectsUnknownFieldsAndEntireMalformedArrays() {
        for (signature in listOf(
            null, "", "content", "foreign", "[]", "[not json", "{not json", " [$encrypted]",
            """{"reasoning_opaque":""}""", """{"reasoning_opaque":true}""",
            """{"field":null,"reasoning_opaque":"o"}""", """{"field":"content","reasoning_opaque":"o"}""",
            """[$encrypted,{"type":"other"}]""", """[$encrypted,null]""",
            """[{"type":"reasoning.summary","summary":1}]""",
            """[{"type":"reasoning.text","text":"t","signature":false}]""",
            """[{"type":"reasoning.encrypted","data":"d","index":"1"}]""",
            """[{"type":"reasoning.encrypted","data":"d","index":01}]""",
            """[{"type":"reasoning.summary","summary":"s","extra":{"value":invalid}}]""",
            """[{"type":"reasoning.encrypted","data":"d","format":null}]""",
        )) assertNull(decodeThinkingSignature(signature), signature)
    }

    @Test
    fun legacyToolCallsRequireNonEmptyIdAndData() {
        assertEquals(Json.parseToJsonElement(encrypted).jsonObject, decodeLegacyToolCallReasoningDetail(encrypted))
        for (signature in listOf(
            null, "foreign", "[$encrypted]", """{"type":"reasoning.text","id":"c","text":"t"}""",
            """{"type":"reasoning.encrypted","id":"","data":"d"}""",
            """{"type":"reasoning.encrypted","id":"c","data":""}""",
            """{"type":"reasoning.encrypted","id":2,"data":"d"}""",
        )) assertNull(decodeLegacyToolCallReasoningDetail(signature), signature)
    }

    @Test
    fun onlyStreamsNormalizeSignatureOnlyText() {
        val stream = ChatStreamReasoning("openrouter")
        val detail = """{"type":"reasoning.text","text":null,"signature":"s","index":1}"""
        assertNull(decodeThinkingSignature("[$detail]"))
        fun read(item: String) = stream.read(Json.parseToJsonElement("""{"reasoning_details":[$item]}""").jsonObject)
        assertNull(read(detail))
        assertEquals("", stream.block().chatString("thinkingSignature"))
        assertNull(read("""{"type":"reasoning.text","text":"later","index":1}"""))
        val stored = stream.block(final = true).chatString("thinkingSignature")
        val details = assertIs<ChatSignature.Details>(decodeThinkingSignature(stored)).details
        assertEquals("later", details.single().jsonObject.chatString("text"))
        assertEquals("s", details.single().jsonObject.chatString("signature"))
    }
}
