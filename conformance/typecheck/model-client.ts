import type { Model } from "../../agent/js/index.mjs";
import {
  ModelConfig, loadModelsConfig, type AbsoluteModelsJsonPath, type ModelsJsonProvider,
} from "../../coding-agent/js/model-config.mjs";
import { composeModelProvider } from "../../coding-agent/js/provider-composer.mjs";
import {
  ModelRuntime, type AgentSessionServices, type CreateAgentSessionServicesOptions, type CreateModelRuntimeOptions,
  type ModelsStore, type NativeRuntimeProvider, type RuntimeApiProviders,
} from "../../coding-agent/js/model-runtime.mjs";
import type { NativeProvider, ProviderConfig, RefreshModelsContext } from "../../coding-agent/js/extensions.mjs";

const catalogPath: AbsoluteModelsJsonPath = "/var/tmp/local-catalog/models.json";
const windowsPath: AbsoluteModelsJsonPath = "C:\\catalog\\models.json";

const native: NativeProvider = {
  id: "native",
  getModels: () => [{
    id: "account", name: "Account", api: "memory", provider: "native", baseUrl: "https://native.test/v1",
    reasoning: false, input: ["text"], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000, maxTokens: 100,
  }],
};

const overlay: ProviderConfig = {
  models: [{ id: "extension-only", api: "memory", baseUrl: "https://ext.test/v1" }],
};

const modelsStore: ModelsStore = {
  async read() { return undefined; },
  async write() {},
  async delete() {},
};

const apiProviders: RuntimeApiProviders = {
  getImagesApiProvider(api) {
    api.toUpperCase();
    return undefined;
  },
  getClassifierApiProvider(api) {
    api.toUpperCase();
    return undefined;
  },
};

function inspectRefresh(context: RefreshModelsContext) {
  context.stored?.models.map(model => model.id.toUpperCase());
  context.allowNetwork.valueOf();
  context.signal.aborted.valueOf();
  context.baseUrl?.toUpperCase();
  return context.publish({ persist: { models: [] }, update() {} });
}

const refreshing: NativeRuntimeProvider = {
  id: "dynamic",
  async refreshModels(context) { await inspectRefresh(context); },
};

const overlayRefresh: ProviderConfig = {
  refreshModels: async context => {
    await inspectRefresh(context);
    return [];
  },
};

export async function client() {
  const empty = await ModelConfig.load();
  empty.getProviderIds().map(id => id.toUpperCase());
  empty.getError();
  const skipped = await loadModelsConfig(null);
  skipped.getProvider("missing");
  const loaded = await loadModelsConfig(catalogPath);
  const provider: ModelsJsonProvider | undefined = loaded.getProvider("native");
  provider?.models?.map(model => model.id.toUpperCase());
  provider?.modelOverrides?.account?.contextWindow?.toFixed();
  const image = provider?.models?.find(model => model.type === "image");
  if (image?.type === "image") image.output?.map(kind => kind.toUpperCase());
  const classifier = provider?.models?.find(model => model.type === "classifier");
  if (classifier?.type === "classifier") classifier.contextWindow.toFixed();
  await loadModelsConfig(windowsPath);
  const options = { modelsPath: catalogPath, allowModelNetwork: false } satisfies CreateModelRuntimeOptions;
  const runtime = await ModelRuntime.create(options);
  runtime.getError();
  runtime.getRegisteredProviderIds().map(id => id.toUpperCase());
  const injected = {
    modelsPath: catalogPath, allowModelNetwork: false, modelsStore, apiProviders,
  } satisfies CreateModelRuntimeOptions;
  const stored = await ModelRuntime.create(injected);
  stored.registerNativeProvider(refreshing);
  stored.registerProvider("lazy", overlayRefresh);
  await stored.refresh({ allowNetwork: false, providers: ["dynamic"] });
  const sessionOptions = {
    cwd: "/var/tmp/session", modelsPath: null, allowModelNetwork: false, modelsStore, apiProviders,
  } satisfies CreateAgentSessionServicesOptions;
  sessionOptions.modelsStore?.read("dynamic");
  sessionOptions.apiProviders?.getImagesApiProvider?.("local-image");
  const composed = composeModelProvider("native", native, loaded, undefined);
  composed.id.toUpperCase();
  composed.auth?.apiKey?.name?.toUpperCase();
  composed.getModels?.().map(model => model.id);
  composed.getAllModels?.().map(model => model.id);
  const replaced = composeModelProvider("native", native, loaded, overlay);
  replaced.getModels?.().map((model: Model) => model.provider.toUpperCase());
  await stored.close();
  await runtime.close();
  return { loaded, composed, replaced };
}

export function checkContracts(config: ModelConfig, runtime: ModelRuntime, services: AgentSessionServices) {
  config.getProviderIds();
  runtime.getProvider("native")?.auth?.oauth?.isSubscription?.valueOf();
  services.agentDir.toUpperCase();
  services.diagnostics.map(item => item.message.toUpperCase());
  // @ts-expect-error Catalog loading requires an absolute JSON path.
  ModelConfig.load("models.json");
  // @ts-expect-error Catalog files cannot be directories.
  loadModelsConfig("/var/tmp/local-catalog");
  // @ts-expect-error Home-relative catalog paths are not absolute.
  loadModelsConfig("~/models.json");
  // @ts-expect-error composeModelProvider needs a provider id.
  composeModelProvider();
  // @ts-expect-error Provider ids are strings.
  composeModelProvider(1, native, config);
  const invalid: ModelsJsonProvider = {
    models: [
      // @ts-expect-error Classifier catalog entries require contextWindow.
      { type: "classifier", id: "grade" },
    ],
  };
  // @ts-expect-error Disk credential files stay outside catalog options.
  ModelRuntime.create({ modelsPath: catalogPath, authPath: "/tmp/auth.json" });
  // @ts-expect-error Network catalog refresh stays disabled.
  ModelRuntime.create({ modelsPath: catalogPath, allowModelNetwork: true });
  // @ts-expect-error Disk model stores require a host opener.
  ModelRuntime.create({ modelsStorePath: "/tmp/models-store.json" });
  // @ts-expect-error Models stores need read, write and delete.
  ModelRuntime.create({ modelsStore: { async read() { return undefined; } } });
  // @ts-expect-error Host API providers are lookup objects.
  ModelRuntime.create({ apiProviders: [{ id: "injected-api" }] });
  // @ts-expect-error Create options take AbortSignal, not the controller.
  ModelRuntime.create({ signal: new AbortController() });
  const hidden: NativeRuntimeProvider = {
    id: "dynamic",
    async refreshModels(context) {
      // @ts-expect-error Refresh callbacks receive a signal, not the controller.
      context.controller;
      // @ts-expect-error Force is not part of the current refresh context.
      context.force;
      // @ts-expect-error Publication persist is a store entry or null.
      await context.publish({ persist: [] });
    },
  };
  runtime.registerNativeProvider(hidden);
  // @ts-expect-error Session services do not return the injected store.
  services.modelsStore;
  // @ts-expect-error Session services do not return injected API providers.
  services.apiProviders;
  // @ts-expect-error Session services do not expose a controller.
  services.controller;
  // @ts-expect-error Session services also require a host opener for disk paths.
  const diskStore: CreateAgentSessionServicesOptions = { cwd: "/tmp/session", modelsStorePath: "/tmp/models-store.json" };
  // @ts-expect-error Network discovery stays disabled on session services.
  const networked: CreateAgentSessionServicesOptions = { cwd: "/tmp/session", allowModelNetwork: true };
  // @ts-expect-error Session services take AbortSignal, not the controller.
  const controlled: CreateAgentSessionServicesOptions = { cwd: "/tmp/session", signal: new AbortController() };
  void diskStore; void networked; void controlled;
  return invalid;
}
