import {
  createExtensionResourceLoader, createExtensionRuntime, loadExtensionFromFactory, loadExtensions,
  type ClassifierContext, type ClassifierModel, type ExtensionAPI, type ExtensionContext, type ExtensionFactory,
  type ExtensionLoaderOptions, type FlagOptions, type ImageModel, type InlineExtension, type LoadedExtension,
  type ProviderConfig, type SystemPromptOptions, type ToolDefinition,
} from "../../coding-agent/js/extensions.mjs";
import type { Model, StreamFn } from "../../agent/js/index.mjs";

const cost = { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 };
const judge: ClassifierModel = {
  type: "classifier", id: "judge", name: "Judge", api: "test-classifier", provider: "scorer",
  baseUrl: "https://classifier.test/v1", input: ["text"], contextWindow: 4096, cost,
};
const painter: ImageModel = {
  type: "image", id: "painter", name: "Painter", api: "test-images", provider: "scorer",
  baseUrl: "https://images.test/v1", input: ["text"], output: ["image"], cost,
};
const questions: ClassifierContext = {
  state: { text: "good" }, questions: { approved: { type: "bool", instructions: "ok?", criteria: { true: "yes", false: "no" } } },
};

const echoSchema = {
  type: "object",
  properties: { text: { type: "string" } },
  required: ["text"],
} as const;

const echo: ToolDefinition<typeof echoSchema, { length: number }> = {
  name: "echo",
  label: "Echo",
  description: "Echo text",
  parameters: echoSchema,
  async execute(id, params, signal, update, ctx) {
    signal?.throwIfAborted();
    const text: string = params.text;
    // @ts-expect-error Schema inference keeps text as a string.
    params.text satisfies number;
    update?.({ content: [{ type: "text", text }], details: { length: text.length } });
    ctx.cwd.toUpperCase();
    ctx.sessionManager.getSessionId();
    // @ts-expect-error A plugin cannot append an arbitrary message through the read-only manager.
    ctx.sessionManager.appendMessage({});
    ctx.modelRegistry.getAvailable();
    ctx.modelRegistry.getModelsOfType("classifier", "scorer").map(entry => entry.id);
    ctx.tools.map(tool => tool.name);
    return { content: [{ type: "text", text: id + text }], details: { length: text.length } };
  },
};

const factory: ExtensionFactory = pi => {
  pi.registerTool(echo);
  pi.registerCommand("note", {
    description: "Record a note",
    handler(args, ctx) {
      args.toUpperCase();
      ctx.cwd.toUpperCase();
      ctx.sessionManager.getSessionId();
      ctx.getSystemPromptOptions().cwd.toUpperCase();
    },
  });
  pi.registerFlag("verbose", { type: "boolean", default: true, description: "Verbose" });
  pi.registerFlag("label", { type: "string", default: "sdk" });
  const verbose = pi.getFlag("verbose");
  if (typeof verbose === "boolean") verbose.valueOf();
  pi.on("session_start", (event, ctx) => {
    event.reason.toUpperCase();
    ctx.isIdle();
    ctx.getSystemPrompt().toUpperCase();
    ctx.modelRegistry.streamSimple satisfies StreamFn;
    ctx.modelRegistry.getModelOfType("image", "scorer", "painter")?.id.toUpperCase();
  });
  pi.on("tool_call", event => {
    event.input.text = "safe";
    return { block: event.toolName === "blocked" };
  });
  pi.on("tool_result", event => ({ content: event.content, isError: event.isError }));
  pi.on("input", event => ({ action: "transform", text: event.text.trim() }));
  pi.on("session_before_tree", event => {
    event.preparation.targetId.toUpperCase();
    return { cancel: false };
  });
  const off = pi.events.on("ping", data => { String(data); });
  pi.events.emit("ping", "from-factory");
  pi.registerProvider("proxy", { baseUrl: "https://provider.test/v1", api: "openai-completions" });
  pi.registerProvider({
    id: "native",
    streamSimple: (model, context) => {
      model.id.toUpperCase();
      context.messages.slice();
      return { async *[Symbol.asyncIterator]() {}, async result() { throw new Error("fixture"); } };
    },
  });
  pi.registerVirtualModel({
    provider: "local", id: "auto", name: "Auto",
    route(request, ctx) {
      request.reason.toUpperCase();
      ctx.cwd.toUpperCase();
      return { model: request.model, thinkingLevel: request.thinkingLevel };
    },
  });
  pi.onDispose(() => { off(); });
};

export async function client(model: Model) {
  const runtime = createExtensionRuntime();
  runtime.flagValues.set("verbose", true);
  runtime.assertActive();
  runtime.createContext();
  const options = {
    cwd: "/workspace",
    factories: [factory, { name: "named", hidden: true, factory }],
    paths: [],
  } satisfies ExtensionLoaderOptions;
  const loaded: LoadedExtension = await loadExtensionFromFactory(factory, { cwd: options.cwd });
  loaded.tools.get("echo")?.definition.name.toUpperCase();
  loaded.commands.get("note")?.handler("", commandContext());
  const listed = await loadExtensions(["plugin.mjs"], { cwd: options.cwd });
  listed.errors.map(item => item.error.toUpperCase());
  listed.runtime.pendingProviderRegistrations.map(item => item.name);
  const loader = await createExtensionResourceLoader(options);
  const snapshot = loader.getExtensions();
  snapshot.extensions.map(extension => extension.path);
  loader.getSkills().skills.map(skill => skill.name);
  loader.getPrompts().prompts.map(prompt => prompt.name);
  loader.getAgentsFiles().agentsFiles.map(file => file.path);
  loader.getSystemPrompt();
  loader.getAppendSystemPrompt().map(text => text.toUpperCase());
  await loader.reload();
  await loader.dispose();
  const named: InlineExtension = { name: "named", factory };
  const flag: FlagOptions = { type: "boolean", default: false };
  const provider: ProviderConfig = { baseUrl: "https://provider.test/v1" };
  return { loaded, listed, snapshot, named, flag, provider, model };
}

function promptOptions(): SystemPromptOptions {
  return {
    cwd: "/workspace", model: undefined, selectedTools: [], hiddenTools: [],
    toolSnippets: {}, toolGuidelines: {}, promptGuidelines: [], sections: {},
  };
}

function commandContext(): ExtensionContext {
  return {
    cwd: "/workspace",
    model: undefined,
    thinkingLevel: "off",
    scopedModels: [],
    sessionManager: loadedSession(),
    modelRegistry: loadedRegistry(),
    getSystemPrompt: () => "",
    getSystemPromptOptions: promptOptions,
    isIdle: () => true,
    hasPendingMessages: () => false,
    getContextUsage: () => undefined,
    abort() {},
    waitForIdle: async () => {},
    reload: async () => {},
    navigateTree: async () => ({ cancelled: false }),
  };
}

function loadedSession() {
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

function loadedRegistry() {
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

export function checkContracts(pi: ExtensionAPI, model: Model, flag: string) {
  pi.registerTool(echo);
  pi.registerCommand("note", { handler() {} });
  pi.registerFlag("verbose", { type: "boolean", default: true });
  pi.on("agent_end", event => { event.messages.slice(); });
  pi.onDispose(() => {});
  pi.registerProvider("proxy", { baseUrl: "https://provider.test/v1" });
  pi.unregisterProvider("proxy");
  pi.unregisterVirtualModel("local", "auto");
  createExtensionRuntime().invalidate();
  loadExtensions(["a.mjs"], { cwd: "." });
  pi.on("session_start", (_event, ctx) => {
    ctx.ui?.notify?.("ready");
    if (ctx.hasUI) ctx.mode?.toUpperCase();
    ctx.modelRegistry.classify(judge, questions, { temperature: 0.2 }) satisfies Promise<{ answers: object }>;
    ctx.modelRegistry.generateImages(painter, { input: [{ type: "text", text: "a fox" }] }, { aspectRatio: "16:9" });
    ctx.modelRegistry.getAvailableOfType("classifier", "scorer") satisfies Promise<ClassifierModel[]>;
    // @ts-expect-error Model types are a closed set.
    ctx.modelRegistry.getModelsOfType("audio");
    // @ts-expect-error classify requires a classifier context with questions.
    ctx.modelRegistry.classify(judge, { state: { text: "good" } });
    // @ts-expect-error generateImages requires an images context.
    ctx.modelRegistry.generateImages(painter, { messages: [] });
    // @ts-expect-error Chat models cannot be classified.
    ctx.modelRegistry.classify(model, questions);
    // @ts-expect-error Image models cannot be classified.
    ctx.modelRegistry.classify(painter, questions);
    // @ts-expect-error Classifier questions use a closed type set.
    ctx.modelRegistry.classify(judge, { state: {}, questions: { approved: { type: "rank", instructions: "x", criteria: [] } } });
    // @ts-expect-error Tool classify options cannot carry host credentials.
    ctx.modelRegistry.classify(judge, questions, { apiKey: "secret" });
    // @ts-expect-error Tool image options cannot carry host credentials.
    ctx.modelRegistry.generateImages(painter, { input: [] }, { headers: { Authorization: "Bearer tool" } });
    // @ts-expect-error Catalog queries do not return host headers.
    ctx.modelRegistry.getModelsOfType("chat")[0]?.headers;
    // @ts-expect-error The registry does not expose provider auth helpers.
    ctx.modelRegistry.getApiKeyAndHeaders(model);
    // @ts-expect-error The registry does not expose provider API keys.
    ctx.modelRegistry.getApiKeyForProvider("local");
    const selected: Model | undefined = ctx.model;
    ctx.scopedModels.map(entry => entry.model.id);
    // @ts-expect-error Selection changes go through pi.setModel.
    ctx.model = selected;
    // @ts-expect-error This session context does not expose an abort signal.
    ctx.signal;
    // @ts-expect-error shutdown() is not part of this session context.
    ctx.shutdown();
    // @ts-expect-error compact() is not part of this session context.
    ctx.compact();
  });
  // @ts-expect-error Tools must declare an object parameter schema.
  pi.registerTool({ name: "noop", execute: async () => ({ content: [], details: undefined }) });
  // @ts-expect-error Parameter schemas are objects, not arrays.
  pi.registerTool({ ...echo, parameters: [] });
  // @ts-expect-error Boolean flags cannot default to a string.
  pi.registerFlag("safe-mode", { type: "boolean", default: "false" });
  // @ts-expect-error Flag defaults must match the declared type.
  const mismatched: FlagOptions = { type: "string", default: flag === "x" };
  // @ts-expect-error Commands must define handler().
  pi.registerCommand("x", { description: "missing handler" });
  // @ts-expect-error Disposers must be synchronous.
  pi.onDispose(async () => {});
  // @ts-expect-error This loader does not deliver project_trust.
  pi.on("project_trust", () => {});
  // @ts-expect-error Registering by name requires a provider config.
  pi.registerProvider("proxy");
  // @ts-expect-error loadExtensions takes a path list.
  loadExtensions("plugin.mjs");
  // @ts-expect-error Factories receive the extension API.
  const invalid: ExtensionFactory = "nope";
  // @ts-expect-error getFlag may return a string or boolean.
  pi.getFlag("verbose") satisfies boolean;
  // @ts-expect-error The SDK API has no shell helper.
  pi.exec("ls", []);
  // @ts-expect-error Keyboard shortcuts are not part of this loader.
  pi.registerShortcut("ctrl+k", { handler() {} });
  // @ts-expect-error MCP registration is not part of this loader.
  pi.registerMcpServer("docs", { url: "https://mcp.test" });
  // @ts-expect-error Theme discovery is not part of this loader.
  createExtensionResourceLoader().then(loader => loader.getThemes());
  // @ts-expect-error Pi's cwd/eventBus/runtime signature is not this facade.
  loadExtensionFromFactory(factory, ".", {}, {});
  pi.registerTool({
    ...echo,
    async execute(_id, _params, _signal, _update, ctx) {
      ctx.sessionManager.getSessionId();
      ctx.modelRegistry.getAll();
      // @ts-expect-error Tools do not receive host credentials.
      ctx.apiKey;
      // @ts-expect-error Tools do not receive the host model runtime.
      ctx.modelRuntime;
      return { content: [], details: { length: 0 } };
    },
  });
  setModelCheck(pi, model);
  return { mismatched, invalid };
}

function setModelCheck(pi: ExtensionAPI, model: Model) {
  pi.setModel(model) satisfies Promise<boolean>;
  // @ts-expect-error Thinking levels are a closed set.
  pi.setThinkingLevel("ultra");
}
