import { Agent } from "./agent.mjs";
import { AgentSession } from "./agent-session.mjs";
import { SessionManager } from "./session.mjs";
import { streamOpenAICompletions } from "../../ai/js/chat.mjs";

export { Agent, AgentSession, SessionManager, streamOpenAICompletions };
export * from "./files.mjs";
export * from "./process.mjs";
export * from "./messages.mjs";
export * from "./prompt.mjs";
export * from "./usage.mjs";

// Explicit tool registration lets the embedding host choose its own file and process capabilities.
export async function createAgentSession(options = {}) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(cwd);
  if (!options.agent && !options.model) throw new TypeError("A model or a configured agent is required");
  const agent = options.agent ?? new Agent({
    streamFn: options.streamFn ?? streamOpenAICompletions,
    getApiKey: options.getApiKey,
    sessionId: sessionManager.getSessionId(),
    initialState: { model: options.model, tools: options.tools ?? [], thinkingLevel: options.thinkingLevel ?? "off" },
    beforeToolCall: options.beforeToolCall,
    afterToolCall: options.afterToolCall,
  });
  const session = new AgentSession({ ...options, cwd, sessionManager, agent });
  return { session };
}
