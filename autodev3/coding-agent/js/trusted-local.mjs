import { Agent, AgentSession as PortableSession, SessionManager, streamOpenAICompletions } from "./index.mjs";
import { getDefaultSessionDir } from "./session.mjs";
import { createReadTool, createWriteTool, createEditTool } from "./files.mjs";
import { createBashTool as bash, createFindTool, createGrepTool, createLsTool } from "./process.mjs";
import { createSessionBash } from "./bash-executor.mjs";
import { readFile } from "node:fs/promises";

// Explicitly importing this host opts into Pi's trusted local environment, including unrestricted Bash.
export const createBashTool = (cwd, options) => bash(cwd, { trustedShell: true, ...options });
export { createBashTool as createBashToolDefinition };

const factories = {
  read: createReadTool, bash: createBashTool, edit: createEditTool, write: createWriteTool,
  grep: createGrepTool, find: createFindTool, ls: createLsTool,
};
const defaults = ["read", "bash", "edit", "write"];
const snippets = {
  read: "Read file contents", bash: "Execute bash commands (ls, grep, find, etc.)",
  edit: "Make precise file edits with exact text replacement, including multiple disjoint edits in one call",
  write: "Create or overwrite files", grep: "Search file contents for patterns (respects .gitignore)",
  find: "Find files by glob pattern (respects .gitignore)", ls: "List directory contents",
};

function hostOptions(options) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
  const base = { ...options, cwd };
  if (options.noTools === "all") return { ...base, baseToolsOverride: {}, allowedToolNames: [] };
  if (options.baseToolsOverride != null) return base;
  if (options.tools?.length && options.tools.every(tool => typeof tool === "object")) {
    return { ...base, baseToolsOverride: Object.fromEntries(options.tools.map(tool => [tool.name, tool])) };
  }
  const hostTools = Object.entries(factories).map(([name, factory]) => {
    const tool = factory(cwd, options.toolOptions?.[name]);
    return { ...tool, promptSnippet: tool.promptSnippet ?? snippets[name] };
  });
  const defaultToolNames = options.noTools ? [] : options.tools ?? defaults;
  return { ...base, hostTools, defaultToolNames, allowedToolNames: options.allowedToolNames ?? options.tools,
    createSessionBash: options.noTools ? undefined : createSessionBash };
}

export function trustedLocalApi(promptPresentation, services = {}) {
  class AgentSession extends PortableSession {
    constructor(options) {
      super({ promptPresentation, readSkill: path => readFile(path, "utf8"), ...services, ...hostOptions(options) });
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
