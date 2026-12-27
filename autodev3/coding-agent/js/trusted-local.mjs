import { Agent, AgentSession as PortableSession, SessionManager, streamOpenAICompletions } from "./index.mjs";
import { getDefaultSessionDir } from "./session.mjs";
import { createReadTool, createWriteTool, createEditTool } from "./files.mjs";
import { createBashTool as bash, createFindTool, createGrepTool, createLsTool } from "./process.mjs";

// Explicitly importing this host opts into Pi's trusted local environment, including unrestricted Bash.
export const createBashTool = (cwd, options) => bash(cwd, { trustedShell: true, ...options });
export { createBashTool as createBashToolDefinition };

const factories = {
  read: createReadTool, bash: createBashTool, edit: createEditTool, write: createWriteTool,
  grep: createGrepTool, find: createFindTool, ls: createLsTool,
};
const defaults = ["read", "bash", "edit", "write"];

function hostOptions(options) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
  const base = { ...options, cwd };
  if (options.noTools === "all") return { ...base, baseToolsOverride: {}, allowedToolNames: [] };
  if (options.baseToolsOverride != null) return base;
  if (options.tools != null && options.tools.every(tool => typeof tool === "object")) {
    return { ...base, baseToolsOverride: Object.fromEntries(options.tools.map(tool => [tool.name, tool])) };
  }
  const hostTools = Object.entries(factories).map(([name, factory]) => {
    const tool = factory(cwd, options.toolOptions?.[name]);
    return { ...tool, promptSnippet: tool.promptSnippet ?? tool.description };
  });
  const defaultToolNames = options.noTools ? [] : options.tools ?? defaults;
  return { ...base, hostTools, defaultToolNames };
}

export function trustedLocalApi(promptPresentation) {
  class AgentSession extends PortableSession {
    constructor(options) {
      super({ promptPresentation, ...hostOptions(options) });
    }
  }

  async function createAgentSession(options = {}) {
    const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
    if (!options.agent && !options.model) throw new TypeError("A model or configured agent is required");
    const sessionManager = options.sessionManager ?? SessionManager.create(cwd, getDefaultSessionDir(cwd, options.agentDir));
    const agent = options.agent ?? new Agent({
      streamFn: options.streamFn ?? streamOpenAICompletions,
      getApiKey: options.getApiKey,
      sessionId: sessionManager.getSessionId(),
      initialState: { model: options.model, thinkingLevel: options.thinkingLevel ?? "off" },
      beforeToolCall: options.beforeToolCall,
      afterToolCall: options.afterToolCall,
    });
    const session = new AgentSession({ ...options, agent, sessionManager, cwd });
    return { session };
  }
  return { AgentSession, createAgentSession };
}

export const { AgentSession, createAgentSession } = trustedLocalApi();
