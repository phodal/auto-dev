import { Agent } from "./agent.mjs";
import { AgentSession } from "./agent-session.mjs";
import { SessionManager } from "./session.mjs";
import { streamOpenAICompletions } from "../../ai/js/chat.mjs";
import { streamOpenAIResponses } from "../../ai/js/responses.mjs";
import { streamAnthropic, streamSimpleAnthropic } from "../../ai/js/anthropic.mjs";
import { streamSimpleMistral } from "../../ai/js/mistral.mjs";
import { streamPiMessages } from "../../ai/js/pi-messages.mjs";
import { streamOpenAICodexResponses } from "../../ai/js/codex-responses.mjs";

export { Agent, AgentSession, SessionManager, streamOpenAICompletions, streamOpenAIResponses, streamAnthropic };
export { streamSimpleMistral, streamPiMessages, streamOpenAICodexResponses };
export * from "./files.mjs";
export * from "./process.mjs";
export * from "./messages.mjs";
export * from "./prompt.mjs";
export * from "./usage.mjs";
export * from "./json-events.mjs";
export * from "./image-normalization.mjs";
import { processImage, normalizeToolResultImages } from "./image-normalization.mjs";
export * from "./model-resolver.mjs";

// Resolve at request time so a model switch also changes the wire protocol.
export function streamModel(model, context, options) {
  switch (model.api) {
    case "openai-completions": return streamOpenAICompletions(model, context, options);
    case "openai-responses": return streamOpenAIResponses(model, context, options);
    case "anthropic-messages": return streamSimpleAnthropic(model, context, options);
    case "mistral-conversations": return streamSimpleMistral(model, context, options);
    case "pi-messages": return streamPiMessages(model, context, options);
    case "openai-codex-responses": return streamOpenAICodexResponses(model, context, options);
    default: throw new TypeError("Unsupported model API");
  }
}

// Explicit tool registration lets the embedding host choose its own file and process capabilities.
export async function createAgentSession(options = {}) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(cwd);
  if ((options.modelRuntime || (!options.model && options.resourceLoader)) && !options.agent) {
    const { sessionModelOptions } = await import("./runtime.mjs");
    options = await sessionModelOptions(options, sessionManager);
  }
  if (!options.agent && !options.model) throw new TypeError("A model or a configured agent is required");
  const agent = options.agent ?? new Agent({
    streamFn: options.streamFn ?? streamModel,
    getApiKey: options.getApiKey,
    sessionId: sessionManager.getSessionId(),
    initialState: { model: options.model, thinkingLevel: options.thinkingLevel ?? "off" },
    beforeToolCall: options.beforeToolCall,
    afterToolCall: options.afterToolCall,
  });
  const session = new AgentSession({ processImage, normalizeToolResultImages, ...options, cwd, sessionManager, agent,
    // Install the host loadout when binding the session. Constructor tools are a pre-existing
    // Agent baseline and are not included in the first journal delta.
    hostTools: options.hostTools ?? (options.agent ? undefined : options.tools),
    configureProvider: options.configureProvider ?? !options.agent,
    customStream: options.customStream ?? options.streamFn != null,
  });
  return { session, extensionsResult: session.extensionsResult, modelFallbackMessage: options.modelFallbackMessage };
}
