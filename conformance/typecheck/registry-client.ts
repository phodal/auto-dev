import type { Model, StreamFn } from "../../agent/js/index.mjs";
import type {
  OAuthCredentials, OAuthLoginCallbacks,
} from "../../ai/js/oauth.mjs";
import type { ClassifierModel, ImageModel, ProviderConfig } from "../../coding-agent/js/extensions.mjs";
import {
  ModelRegistry, clearApiKeyCache, type AuthStatus, type ResolvedRequestAuth,
} from "../../coding-agent/js/model-registry.mjs";
import {
  ModelRuntime, type NativeRuntimeProvider, type RuntimeCredentialStore,
} from "../../coding-agent/js/model-runtime.mjs";
import { RuntimeCredentials } from "../../coding-agent/js/runtime-credentials.mjs";
import { ConfigValues } from "../../coding-agent/js/config-values.mjs";

const cost = { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 };
const chat: Model = {
  id: "chat", name: "Chat", api: "memory", provider: "local", baseUrl: "https://local.test/v1",
  reasoning: false, input: ["text"], cost, contextWindow: 1000, maxTokens: 100,
};
const painter: ImageModel = {
  type: "image", id: "pic", name: "Pic", api: "local-image", provider: "painter",
  baseUrl: "https://images.test/v1", input: ["text"], output: ["image"], cost,
};
const judge: ClassifierModel = {
  type: "classifier", id: "grade", name: "Grade", api: "local-score", provider: "scorer",
  baseUrl: "https://score.test/v1", input: ["text"], contextWindow: 1000, cost,
};

const streamSimple: StreamFn = (model, context) => {
  model.id.toUpperCase();
  context.messages.slice();
  return { async *[Symbol.asyncIterator]() {}, async result() { throw new Error("fixture"); } };
};

const store: RuntimeCredentialStore = {
  async read() { return undefined; },
  async list() { return []; },
  async modify(_providerId, update) { return update(undefined); },
  async delete() {},
};

const native: NativeRuntimeProvider = {
  id: "local",
  getModels: () => [chat],
  streamSimple,
  auth: {
    apiKey: {
      name: "local",
      async resolve({ ctx }) {
        const missing = await ctx.env("LOCAL_API_KEY");
        missing satisfies string | null;
        return { auth: { apiKey: "local-key" } };
      },
    },
    oauth: {
      name: "local-oauth",
      isSubscription: true,
      async login() {
        const tokens: OAuthCredentials = { access: "access", refresh: "refresh", expires: 1 };
        return { type: "oauth", ...tokens };
      },
      async refresh(credential) { return credential; },
      toAuth(credential) { return { apiKey: credential.access }; },
    },
  },
};

const named: ProviderConfig = {
  api: "memory", apiKey: "named-key", models: [{ id: "named", name: "Named" }], streamSimple,
  oauth: {
    name: "named-oauth",
    async login(callbacks) {
      callbacks.onPrompt?.({ message: "token" });
      return { access: "access", refresh: "refresh", expires: 1 };
    },
    async refreshToken(credentials) { return credentials; },
    getApiKey(credentials) { return credentials.access; },
  },
};

export async function client() {
  const credentials = new RuntimeCredentials(store);
  credentials.setRuntimeApiKey("local", "runtime-key");
  credentials.hasRuntimeApiKey("local").valueOf();
  (await credentials.read("local"))?.type.toUpperCase();
  (await credentials.list()).map(entry => entry.providerId.toUpperCase());
  await credentials.modify("local", current => current);
  await credentials.settled();
  const configValues = new ConfigValues({ environment: name => name === "HOST" ? "local" : undefined });
  clearApiKeyCache(configValues);
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false, credentials, configValues });
  const registry = new ModelRegistry(runtime);
  registry.registerProvider(native);
  registry.registerProvider("named", named);
  registry.registerProvider("painter", {
    models: [{ type: "image", id: "pic", api: "local-image", baseUrl: "https://images.test/v1", output: ["image"] }],
  });
  registry.registerProvider("scorer", {
    models: [{ type: "classifier", id: "grade", api: "local-score", baseUrl: "https://score.test/v1", contextWindow: 1000 }],
  });
  registry.registerVirtualModel({
    provider: "router", id: "auto", name: "Auto",
    route: () => ({ model: chat, thinkingLevel: "off" }),
  });
  const refreshed = await registry.refresh({ allowNetwork: false, providers: ["local"] });
  refreshed.aborted.valueOf();
  refreshed.errors.get("local")?.message.toUpperCase();
  registry.getError();
  registry.getAll().map(model => model.id);
  registry.getAvailable().map(model => model.provider);
  registry.find("local", "chat")?.id.toUpperCase();
  registry.findOfType("image", "painter", "pic")?.output.map(kind => kind.toUpperCase());
  registry.getModelsOfType("classifier", "scorer").map(model => model.id);
  (await registry.getAvailableOfType("chat", "local", { signal: undefined })).map(model => model.id);
  registry.getModelOfType("image", "painter", "pic")?.id.toUpperCase();
  const selected = registry.find("local", "chat") ?? chat;
  registry.hasConfiguredAuth(selected).valueOf();
  const requestAuth: ResolvedRequestAuth = await registry.getApiKeyAndHeaders(selected);
  if (requestAuth.ok) requestAuth.apiKey?.toUpperCase();
  else requestAuth.error.toUpperCase();
  const status: AuthStatus = registry.getProviderAuthStatus("local");
  status.configured.valueOf();
  status.source?.toUpperCase();
  registry.getProvider("local")?.auth?.oauth?.name?.toUpperCase();
  registry.getProviderDisplayName("named").toUpperCase();
  (await registry.getProviderAuth("local"))?.auth.apiKey?.toUpperCase();
  (await registry.getApiKeyForProvider("named"))?.toUpperCase();
  registry.isUsingOAuth(selected).valueOf();
  registry.getRegisteredProviderIds().map(id => id.toUpperCase());
  registry.getRegisteredProviderConfig("named")?.apiKey?.toUpperCase();
  registry.getRegisteredNativeProvider("local")?.auth?.apiKey?.name?.toUpperCase();
  await registry.complete(selected, { messages: [{ role: "user", content: "hi", timestamp: 1 }] });
  registry.streamSimple(selected, { messages: [] });
  await registry.generateImages(painter, { input: [] }, { aspectRatio: "1:1", signal: undefined });
  await registry.classify(judge, { state: {}, questions: {} }, { temperature: 0.2, signal: undefined });
  const callbacks: OAuthLoginCallbacks = {
    onAuth(info) { info.url.toUpperCase(); },
    onDeviceCode(info) { info.userCode.toUpperCase(); },
    async onPrompt(prompt) { return prompt.message; },
    async onSelect(prompt) { return prompt.options[0]?.id; },
  };
  callbacks.signal?.aborted.valueOf();
  registry.unregisterVirtualModel("router", "auto");
  registry.unregisterProvider("named");
  credentials.removeRuntimeApiKey("local");
  await credentials.delete("local");
  clearApiKeyCache();
  await runtime.close();
  return registry;
}

export function checkContracts(registry: ModelRegistry, credentials: RuntimeCredentials, model: Model) {
  registry.registerProvider(native);
  registry.getApiKeyAndHeaders(model);
  credentials.setRuntimeApiKey("local", "runtime-key");
  // @ts-expect-error A plain object cannot grant command execution.
  ModelRuntime.create({ configValues: { allowsCommands: true } });
  // @ts-expect-error Lookup callbacks must be synchronous.
  new ConfigValues({ execute: async () => "key" });
  // @ts-expect-error Registry construction requires a ModelRuntime.
  new ModelRegistry();
  // @ts-expect-error Named registration requires a provider config.
  registry.registerProvider("named");
  // @ts-expect-error Auth checks take a model, not a provider id.
  registry.hasConfiguredAuth("local");
  // @ts-expect-error OAuth checks take a model, not a provider id.
  registry.isUsingOAuth("local");
  // @ts-expect-error Request auth needs a model.
  registry.getApiKeyAndHeaders();
  // @ts-expect-error Chat models cannot dispatch classification.
  registry.classify(model, { state: {}, questions: {} });
  // @ts-expect-error Chat models cannot dispatch image generation.
  registry.generateImages(model, { input: [] });
  // @ts-expect-error Model types are a closed set.
  registry.getModelsOfType("audio");
  // @ts-expect-error Refresh policy must be boolean.
  registry.refresh({ allowNetwork: "always" });
  // @ts-expect-error Force is not part of the current refresh options.
  registry.refresh({ force: true });
  // @ts-expect-error Runtime credential overlays need a store.
  new RuntimeCredentials();
  // @ts-expect-error Runtime API keys are strings.
  credentials.setRuntimeApiKey("local", 1);
  // @ts-expect-error Credential stores must implement read, list, modify and delete.
  new RuntimeCredentials({});
  // @ts-expect-error OAuth login callbacks require onPrompt.
  const incomplete: OAuthLoginCallbacks = {
    onAuth() {},
    onDeviceCode() {},
    async onSelect() { return undefined; },
  };
  // @ts-expect-error OAuth credentials require access, refresh and expires.
  const tokens: OAuthCredentials = { refresh: "refresh", expires: 1 };
  return { incomplete, tokens };
}
