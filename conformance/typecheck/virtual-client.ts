import type { AssistantMessage, Message, Model, StreamFn } from "../../agent/js/index.mjs";
import {
  CredentialSynchronizationError, ModelRuntime, type CreateModelRuntimeOptions, type DeferredHandle,
  type NativeRuntimeProvider, type RuntimeAuthCheck, type RuntimeCredential, type RuntimeCredentialStore,
} from "../../coding-agent/js/model-runtime.mjs";
import {
  VIRTUAL_MODEL_API, VIRTUAL_MODEL_STATE_ENTRY, createVirtualModel, findLatestResponse, getBranchSelection,
  getVirtualModelState, isVirtualModel, type ModelRouteRequest, type VirtualModelDefinition,
} from "../../coding-agent/js/virtual-models.mjs";
import type {
  ClassifierModel, ImageModel, ProviderConfig,
} from "../../coding-agent/js/extensions.mjs";

const cost = { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 };
const small: Model = {
  id: "small", name: "Small", api: "memory", provider: "alpha", baseUrl: "",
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
  const message: AssistantMessage = {
    role: "assistant", content: [{ type: "text", text: "ok" }], api: model.api,
    provider: model.provider, model: model.id, usage: {
      input: 0, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: 0,
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
    }, stopReason: "stop", timestamp: 1,
  };
  return { async *[Symbol.asyncIterator]() {}, async result() { return message; } };
};

const credentials: RuntimeCredentialStore = {
  async read() { return undefined; },
  async list() { return []; },
  async modify(_providerId, update) { return update(undefined); },
  async delete() {},
};

const native: NativeRuntimeProvider = {
  id: "alpha",
  getModels: () => [small],
  streamSimple,
  auth: {
    apiKey: {
      name: "alpha",
      async resolve({ ctx }) {
        const missing = await ctx.env("ALPHA_API_KEY");
        missing satisfies string | null;
        const present = await ctx.fileExists("/tmp/auth.json");
        present satisfies false;
        return { auth: {} };
      },
    },
  },
  fetchDeferred: (model, handle) => {
    handle.id.toUpperCase();
    return streamSimple(model, { messages: [] });
  },
  cancelDeferred: async (_model, handle) => { handle.id.toUpperCase(); },
};

const named: ProviderConfig = {
  api: "memory", apiKey: "local-key", models: [{ id: "chat", name: "Chat", maxTokens: 32 }], streamSimple,
};

const definition: VirtualModelDefinition<{ turns: number }> = {
  provider: "router", id: "auto", name: "Auto", thinkingLevels: ["low", "high"],
  route(request) {
    request.reason.toUpperCase();
    request.messages.slice();
    request.previous?.model.id.toUpperCase();
    const turns = (request.state?.turns ?? 0) + 1;
    return { model: small, thinkingLevel: request.thinkingLevel, state: { turns } };
  },
};

export async function client() {
  const options = { modelsPath: null, allowModelNetwork: false, credentials } satisfies CreateModelRuntimeOptions;
  const catalog = { modelsPath: "/var/tmp/models.json", allowModelNetwork: false } satisfies CreateModelRuntimeOptions;
  catalog.modelsPath?.endsWith(".json");
  const runtime = await ModelRuntime.create(options);
  runtime.registerNativeProvider(native);
  runtime.registerProvider("local", named);
  runtime.registerProvider("painter", {
    models: [{ type: "image", id: "pic", api: "local-image", baseUrl: "https://images.test/v1", output: ["image"] }],
    images: { "local-image": { generateImages: async () => ({ output: [], stopReason: "stop" }) } },
  });
  runtime.registerProvider("scorer", {
    models: [{ type: "classifier", id: "grade", api: "local-score", baseUrl: "https://score.test/v1", contextWindow: 1000 }],
    classifiers: { "local-score": { classify: async () => ({ answers: {}, stopReason: "stop" }) } },
  });
  runtime.registerVirtualModel(definition);
  const virtual = runtime.getModel("router", "auto");
  virtual?.api === VIRTUAL_MODEL_API;
  isVirtualModel(virtual ?? small);
  createVirtualModel({ provider: "router", id: "auto", name: "Auto" }).provider.toUpperCase();
  runtime.getModels("alpha").map(model => model.id);
  runtime.getPhysicalModel("alpha", "small")?.maxTokens.toFixed();
  runtime.getAvailableSnapshot().map(model => model.provider);
  (await runtime.getAvailable("alpha", { signal: undefined })).map(model => model.id);
  runtime.hasConfiguredAuth("alpha");
  const auth: RuntimeAuthCheck | undefined = await runtime.checkAuth("router");
  auth?.source === "virtual" || auth?.source === "registered";
  runtime.getRegisteredProviderIds().map(id => id.toUpperCase());
  runtime.getRegisteredNativeProvider("alpha")?.id.toUpperCase();
  runtime.getProvider("alpha")?.id.toUpperCase();
  runtime.getProvider("alpha")?.auth?.apiKey?.name?.toUpperCase();
  runtime.getProvider("local")?.auth?.apiKey?.login?.(
    { prompt: async () => "local-key", notify() {} },
  );
  const image = runtime.getModelOfType("image", "painter", "pic") ?? painter;
  image.output.map(kind => kind.toUpperCase());
  (await runtime.getAvailableOfType("image", "painter")).map(model => model.id);
  (await runtime.generateImages(image, { input: [] }, { apiKey: "sk-pixels", aspectRatio: "1:1" })).stopReason.toUpperCase();
  const classifier = runtime.getModelOfType("classifier", "scorer", "grade") ?? judge;
  (await runtime.classify(classifier, { state: {}, questions: {} }, { apiKey: "sk-score", temperature: 0.2 })).stopReason.toUpperCase();
  (await runtime.getAuth(image))?.auth.apiKey?.toUpperCase();
  const handle: DeferredHandle = { provider: "alpha", modelId: "small", api: "memory", id: "job" };
  (await runtime.fetchDeferred(small, handle, { wait: 0, transformHeaders: headers => headers })).stopReason.toUpperCase();
  (await runtime.streamDeferred(small, handle, { wait: 0, transformHeaders: headers => headers }).result()).stopReason.toUpperCase();
  await runtime.cancelDeferred(small, handle, { timeoutMs: 10 });
  const logged: RuntimeCredential = await runtime.login("alpha", "api_key", {
    prompt: async () => "unused", notify() {},
  });
  logged.type.toUpperCase();
  await runtime.setRuntimeApiKey("alpha", "secret");
  await runtime.removeRuntimeApiKey("alpha");
  await runtime.logout("alpha");
  const messages: Message[] = [{ role: "user", content: "hi", timestamp: 1 }];
  const route = await runtime.resolveModel(virtual ?? small, messages, { reason: "user", thinkingLevel: "low" });
  route.model.provider.toUpperCase();
  route.thinkingLevel.toUpperCase();
  const stream = runtime.streamSimple(virtual ?? small, { messages }, { reasoning: "high", maxTokens: 20 });
  await stream.result();
  await runtime.completeSimple(small, messages);
  const refreshed = await runtime.refresh({ allowNetwork: false });
  refreshed.errors.get("alpha")?.message.toUpperCase();
  const latest = findLatestResponse(messages);
  latest?.stopReason.toUpperCase();
  const selection = getBranchSelection(
    [{ type: "model_change", provider: "router", modelId: "auto" }],
    (provider, id) => runtime.getModel(provider, id),
  );
  selection?.modelId.toUpperCase();
  getVirtualModelState(
    [{ type: "custom", customType: VIRTUAL_MODEL_STATE_ENTRY, data: { provider: "router", modelId: "auto", state: { turns: 1 } } }],
    "router", "auto",
  );
  runtime.unregisterVirtualModel("router", "auto");
  runtime.unregisterProvider("local");
  await runtime.close();
  await runtime.dispose();
  return runtime;
}

export function checkContracts(runtime: ModelRuntime, request: ModelRouteRequest) {
  runtime.registerProvider(native);
  runtime.stream(small, [{ role: "user", content: "hi", timestamp: 1 }]);
  request.reason.toUpperCase();
  runtime.getAuth("alpha").then(auth => auth?.auth?.apiKey);
  runtime.getModelsOfType("chat").map(model => model.id);
  for (const image of runtime.getModelsOfType("image")) runtime.generateImages(image, { input: [] });
  const sync = new CredentialSynchronizationError("alpha", "login", { type: "api_key", key: "k" });
  sync.operation.toUpperCase();
  // @ts-expect-error This runtime is created through the offline factory.
  new ModelRuntime();
  // @ts-expect-error Disk credential storage is not supported.
  ModelRuntime.create({ authPath: "/tmp/auth.json" });
  ModelRuntime.create({ modelsPath: "/var/tmp/catalog/models.json", allowModelNetwork: false });
  ModelRuntime.create({ modelsPath: "C:/catalog/models.json" });
  // @ts-expect-error Relative catalog paths are rejected.
  ModelRuntime.create({ modelsPath: "models.json" });
  // @ts-expect-error Catalog paths must be JSON files.
  ModelRuntime.create({ modelsPath: "/var/tmp/models" });
  // @ts-expect-error Home-directory defaults are not a modelsPath.
  ModelRuntime.create({ modelsPath: "~/models.json" });
  // @ts-expect-error Network model discovery is not supported.
  ModelRuntime.create({ allowModelNetwork: true });
  // @ts-expect-error Remote catalog lookup is not supported.
  ModelRuntime.create({ catalogBaseUrl: "https://catalog.test" });
  // @ts-expect-error Disk model stores require a host opener.
  ModelRuntime.create({ modelsStorePath: "/tmp/models-store.json" });
  // @ts-expect-error Credential stores must implement read, list, modify and delete.
  ModelRuntime.create({ credentials: {} });
  runtime.refresh({ allowNetwork: true, providers: ["alpha"] });
  // @ts-expect-error Refresh policy must be boolean.
  runtime.refresh({ allowNetwork: "always" });
  // @ts-expect-error Login types are a closed set.
  runtime.login("alpha", "password", { prompt: async () => "k", notify() {} });
  // @ts-expect-error Login requires prompt and notify.
  runtime.login("alpha", "api_key", {});
  // @ts-expect-error Runtime API keys are strings.
  runtime.setRuntimeApiKey("alpha", 1);
  // @ts-expect-error Chat models cannot dispatch image generation.
  runtime.generateImages(small, { input: [] });
  // @ts-expect-error Chat models cannot dispatch classification.
  runtime.classify(small, { state: {}, questions: {} });
  // @ts-expect-error Image models cannot be classified.
  runtime.classify(painter, { state: {}, questions: {} });
  // @ts-expect-error Deferred handles need provider, modelId, api and id.
  runtime.fetchDeferred(small, { id: "job" });
  // @ts-expect-error Deferred streaming still needs a complete handle.
  runtime.streamDeferred(small, { id: "job" });
  runtime.getProviders().map(provider => provider.auth?.apiKey?.name);
  runtime.getProviders().map(provider => provider.id);
  // @ts-expect-error Credential listing stays on the injected store.
  runtime.listCredentials();
  runtime.getAllAvailable().then(models => models.map(model => model.id));
  const settled: Promise<void> = runtime.settleCredentialWrites();
  void settled;
  // @ts-expect-error Provider types are closed over supported operations.
  runtime.getModelsOfType("video");
  // @ts-expect-error Named registration requires a provider config.
  runtime.registerProvider("local");
  // @ts-expect-error Virtual models must declare route().
  runtime.registerVirtualModel({ provider: "router", id: "auto", name: "Auto" });
  runtime.registerVirtualModel({
    provider: "router", id: "auto", name: "Auto",
    // @ts-expect-error Runtime routers receive the request only.
    route(req: ModelRouteRequest, ctx: { cwd: string }) { return { model: small, thinkingLevel: req.thinkingLevel }; },
  });
  // @ts-expect-error Route reasons are a closed set.
  runtime.resolveModel(small, [], { reason: "manual", thinkingLevel: "off" });
  // @ts-expect-error Thinking levels are a closed set.
  runtime.resolveModel(small, [], { reason: "user", thinkingLevel: "ultra" });
  // @ts-expect-error createVirtualModel still needs provider, id and name.
  createVirtualModel({ id: "auto", name: "Auto" });
  // @ts-expect-error isVirtualModel reads the catalog api field.
  isVirtualModel({ id: "auto" });
}
