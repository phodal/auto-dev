import { Agent } from "./agent.mjs";
import { AgentSession } from "./agent-session.mjs";
import { SessionManager } from "./session-core.mjs";
import { streamModel } from "./providers.mjs";
import { processImage, normalizeToolResultImages } from "./image-normalization.mjs";
import { sessionModelOptions } from "./session-model-options.mjs";

// Explicit tool registration lets the embedding host choose its own file and process capabilities.
export async function createAgentSession(options = {}) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? ".";
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(cwd);
  if ((options.modelRuntime || (!options.model && options.resourceLoader)) && !options.agent) {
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
