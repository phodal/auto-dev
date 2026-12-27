package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.buildBaseOptions
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import cc.unitmesh.autodev.ai.identity.ClientIdentityTarget
import cc.unitmesh.autodev.ai.identity.getIdentityHeaders
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

/** Build one full request for both transports. Credentials are supplied by the host for this request only. */
internal class CodexRequest(private val request: ModelRequest, private val simple: Boolean) {
    private val model = request.model
    private val options = request.options
    private val history = ResponsesHistory(request)
    private val levels = model.fields["thinkingLevelMap"] as? JsonObject
    private val reasoning = model.fields.enabled("reasoning")
    private val session = request.sessionId?.takeIf {
        it.isNotBlank() && options.string("cacheRetention") != "none"
    }?.responsesText(64)
    val grammarProperties get() = history.grammarProperties

    private val requested = options.string("reasoningEffort") ?: when {
        !simple -> null
        request.thinkingLevel != "off" -> effectiveLevel(model, request.thinkingLevel).takeUnless { it == "off" }
        reasoning -> "none"
        else -> null
    }
    private val effort = when (requested) {
        "none", null -> when {
            levels?.get("off") == JsonNull || requested == null && !reasoning -> null
            else -> levels?.string("off") ?: "none"
        }
        else -> levels?.string(requested) ?: requested
    }
    val updateEffort = effort?.takeIf { requested != null && history.compat.enabled("supportsMidConvoEffort") }

    fun http(): ChatHttpRequest {
        val token = requireNotNull(options.string("apiKey")).also { require(it.isNotBlank() && it.none(Char::isWhitespace)) }
        val account = options.string("accountId") ?: routingAccount(token)
        require(account.isNotBlank() && account.none(Char::isWhitespace))
        val prompt = history.prompt(updateEffort, codex = true)
        val body = buildJsonObject {
            put("model", model.id)
            put("stream", true)
            put("store", false)
            put("input", prompt.input)
            putJsonObject("text") { put("verbosity", options.string("textVerbosity") ?: "low") }
            putJsonArray("include") { add("reasoning.encrypted_content") }
            put("tool_choice", options["toolChoice"] ?: JsonPrimitive("auto"))
            put("parallel_tool_calls", true)
            if (prompt.tools.isNotEmpty()) put("tools", prompt.tools)
            session?.let { put("prompt_cache_key", it) }
            options["temperature"]?.let { put("temperature", it) }
            options["serviceTier"]?.let { put("service_tier", it) }
            if (history.compat.enabled("supportsMaxOutputTokens", true)) {
                val resolved = if (simple) request.buildBaseOptions() else options
                resolved.string("maxTokens")?.toIntOrNull()?.takeIf { it > 0 }?.let {
                    put("max_output_tokens", maxOf(16, it))
                }
            }
            // The earliest retained assistant effort stays in the request. Later changes live in input.
            (prompt.effortBaseline ?: effort)?.let { level ->
                putJsonObject("reasoning") {
                    put("effort", level)
                    if (requested != null) put("summary", options.string("reasoningSummary") ?: "auto")
                }
            }
        }
        return ChatHttpRequest(codexUrl(model.fields.string("baseUrl")), headers(token, account), body.toString())
    }

    private fun headers(token: String, account: String): Map<String, String> = buildMap {
        put("originator", options.string("originator") ?: "autodev")
        val target = ClientIdentityTarget(model.provider, model.fields.string("baseUrl").orEmpty())
        getIdentityHeaders(target, options["identity"] as? JsonObject).forEach { (name, value) -> put(name.lowercase(), value) }
        for (source in listOf(model.fields, options)) {
            for ((name, value) in (source["headers"] as? JsonObject).orEmpty()) {
                if (value == JsonNull) remove(name.lowercase()) else put(name.lowercase(), value.jsonPrimitive.content)
            }
        }
        put("authorization", "Bearer $token")
        put("chatgpt-account-id", account)
        put("openai-beta", "responses=experimental")
        put("accept", "text/event-stream")
        put("content-type", "application/json")
        if (session != null) {
            put("session-id", session)
            put("x-client-request-id", session)
        }
        require(all { (name, value) ->
            name.isNotBlank() && name.none { it <= ' ' || it == ':' } && value.none { it == '\r' || it == '\n' }
        })
    }
}

private fun codexUrl(url: String?): String {
    val root = url?.trim()?.takeIf { it.isNotEmpty() }?.trimEnd('/') ?: "https://chatgpt.com/backend-api"
    require(root.startsWith("https://") || root.startsWith("http://"))
    require(root.none { it <= ' ' || it == '?' || it == '#' || it == '\\' })
    val authority = root.substringAfter("://").substringBefore('/')
    require(authority.isNotBlank() && '@' !in authority)
    return when {
        root.endsWith("/codex/responses") -> root
        root.endsWith("/codex") -> "$root/responses"
        else -> "$root/codex/responses"
    }
}

// This unverified routing hint is never an authorization decision or an authenticated identity.
// Hosts with opaque credentials pass accountId explicitly.
private fun routingAccount(token: String): String {
    val parts = token.split('.', limit = 4)
    require(parts.size == 3 && parts.none(String::isEmpty) && parts[1].length <= 65_536)
    val payload = parts[1].replace('-', '+').replace('_', '/')
    val data = Base64.decode(payload.padEnd((payload.length + 3) / 4 * 4, '='))
    val fields = Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)).jsonObject
    val claim = fields.getValue("https://api.openai.com/auth").jsonObject.getValue("chatgpt_account_id")
    require(claim is JsonPrimitive && claim.isString)
    return claim.content
}
