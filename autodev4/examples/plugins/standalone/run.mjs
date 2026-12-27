import { basename, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { discoverAndLoadExtensions } from "../../../coding-agent/js/trusted-extensions.mjs";
import { ExtensionRunner } from "../../../coding-agent/js/extensions.mjs";
import { SessionManager } from "../../../coding-agent/js/session.mjs";
import { ModelRuntime } from "../../../coding-agent/js/model-runtime.mjs";

const root = fileURLToPath(new URL(".", import.meta.url));
const cwd = root;
const agentDir = root;
const notes = [];

const actions = {
  sendMessage() {}, sendUserMessage() {}, appendEntry() {}, appendUsage() {},
  setSessionName() {}, getSessionName() { return undefined; }, setLabel() {},
  getActiveTools() { return []; }, getAllTools() { return []; }, getSettings() { return {}; },
  setActiveTools() {}, refreshTools() {}, getCommands() { return []; },
  async setModel() { return false; }, getThinkingLevel() { return "off"; }, setThinkingLevel() {},
};
const contextActions = {
  getModel() { return undefined; }, isIdle() { return true; }, isProjectTrusted() { return true; },
  getSignal() { return undefined; }, abort() {}, hasPendingMessages() { return false; },
  shutdown() {}, getContextUsage() { return undefined; }, compact() {},
  getSystemPrompt() { return ""; }, getScopedModels() { return []; },
};

function inside(parent, child) {
  const rel = relative(resolve(parent), resolve(child));
  return rel === "" || (!rel.startsWith("..") && rel !== "..");
}

let loaded;
let runner;
const modelRegistry = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
try {
  loaded = await discoverAndLoadExtensions([], cwd, agentDir, { sdkImport: true });
  if (loaded.errors.length) throw new Error(loaded.errors[0].error);
  if (loaded.extensions.length !== 1) throw new Error("Expected one discovered extension");
  const extension = loaded.extensions[0];
  if (!inside(join(agentDir, "extensions"), extension.path) || basename(extension.path) !== "local.mjs") {
    throw new Error("Discovered a module outside this example: " + extension.path);
  }

  const sessionManager = SessionManager.inMemory(cwd);
  await modelRegistry.startup();
  runner = new ExtensionRunner(loaded.extensions, loaded.runtime, cwd, sessionManager, modelRegistry);
  runner.bindCore(actions, contextActions);
  runner.bindCommandContext({
    waitForIdle: async () => {},
    newSession: async () => ({ cancelled: false }),
    fork: async () => ({ cancelled: false }),
    navigateTree: async () => ({ cancelled: false }),
    switchSession: async () => ({ cancelled: false }),
    reload: async () => {},
  });
  runner.setUIContext({ notify(message) { notes.push(message); } }, "print");

  const command = runner.getCommand("hello");
  if (!command || command.description !== "Report the bound agent directory") {
    throw new Error("Missing discovered command hello");
  }
  await command.handler("world", runner.createCommandContext());
  if (notes[0] !== agentDir + ":world") throw new Error("Command did not see the bound agentDir");

  const input = await runner.emitInput("hi", undefined, "interactive");
  if (input.action !== "transform" || input.text !== agentDir + "|hi") {
    throw new Error("Input hook did not run");
  }

  const held = runner.createContext();
  runner.dispose();
  try {
    held.isIdle();
    throw new Error("Released runner context stayed live");
  } catch (error) {
    if (!String(error?.message ?? error).includes("stale")) throw error;
  }
  console.log("standalone", basename(extension.path), command.invocationName, input.text);
} finally {
  runner?.dispose?.();
  await loaded?.dispose();
  await modelRegistry.dispose();
}
