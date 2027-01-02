package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*

/** Stateless protocol adapters. The caller supplies credentials and a target for each request. */
enum class ModelProtocol(
    val api: String,
    val provider: String,
    val requiresToken: Boolean = false,
    internal val open: (ChatHttpTransport) -> ModelStream,
) {
    CHAT("openai-completions", "openai-compatible", open = { OpenAIChatCompletions(it) }),
    RESPONSES("openai-responses", "openai-compatible", open = { OpenAIResponses(it) }),
    ANTHROPIC("anthropic-messages", "anthropic-compatible", open = { AnthropicMessages(it) }),
    MISTRAL("mistral-conversations", "mistral", true, { MistralConversations(it) }),
    PI("pi-messages", "pi", true, { PiMessages(it) }),
    CODEX("openai-codex-responses", "openai-codex", true, { CodexResponses(it) }),
    GEMINI("google-generative", "google", true, { GeminiMessages(it) });

    companion object {
        fun find(api: String) = entries.firstOrNull { it.api == api }
    }
}

/**
 * Choose the protocol after prepareRequest, including when a host changes the model between turns.
 * One immutable registry per host keeps credentials and registrations out of process-wide state.
 */
class ModelStreams(streams: Map<String, ModelStream>) : ModelStream {
    private val routes = streams.toMap()

    init {
        require(routes.keys.none { it.isBlank() }) { "Empty model API" }
    }

    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        val selected = requireNotNull(routes[request.model.api]) { "Unsupported model API" }
        return selected.stream(request, emit)
    }

    /** Use when a host supplies a fixed credential. Changing the route needs a fresh binding. */
    fun boundTo(model: Model): ModelStream {
        require(model.api in routes) { "Unsupported model API" }
        return ModelStream { request, emit ->
            val target = request.model
            require(target.provider == model.provider && target.api == model.api &&
                target.fields["baseUrl"] == model.fields["baseUrl"] && target.fields["headers"] == model.fields["headers"]
            ) { "Model target changed" }
            stream(request, emit)
        }
    }

    companion object {
        fun builtIn(transport: ChatHttpTransport = platformChatTransport()) =
            ModelStreams(ModelProtocol.entries.associate { it.api to it.open(transport) })
    }
}
