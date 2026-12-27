import { Agent, AgentSession as PortableSession, SessionManager, streamModel } from "./index.mjs";
import { getDefaultSessionDir } from "./session.mjs";
import { SettingsManager } from "./settings.mjs";
import { createReadTool, createWriteTool, createEditTool } from "./files.mjs";
import {
  createBashTool as bash, createFindTool, createGrepTool, createLsTool, createLocalBashOperations as localBash, getShellConfig,
} from "./process.mjs";
import { spawn } from "node:child_process";
import { createSessionBash } from "./bash-executor.mjs";
import { sessionModelOptions } from "./runtime.mjs";
import { loadSkills, loadPromptTemplates } from "./resources.mjs";
import { readFile } from "node:fs/promises";
import { JsTrustedToolSelection } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
export { createAgentSessionServices } from "./runtime.mjs";

// Explicitly importing this host opts into Pi's trusted local environment, including unrestricted Bash.
export const createLocalBashOperations = options => localBash({ trustedShell: true, ...options });
export const createBashTool = (cwd, options) => bash(cwd, {
  trustedShell: true, getShellConfig, ...options,
});
export { createBashTool as createBashToolDefinition };

// Bind PowerShell directly. The shared shell tool owns timeout, output limits and session context.
export function createPowerShellTool(cwd, options = {}) {
  const operations = options.operations ?? {
    exec(command, directory, { env, signal, onData }) {
      if (options.trustedShell === false) throw new Error("Local PowerShell requires trustedShell: true");
      return new Promise((resolve, reject) => {
        const executable = options.shellPath ?? (process.platform === "win32" ? "powershell.exe" : "pwsh");
        const child = spawn(executable, ["-NoProfile", "-NonInteractive", "-Command", command], {
          cwd: directory, signal, windowsHide: true, stdio: ["ignore", "pipe", "pipe"],
          env: { POWERSHELL_TELEMETRY_OPTOUT: "1", ...env },
        });
        child.once("error", reject);
        child.once("close", exitCode => resolve({ exitCode }));
        for (const stream of [child.stdout, child.stderr]) {
          stream.once("error", reject);
          stream.on("data", onData);
        }
      });
    },
  };
  const tool = bash(cwd, { ...options, operations });
  return { ...tool, name: "powershell", label: "powershell", promptSnippet: "Execute PowerShell commands",
    description: tool.description.replace("Bash", "PowerShell") };
}
export { createPowerShellTool as createPowerShellToolDefinition };

const factories = {
  read: createReadTool, bash: createBashTool, powershell: createPowerShellTool, edit: createEditTool, write: createWriteTool,
  grep: createGrepTool, find: createFindTool, ls: createLsTool,
};
export function createAllToolDefinitions(cwd, options) {
  return Object.fromEntries(Object.entries(factories).map(([name, factory]) => [name, factory(cwd, options?.[name])]));
}

// Direct SDK callers may bind a context factory. A session supplies its own per-call context.
export function wrapToolDefinition(definition, contextFactory) {
  return {
    ...definition,
    execute(id, args, signal, update, context) {
      return definition.execute(id, args, signal, update, context ?? contextFactory?.(id, signal));
    },
  };
}

export function createAllTools(cwd, options) {
  const entries = Object.entries(createAllToolDefinitions(cwd, options));
  return Object.fromEntries(entries.map(([name, definition]) => [name, wrapToolDefinition(definition)]));
}

// Discover text resources only. Executable extensions still require a loader supplied by the host.
function localResources(options) {
  let skills, prompts;
  function reload() {
    skills = loadSkills(options);
    const { templates, diagnostics } = loadPromptTemplates(options);
    prompts = { prompts: templates, diagnostics };
  }
  reload();
  return {
    reload, getSkills: () => skills, getPrompts: () => prompts,
    getAgentsFiles: () => ({ agentsFiles: [] }),
    getSystemPrompt: () => undefined, getAppendSystemPrompt: () => [],
  };
}

function hostOptions(options) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
  const base = { ...options, cwd };
  if (options.tools?.length && options.tools.every(tool => tool && typeof tool === "object")) {
    base.baseToolsOverride ??= Object.fromEntries(options.tools.map(tool => [tool.name, tool]));
    delete base.tools;
  }
  const selection = new JsTrustedToolSelection(base);
  const { allowedToolNames } = selection.config;
  const hostTools = Object.values(base.baseToolsOverride ?? (allowedToolNames?.length === 0
    ? {} : createAllToolDefinitions(cwd, options.toolOptions)));
  if (!options.noTools && base.baseToolsOverride == null) base.createSessionBash = createSessionBash;
  return { selection, hostTools, config: { ...base, ...selection.config, hostTools } };
}

export function trustedLocalApi(promptPresentation, services = {}) {
  class AgentSession extends PortableSession {
    constructor(options) {
      const { selection, hostTools, config } = hostOptions(options);
      super({ promptPresentation, readSkill: path => readFile(path, "utf8"), ...services, ...config });
      this.toolSelection = selection;
      selection.bind(this, hostTools, names => super.setActiveToolsByName(names));
    }
    setActiveToolsByName(names) {
      return super.setActiveToolsByName(this.toolSelection.select(names));
    }
    _emitExtensionEvent(event) {
      this.toolSelection?.beforeEvent(event);
      return super._emitExtensionEvent(event);
    }
  }

  async function createAgentSession(options = {}) {
    const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
    options = { ...options, settingsManager: options.settingsManager ?? SettingsManager.create(cwd, options.agentDir) };
    const sessionManager = options.sessionManager ?? SessionManager.create(cwd, getDefaultSessionDir(cwd, options.agentDir));
    const resourceLoader = options.resourceLoader ?? localResources({ ...options, cwd });
    options = await sessionModelOptions({ ...options, resourceLoader }, sessionManager);
    const agent = options.agent ?? new Agent({
      streamFn: options.streamFn ?? streamModel,
      getApiKey: options.getApiKey,
      sessionId: sessionManager.getSessionId(),
      initialState: { model: options.model, thinkingLevel: options.thinkingLevel ?? "off" },
      beforeToolCall: options.beforeToolCall,
      afterToolCall: options.afterToolCall,
    });
    const session = new AgentSession({ ...options, agent, sessionManager, cwd, resourceLoader,
      configureProvider: !options.agent });
    if (!options.model && !options.agent) agent.state.model = undefined;
    return { session, extensionsResult: session.extensionsResult,
      modelFallbackMessage: options.modelFallbackMessage };
  }
  function createAgentSessionFromServices({ services, ...options }) {
    return createAgentSession({ ...options, ...services });
  }
  return { AgentSession, createAgentSession, createAgentSessionFromServices };
}

export const { AgentSession, createAgentSession, createAgentSessionFromServices } = trustedLocalApi();
