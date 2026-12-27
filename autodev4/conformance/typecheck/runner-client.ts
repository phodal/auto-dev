import type { AgentMessage, StreamFn } from "../../agent/js/index.mjs";
import {
  ExtensionRunner, createExtensionRuntime, emitProjectTrustEvent, loadExtensions as loadSdkExtensions,
  type BeforeAgentStartTrigger, type BoundaryContext, type CacheWarmingDecisionEvent, type CompactOptions,
  type ExtensionActions, type ExtensionCommandContextActions, type ExtensionContextActions,
  type KeybindingsConfig, type LoadExtensionsResult, type MessageRenderer, type ModelRegistry, type ProjectTrustContext,
  type ProjectTrustEvent, type ReadonlySessionManager, type RunnerExtensionAPI, type RunnerExtensionFactory,
  type ToolCallEvent, type ToolResultEvent, type UserBashEvent,
} from "../../coding-agent/js/extensions.mjs";
import {
  discoverAndLoadExtensions, loadExtensions, type TrustedExtensionLoadOptions,
} from "../../coding-agent/js/trusted-extensions.mjs";

const factory: RunnerExtensionFactory = pi => {
  pi.registerShortcut("ctrl+k", {
    description: "Open notes",
    handler(ctx) { ctx.cwd.toUpperCase(); },
  });
  const renderMessage: MessageRenderer<{ n: number }> = (message, options) => {
    message.customType.toUpperCase();
    options.expanded.valueOf();
    return message.details?.n;
  };
  pi.registerMessageRenderer("note", renderMessage);
  pi.registerEntryRenderer("note", (entry, options) => {
    entry.customType.toUpperCase();
    options.expanded.valueOf();
    return entry.data;
  });
  pi.on("project_trust", (event, ctx) => {
    event.cwd.toUpperCase();
    ctx.mode.toUpperCase();
    return { trusted: "undecided" };
  });
  pi.on("session_start", event => { event.reason.toUpperCase(); });
};

export async function client() {
  const discovered: LoadExtensionsResult = await discoverAndLoadExtensions([], "/workspace", "/agent");
  const loaded = await loadExtensions(["plugin.mjs"], "/workspace", {});
  const options = { runtime: createExtensionRuntime() } satisfies TrustedExtensionLoadOptions;
  await loadExtensions(["plugin.mjs"], "/workspace", options);
  const runtime = discovered.runtime;
  const runner = new ExtensionRunner(discovered.extensions, runtime, "/workspace", session(), registry());
  runner.bindCore(actions(), contextActions());
  runner.bindCommandContext(commandActions());
  runner.setUIContext({ notify() {} }, "rpc");
  const ctx = runner.createContext();
  ctx.scopedModels.map(entry => entry.model.id);
  ctx.mode.toUpperCase();
  ctx.hasUI.valueOf();
  ctx.isProjectTrusted().valueOf();
  ctx.signal?.aborted.valueOf();
  ctx.shutdown();
  runner.createCommandContext().waitForIdle();
  runner.createToolContext("call-1", undefined).tools.map(tool => tool.name);
  runner.getAllRegisteredTools().map(tool => tool.definition.name);
  runner.getToolDefinition("echo")?.name.toUpperCase();
  runner.getFlags().get("verbose")?.name.toUpperCase();
  runner.setFlagValue("verbose", true);
  runner.getFlagValues().get("verbose");
  const keys: KeybindingsConfig = { "app.interrupt": "escape", "app.clear": ["ctrl+c"] };
  runner.getShortcuts(keys).get("ctrl+k")?.handler(ctx);
  runner.getShortcutDiagnostics().map(item => item.message);
  runner.getRegisteredCommands().map(command => command.invocationName);
  runner.getCommand("note")?.handler("", runner.createCommandContext());
  runner.getCommandDiagnostics().map(item => item.message);
  runner.getMessageRenderer("note")?.({ role: "custom", customType: "note", content: "n", display: true }, { expanded: false });
  runner.getEntryRenderer("note")?.({ type: "custom", customType: "note" }, { expanded: true });
  runner.getExtensionPaths().map(path => path.toUpperCase());
  runner.hasHandlers("session_start").valueOf();
  runner.getActiveTools().map(name => name.toUpperCase());
  runner.getModelRegistry().getAvailable();
  const stop = runner.onError(error => { error.event.toUpperCase(); });
  runner.emitError({ extensionPath: "plugin.mjs", event: "session_start", error: "boom" });
  await runner.emit({ type: "session_start", reason: "startup" });
  await runner.emit({ type: "agent_end", messages: [] });
  const cancelled = await runner.emit({ type: "session_before_switch", reason: "new" });
  cancelled?.cancel?.valueOf();
  await runner.emitToolCall(toolCall());
  await runner.emitToolResult(toolResult());
  await runner.emitUserBash(userBash());
  await runner.emitContext([] as AgentMessage[]);
  await runner.emitMessageEnd({ type: "message_end", message: userMessage() });
  await runner.emitInput("hi", undefined, "interactive");
  const trigger: BeforeAgentStartTrigger = { messageType: "user", prompt: "hello" };
  await runner.emitBeforeAgentStart(trigger, promptOptions());
  await runner.emitBeforeProviderHeaders({ "User-Agent": "sdk" });
  const warming: CacheWarmingDecisionEvent = {
    type: "cache_warming_decision", warmCost: 1, missCost: 2, continuationProbability: 0.5, action: "warm",
  };
  await runner.emitCacheWarmingDecision(warming);
  await runner.emitBoundary({ type: "agent_before_settle", outcome: "completed" }, emptyBoundary);
  const trustEvent: ProjectTrustEvent = { type: "project_trust", cwd: "/workspace" };
  const trust = await emitProjectTrustEvent(loaded, trustEvent, trustContext());
  trust.result?.trusted.toUpperCase();
  trust.errors.map(item => item.error);
  runner.invalidate();
  runner.dispose();
  stop();
  await loadSdkExtensions(["plugin.mjs"], { cwd: "/workspace" });
  void factory;
  return { discovered, loaded, runner };
}

export function checkContracts(
  runner: ExtensionRunner, api: RunnerExtensionAPI, sdk: LoadExtensionsResult, flag: string,
) {
  api.registerShortcut("ctrl+k", { handler() {} });
  api.registerMessageRenderer("note", () => undefined);
  api.registerEntryRenderer("note", () => undefined);
  runner.bindCore(actions(), contextActions(), { registerProvider() {} });
  runner.createContext().ui.notify?.("ready");
  const compact: CompactOptions = { customInstructions: "short" };
  void compact;
  // @ts-expect-error The independent runner needs the session manager and model registry.
  new ExtensionRunner(sdk.extensions, sdk.runtime, "/workspace");
  // @ts-expect-error bindCore requires context actions.
  runner.bindCore(actions());
  // @ts-expect-error Shortcut registration needs a handler.
  api.registerShortcut("ctrl+k", { description: "missing handler" });
  // @ts-expect-error Message renderers are functions.
  api.registerMessageRenderer("note", { render() {} });
  // @ts-expect-error Entry renderers are functions.
  api.registerEntryRenderer("note", "draw");
  // @ts-expect-error Trust decisions are a closed set.
  api.on("project_trust", () => ({ trusted: "maybe" }));
  // @ts-expect-error discoverAndLoadExtensions needs cwd and agentDir.
  discoverAndLoadExtensions([]);
  // @ts-expect-error Trusted loadExtensions takes cwd as the second argument.
  loadExtensions(["plugin.mjs"], { cwd: "/workspace" });
  // @ts-expect-error Trusted loadExtensions needs a path list.
  loadExtensions("plugin.mjs", "/workspace");
  // @ts-expect-error SDK loadExtensions still takes an options object, not cwd.
  loadSdkExtensions(["plugin.mjs"], "/workspace");
  // @ts-expect-error emitProjectTrustEvent needs a project_trust event.
  emitProjectTrustEvent(sdk, { type: "session_start", cwd: "/workspace" }, trustContext());
  // @ts-expect-error Project trust UI is the dialog subset.
  emitProjectTrustEvent(sdk, { type: "project_trust", cwd: "/workspace" }, { cwd: "/workspace", mode: "tui", hasUI: true, ui: {} });
  // @ts-expect-error getShortcuts needs the resolved keybinding map.
  runner.getShortcuts();
  // @ts-expect-error Flag values are booleans or strings.
  runner.setFlagValue("verbose", 1);
  // @ts-expect-error Generic emit does not dispatch tool_call.
  runner.emit(toolCall());
  // @ts-expect-error The runner has no theme catalog.
  runner.getThemes();
  // @ts-expect-error MCP registration is not part of this runner API.
  api.registerMcpServer("docs", { url: "https://mcp.test" });
  api.registerMarkdownTransformer((markdown, context) => context.isStreaming ? markdown : markdown.trim());
  api.registerToolRenderer((name, next) => name === "show" ? { renderShell: "self" } : next());
  // @ts-expect-error Markdown transforms must return text.
  api.registerMarkdownTransformer(() => false);
  // @ts-expect-error A registered flag cannot store arbitrary objects.
  api.setFlag("mode", {});
  // @ts-expect-error dispose takes no replacement session.
  runner.dispose(session());
  void flag;
}

function session(): ReadonlySessionManager {
  return {
    getCwd: () => "/workspace", getSessionDir: () => "", getSessionId: () => "s",
    getSessionFile: () => undefined, getLeafId: () => null, getLeafEntry: () => undefined,
    getEntry: () => undefined, getLabel: () => undefined, getBranch: () => [],
    buildContextEntries: () => [],
    buildSessionProjection: () => ({ messages: [], thinkingLevel: "off" as const, model: null, entries: [] }),
    getHeader: () => ({ type: "session", version: 3, id: "s", timestamp: "", cwd: "/workspace" }),
    getEntries: () => [], getTree: () => [], getSessionName: () => undefined,
  };
}

function registry(): ModelRegistry {
  const stream: StreamFn = () => ({ async *[Symbol.asyncIterator]() {}, async result() { throw new Error("fixture"); } });
  return {
    find: () => undefined, getAll: () => [], getAvailable: () => [],
    getModelsOfType: () => [], getModelOfType: () => undefined, getAvailableOfType: async () => [],
    classify: async () => { throw new Error("fixture"); },
    generateImages: async () => { throw new Error("fixture"); },
    stream, streamSimple: stream,
    complete: async () => { throw new Error("fixture"); },
  };
}

function actions(): ExtensionActions {
  return {
    sendMessage() {}, sendUserMessage() {}, appendEntry() {}, appendUsage() {},
    setSessionName() {}, getSessionName: () => undefined, setLabel() {},
    getActiveTools: () => [], getAllTools: () => [], getSettings: () => ({}),
    setActiveTools() {}, refreshTools() {}, getCommands: () => [],
    setModel: async () => false, getThinkingLevel: () => "off", setThinkingLevel() {},
  };
}

function contextActions(): ExtensionContextActions {
  return {
    getModel: () => undefined, getScopedModels: () => [], isIdle: () => true, isProjectTrusted: () => true,
    getSignal: () => undefined, abort() {}, hasPendingMessages: () => false, shutdown() {},
    getContextUsage: () => undefined, compact() {}, getSystemPrompt: () => "",
  };
}

function commandActions(): ExtensionCommandContextActions {
  return {
    waitForIdle: async () => {},
    newSession: async () => ({ cancelled: false }),
    fork: async () => ({ cancelled: false }),
    navigateTree: async () => ({ cancelled: false }),
    switchSession: async () => ({ cancelled: false }),
    reload: async () => {},
  };
}

function promptOptions() {
  return {
    cwd: "/workspace", model: undefined, selectedTools: [], hiddenTools: [],
    toolSnippets: {}, toolGuidelines: {}, promptGuidelines: [], sections: {},
  };
}

function trustContext(): ProjectTrustContext {
  return {
    cwd: "/workspace", mode: "tui", hasUI: false,
    ui: { select: async () => undefined, confirm: async () => false, input: async () => undefined, notify() {} },
  };
}

function toolCall(): ToolCallEvent {
  return { type: "tool_call", toolCallId: "call-1", toolName: "echo", input: { text: "hi" } };
}

function toolResult(): ToolResultEvent {
  return {
    type: "tool_result", toolCallId: "call-1", toolName: "echo", input: { text: "hi" },
    content: [{ type: "text", text: "hi" }], isError: false,
  };
}

function userBash(): UserBashEvent {
  return { type: "user_bash", command: "pwd", excludeFromContext: false, cwd: "/workspace" };
}

function userMessage(): AgentMessage {
  return { role: "user", content: "hi", timestamp: 1 };
}

function emptyBoundary(): BoundaryContext {
  return { contextEntries: [], contextMessages: [], llmMessages: [], pendingMessages: [], canContinue: false };
}
