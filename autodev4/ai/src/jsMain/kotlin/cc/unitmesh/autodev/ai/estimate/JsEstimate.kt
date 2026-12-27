@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.estimate

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import kotlin.js.json
import kotlinx.serialization.json.*

private fun decode(value: dynamic): JsonElement = Json.parseToJsonElement(JSON.stringify(value))
private fun JsonElement.export(): dynamic = JSON.parse<dynamic>(toString())

private fun history(context: dynamic): List<Message> {
    val messages = context.messages ?: context
    return List(messages.length as Int) { Message(decode(messages[it]).jsonObject) }
}

@JsExport fun jsCalculateContextTokens(usage: dynamic) = calculateContextTokens(decode(usage).jsonObject)
@JsExport fun jsEstimateTextTokens(text: String) = estimateTextTokens(text)
@JsExport fun jsEstimateTextAndImageContentTokens(content: dynamic) = estimateTextAndImageContentTokens(decode(content))
@JsExport fun jsEstimateMessageTokens(message: dynamic) = estimateMessageTokens(Message(decode(message).jsonObject))

@JsExport
fun jsEstimateContextTokens(context: dynamic): dynamic {
    val estimate = estimateContextTokens(history(context))
    return json(
        "tokens" to estimate.tokens, "usageTokens" to estimate.usageTokens,
        "trailingTokens" to estimate.trailingTokens, "lastUsageIndex" to estimate.lastUsageIndex,
    )
}

@JsExport
fun jsClampMaxTokensToContext(model: dynamic, context: dynamic, maxTokens: Int) =
    clampMaxTokensToContext(Model(decode(model).jsonObject), history(context), maxTokens)

@JsExport
fun jsResolveSamplingParams(model: dynamic, thinkingLevel: String, requestParams: dynamic = undefined): dynamic {
    val params = if (requestParams == null) null else decode(requestParams).jsonObject
    return resolveSamplingParams(Model(decode(model).jsonObject), thinkingLevel, params)?.export() ?: undefined
}

@JsExport
fun jsBuildBaseOptions(
    model: dynamic,
    context: dynamic,
    options: dynamic = undefined,
    apiKey: String? = null,
): dynamic {
    // Only the computed fields cross the JSON boundary. Preserve live JS objects and callbacks.
    val inputs = json(
        "reasoning" to options?.reasoning, "samplingParams" to options?.samplingParams,
        "maxTokens" to options?.maxTokens, "apiKey" to options?.apiKey,
    )
    val base = buildBaseOptions(Model(decode(model).jsonObject), history(context), decode(inputs).jsonObject, apiKey)
    val result = base.export()
    for (key in baseOptionKeys) result[key] = if (options == null) undefined else options[key]
    return result
}
