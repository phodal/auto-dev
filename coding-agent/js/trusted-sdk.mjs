import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof kotlin.JsExtensionLoader !== "function" || typeof kotlin.JsExtensionDiscovery !== "function") {
  throw new Error("Compiled Kotlin coding-agent SDK is required");
}

const boundAgentDir = new URL(import.meta.url).searchParams.get("agentDir");

export const CONFIG_DIR_NAME = ".pi";

/** Host-bound agent directory for this SDK import. Does not read process env. */
export function getAgentDir() {
  if (!boundAgentDir) throw new Error("getAgentDir requires the host agentDir");
  return boundAgentDir;
}

export { Agent } from "./agent.mjs";
export { AgentSession } from "./agent-session.mjs";
export { SessionManager, CURRENT_SESSION_VERSION } from "./session.mjs";
export { createAgentSession } from "./index.mjs";
export { SettingsManager } from "./settings.mjs";
export { convertToLlm } from "./messages.mjs";
export { createReadTool, createWriteTool, createEditTool } from "./files.mjs";
export { createBashTool, createFindTool, createGrepTool, createLsTool } from "./process.mjs";
export {
  createExtensionRuntime, ExtensionRunner, loadExtensionFromFactory, createExtensionResourceLoader,
} from "./extensions.mjs";
export { discoverAndLoadExtensions, loadExtensions } from "./trusted-extensions.mjs";
