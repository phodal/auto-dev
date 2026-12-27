import {
  ExtensionHost, createExtensionImporter, loadExtensionModule,
  type Effect, type ExtensionAPI, type ExtensionFactory, type ExtensionHostOptions,
  type ExtensionImporter, type ExtensionTool, type HostModelTarget, type PluginGrant,
  type PluginRouteChoice, type PluginRouteRequest,
} from "../../host/js/index.mjs";
import type { AgentMessage, Model, StreamFn } from "../../agent/js/index.mjs";

// TypeBox 1 stores optionality on properties even when required widens to string[].
type SearchSchema = {
  "~kind": "Object";
  type: "object";
  required: string[];
  properties: {
    query: { "~kind": "String"; type: "string" };
    mode: { "~kind": "Union"; "~optional": true; anyOf: [{ const: "fast" }, { const: "deep" }] };
  };
};

export function searchTool(parameters: SearchSchema): ExtensionTool<SearchSchema, { count: number }> {
  return {
    name: "search", parameters, executionMode: "sequential",
    prepareArguments: raw => ({ query: String(raw) }),
    async execute(id, params, signal, update, binding) {
      const mode: "fast" | "deep" | undefined = params.mode;
      signal.throwIfAborted();
      update({ content: [], details: { count: 0 } });
      // @ts-expect-error Optional TypeBox literals remain a closed union.
      "other" satisfies typeof params.mode;
      // @ts-expect-error Updates use the same details type as the final result.
      ({ content: [], details: { count: "zero" } }) satisfies Parameters<typeof update>[0];
      const text = [id, binding.cwd, params.query.trim(), mode].join(" ");
      return { content: [{ type: "text", text }], details: { count: 1 } };
    },
  };
}

const register: ExtensionFactory = async api => {
  api.registerTool({
    name: "list", label: "List", description: "List paths", effect: "read",
    parameters: {
      type: "object",
      properties: {
        paths: { type: "array", items: { type: "string" } },
        limit: { type: "integer" },
      },
      required: ["paths"],
    },
    execute(id, params, signal, update, binding) {
      signal.throwIfAborted();
      const paths: string[] = params.paths.slice(0, params.limit);
      // @ts-expect-error Inline JSON Schema infers the item type without a cast.
      params.paths satisfies number[];
      // @ts-expect-error The limit can be absent.
      params.limit satisfies number;
      update({ content: [], details: { id } });
      const text = paths.map(path => binding.cwd + "/" + path).join("\n");
      return { content: [{ type: "text", text }] };
    },
  });
  const off = api.on("tool_execution_update", async (event, context) => {
    event.partialResult.content.slice();
    context.sessionId.toUpperCase();
    // @ts-expect-error Only the final event reports success or failure.
    event.isError;
  });
  api.onDispose(off);
  return api.on("agent_end", event => { event.messages.slice(); });
};

const importer: ExtensionImporter = async source => {
  if (String(source) !== "workspace") throw new Error("Unknown extension");
  return { default: register };
};

const binding = { principal: "editor", target: "local", cwd: "/workspace" };
const grants = [{ id: "workspace", tools: { list: "read" }, observeEvents: true }] as const;

export async function client(model: Model, streamFn: StreamFn) {
  const options = {
    ...binding, model, streamFn, importer, pluginGrants: grants,
    systemPrompt: "List paths", modelOptions: { maxTokens: 128 },
    identity: { client: "editor" },
    getApiKey: async provider => { provider.toLowerCase(); return undefined; },
    async authorize(request) {
      const effect: Effect = request.effect;
      request.arguments.paths;
      request.version.toUpperCase();
      return request.binding.principal === binding.principal && effect === "read";
    },
  } satisfies ExtensionHostOptions;
  const host = new ExtensionHost(options);
  const off = host.subscribe(async event => {
    if (event.type === "message_update") {
      const frame = event.assistantMessageEvent;
      if (frame.type === "text_delta") frame.delta.trim();
    }
  });
  const plugin = { id: "workspace", version: "1" };
  const bundled = await host.reload([{ ...plugin, factory: register }]);
  const loaded = await host.reload([{ ...plugin, path: "workspace" }]);
  const stale: boolean = await bundled.dispose();
  host.plugins.map(plugin => plugin.format satisfies "bundled" | "js_module");
  host.tools.map(tool => tool.parameters);
  const { messages, aborted, attemptId } = await host.prompt("List");
  messages satisfies AgentMessage[];
  const disposed: boolean = await loaded.dispose();
  off();
  host.close();
  return { stale, disposed, aborted, attemptId, error: host.lastPluginError };
}

export function checkContracts(api: ExtensionAPI, model: Model, effect: string, schema: SearchSchema) {
  const options = { ...binding, model };
  const host = new ExtensionHost({ ...options, authorize: op => op.effect === "read" });
  const tool = searchTool(schema);
  api.registerTool(tool);
  const prepared = tool.prepareArguments!({});
  prepared.query.trim();
  // @ts-expect-error Required TypeBox fields cannot be omitted.
  ({ mode: "deep" }) satisfies typeof prepared;
  const path = new URL("file:///workspace/plugin.mjs");
  const spec = { id: "workspace", version: "1", path };
  loadExtensionModule(path, api) satisfies Promise<void>;
  createExtensionImporter(importer)("workspace", api) satisfies Promise<void>;
  host.reload([spec]);
  if (host.attemptId !== null) {
    host.steer(host.attemptId, "Adjust") satisfies Promise<boolean>;
    host.followUp(host.attemptId, "Continue") satisfies Promise<boolean>;
    host.stop(host.attemptId) satisfies Promise<boolean>;
  }
  // @ts-expect-error Arbitrary strings are not effects.
  const grant: PluginGrant = { id: "workspace", tools: { list: effect } };
  // @ts-expect-error Tool registration uses the same effect vocabulary as grants.
  api.registerTool({ ...tool, effect });
  // @ts-expect-error An approval must be a boolean.
  new ExtensionHost({ ...options, authorize: async () => "allow" });
  new ExtensionHost({ ...options, getApiKey: async provider => provider ? "fixture" : undefined });
  api.on("tool_call", async event => {
    if (event.toolName === "list") event.input.paths = ["safe"];
    else return { block: true, reason: "unexpected tool" };
  });
  api.on("tool_result", event => ({ content: event.content, isError: event.isError }));
  const physical = model;
  const route = (request: PluginRouteRequest): PluginRouteChoice => {
    request.model.provider.toUpperCase();
    request.thinkingLevel.toUpperCase();
    request.previous?.model.id.toUpperCase();
    request.targets.map(target => target.id);
    request.signal.throwIfAborted();
    // @ts-expect-error Route requests do not include messages.
    request.messages;
    // @ts-expect-error Route requests do not include endpoints.
    request.baseUrl;
    return { model: { provider: physical.provider, id: physical.id }, thinkingLevel: request.thinkingLevel };
  };
  api.registerVirtualModel({ provider: "router", id: "auto", route });
  const target: HostModelTarget = {
    model: physical,
    streamFn: (chosen, context, options) => {
      chosen.id.toUpperCase();
      context.messages.slice();
      options.signal.throwIfAborted();
      throw new Error("unused");
    },
    modelOptions: { maxTokens: 32 },
    getApiKey: async provider => provider,
  };
  new ExtensionHost({
    ...options, model: { ...physical, provider: "router", id: "auto", api: "pi-virtual" },
    pluginGrants: [{ id: "workspace", virtualModels: [{ provider: "router", id: "auto" }] }],
    modelTargets: [target],
  });
  // @ts-expect-error A result must contain blocks rather than a string.
  api.on("tool_result", () => ({ content: "bad" }));
  // @ts-expect-error An interception grant is a list of exact tool names.
  const unscoped: PluginGrant = { id: "audit", interceptTools: true };
  // @ts-expect-error Only injected streams receive identity overrides.
  new ExtensionHost({ ...options, identity: { client: "editor" } });
  // @ts-expect-error Model options are serialized to JSON.
  new ExtensionHost({ ...options, modelOptions: { onPayload() {} } });
  // @ts-expect-error A source must have exactly one entry.
  host.reload([{ ...spec, factory: register }]);
  // @ts-expect-error A source needs an entry.
  host.reload([{ id: "workspace", version: "1" }]);
  // @ts-expect-error An importer returns a module with a default factory.
  createExtensionImporter(() => register);
  // @ts-expect-error Registration cannot change the frozen binding.
  api.binding.target = "remote";
  // @ts-expect-error The host exposes agent events only.
  api.on("session_start", () => {});
  // @ts-expect-error The host cannot await a disposer.
  api.onDispose(async () => {});
  // @ts-expect-error A factory may be async, but its returned cleanup must be synchronous.
  const invalid: ExtensionFactory = () => async () => {};
  // @ts-expect-error Tool declarations do not expose executors.
  host.tools[0]!.execute();
  // @ts-expect-error Virtual model grants are provider/id keys.
  const unscopedModels: PluginGrant = { id: "router", virtualModels: true };
  // @ts-expect-error Host virtual models need a route function.
  api.registerVirtualModel({ provider: "router", id: "auto" });
  api.registerVirtualModel({
    provider: "router", id: "auto",
    // @ts-expect-error Host routers receive the request only.
    route(request: PluginRouteRequest, ctx: { cwd: string }) {
      ctx.cwd.toUpperCase();
      return route(request);
    },
  });
  api.registerVirtualModel({
    provider: "router", id: "auto",
    // @ts-expect-error Route choice model is a provider/id key.
    route: (): PluginRouteChoice => ({ model: { provider: physical.provider, id: physical.id, api: physical.api }, thinkingLevel: "off" }),
  });
  api.registerVirtualModel({
    provider: "router", id: "auto",
    // @ts-expect-error Plugins cannot return credentials.
    route: (): PluginRouteChoice => ({ model: { provider: physical.provider, id: physical.id }, apiKey: "secret" }),
  });
  // @ts-expect-error Each target needs its own stream function.
  const incomplete: HostModelTarget = { model: physical };
  return { grant, invalid, unscopedModels, incomplete };
}
