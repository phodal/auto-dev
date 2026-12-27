@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.js.json

@JsExport
fun jsDecodeThinkingSignature(signature: dynamic): dynamic =
    when (val value = decodeThinkingSignature(signature as? String)) {
        is ChatSignature.Field -> json("kind" to "field", "field" to value.field)
        is ChatSignature.Details -> json("kind" to "details", "details" to providerJson(value.details))
        is ChatSignature.Opaque -> json("kind" to "opaque", "opaque" to value.opaque).apply {
            value.field?.let { this["field"] = it }
        }
        null -> undefined
    }

@JsExport
fun jsEncodeThinkingSignature(signature: dynamic): dynamic {
    if (signature == null || jsTypeOf(signature) != "object") return undefined
    val value = try {
        Json.parseToJsonElement(JSON.stringify(signature)) as? JsonObject
    } catch (_: Throwable) {
        null
    } ?: return undefined
    val decoded = when (value.chatString("kind")) {
        "field" -> value.chatString("field")?.takeIf { it in chatReasoningFields }?.let { ChatSignature.Field(it) }
        "details" -> detailsSignature(value["details"])
        "opaque" -> value.opaqueSignature("opaque")
        else -> null
    } ?: return undefined
    return encodeThinkingSignature(decoded)
}

@JsExport
fun jsDecodeLegacyToolCallReasoningDetail(thoughtSignature: dynamic): dynamic =
    decodeLegacyToolCallReasoningDetail(thoughtSignature as? String)?.let { providerJson(it) } ?: undefined
