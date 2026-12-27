import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime is required");
}

const workspace = fileURLToPath(new URL("../../build/registry-attributes-tests", import.meta.url));

function fixture(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(workspace, "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function writeCatalog(dir, providers) {
  const modelsPath = join(dir, "models.json");
  writeFileSync(modelsPath, JSON.stringify({ providers }));
  return modelsPath;
}

async function createRuntime(t, providers) {
  const runtime = await ModelRuntime.create({
    modelsPath: writeCatalog(fixture(t), providers),
    allowModelNetwork: false,
  });
  t.after(() => runtime.dispose?.());
  return runtime;
}

function chat(id, extras = {}) {
  return {
    id, name: id, api: "openai-completions", provider: extras.provider,
    baseUrl: "https://native.test/v1", input: ["text"], reasoning: false,
    contextWindow: 1000, maxTokens: 100, ...extras,
  };
}

function nativeProvider(id, models, extras = {}) {
  return {
    id,
    name: extras.name ?? id,
    auth: { apiKey: { name: "Key", resolve: async () => ({ auth: {}, source: "test" }) } },
    getModels: () => models.map(model => chat(model.id, { ...model, provider: id })),
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
    ...extras.provider,
  };
}

function oauthConfig(name) {
  return {
    name,
    login: async () => ({ access: "access", refresh: "refresh", expires: 1 }),
    refreshToken: async credentials => credentials,
    getApiKey: credentials => credentials.access,
  };
}

test("custom chat models inherit openai-completions before the first catalog api", async t => {
  const runtime = await createRuntime(t, {
    gateway: { models: [{ id: "added-chat", name: "Added chat" }] },
  });
  runtime.registerNativeProvider(nativeProvider("gateway", [
    { id: "first-chat", api: "anthropic-messages", baseUrl: "https://messages.test/v1" },
    { id: "second-chat", api: "openai-completions", baseUrl: "https://completions.test/v1" },
  ]));

  const added = runtime.getModel("gateway", "added-chat");
  assert.equal(added?.api, "openai-completions");
  assert.equal(added?.baseUrl, "https://completions.test/v1");

  const keptRuntime = await createRuntime(t, {
    gateway: { models: [{ id: "kept-chat", name: "Kept chat" }] },
  });
  keptRuntime.registerNativeProvider(nativeProvider("gateway", [
    { id: "kept-chat", api: "anthropic-messages", baseUrl: "https://kept.test/v1" },
    { id: "second-chat", api: "openai-completions", baseUrl: "https://completions.test/v1" },
  ]));
  assert.equal(keptRuntime.getModel("gateway", "kept-chat")?.api, "anthropic-messages");
  assert.equal(keptRuntime.getModel("gateway", "kept-chat")?.baseUrl, "https://kept.test/v1");
});

test("provider compat merges onto custom chat models and nested routing", async t => {
  const runtime = await createRuntime(t, {
    demo: {
      baseUrl: "https://example.test/v1",
      apiKey: "demo-key",
      api: "openai-completions",
      compat: {
        supportsUsageInStreaming: false,
        promptCacheKeyMode: "enabled",
        supportsLongCacheRetention: false,
        supportsEagerToolInputStreaming: false,
        openRouterRouting: { order: ["alpha"], extra: true },
      },
      models: [
        { id: "plain-chat" },
        { id: "override-chat", compat: { promptCacheKeyMode: "disabled", openRouterRouting: { only: ["beta"] } } },
      ],
    },
  });
  assert.equal(runtime.getError(), undefined);

  const plain = runtime.getModel("demo", "plain-chat");
  assert.equal(plain?.compat?.supportsUsageInStreaming, false);
  assert.equal(plain?.compat?.promptCacheKeyMode, "enabled");
  assert.equal(plain?.compat?.supportsLongCacheRetention, false);
  assert.equal(plain?.compat?.supportsEagerToolInputStreaming, false);
  assert.deepEqual(plain?.compat?.openRouterRouting, { order: ["alpha"], extra: true });

  const overridden = runtime.getModel("demo", "override-chat");
  assert.equal(overridden?.compat?.promptCacheKeyMode, "disabled");
  assert.equal(overridden?.compat?.supportsLongCacheRetention, false);
  assert.deepEqual(overridden?.compat?.openRouterRouting, { order: ["alpha"], extra: true, only: ["beta"] });
});

test("builtin provider compat deep-merges nested chat fields", async t => {
  const runtime = await createRuntime(t, {
    gateway: {
      compat: {
        supportsUsageInStreaming: false,
        openRouterRouting: { only: ["gamma"] },
        chatTemplateKwargs: { thinking: true },
      },
    },
  });
  runtime.registerNativeProvider(nativeProvider("gateway", [{
    id: "listed-chat",
    compat: {
      supportsStrictMode: true,
      openRouterRouting: { order: ["alpha"], extra: true },
      chatTemplateKwargs: { preserve: true },
    },
  }]));

  const model = runtime.getModel("gateway", "listed-chat");
  assert.equal(model?.compat?.supportsUsageInStreaming, false);
  assert.equal(model?.compat?.supportsStrictMode, true);
  assert.deepEqual(model?.compat?.openRouterRouting, { order: ["alpha"], extra: true, only: ["gamma"] });
  assert.deepEqual(model?.compat?.chatTemplateKwargs, { preserve: true, thinking: true });
});

test("modelOverrides merge sampling, prompt cache, thinking map, and nested compat", async t => {
  const runtime = await createRuntime(t, {
    gateway: {
      models: [{
        id: "custom-chat",
        samplingParams: { temperature: 1, top_p: 0.95, top_k: 0 },
        samplingParamsByThinkingLevel: { low: { temperature: 0.6, top_p: 0.95 }, high: { temperature: 0.8 } },
        promptCache: { short: 120 },
        thinkingLevelMap: { high: "high" },
        compat: { openRouterRouting: { order: ["alpha"], extra: true }, supportsFinishReason: true },
      }],
      modelOverrides: {
        "custom-chat": {
          samplingParamsByThinkingLevel: { low: { temperature: 0.5, top_k: 20 }, max: { temperature: 1 } },
          promptCache: { long: 1800 },
          thinkingLevelMap: { off: null, high: "max" },
          compat: { openRouterRouting: { only: ["beta"] }, supportsFinishReason: false },
        },
        "listed-chat": {
          samplingParams: { top_p: 0.9 },
          samplingParamsByThinkingLevel: { high: { temperature: 0.8 } },
          promptCache: { short: 300 },
        },
        "cached-chat": { promptCache: { long: 1800 } },
      },
    },
  });
  runtime.registerNativeProvider(nativeProvider("gateway", [
    { id: "listed-chat" },
    { id: "cached-chat", promptCache: { short: 300 } },
    { id: "plain-chat" },
  ], { provider: { chatApis: ["openai-completions"] } }));

  const custom = runtime.getModel("gateway", "custom-chat");
  assert.deepEqual(custom?.samplingParams, { temperature: 1, top_p: 0.95, top_k: 0 });
  assert.deepEqual(custom?.samplingParamsByThinkingLevel, {
    low: { temperature: 0.5, top_p: 0.95, top_k: 20 },
    high: { temperature: 0.8 },
    max: { temperature: 1 },
  });
  assert.deepEqual(custom?.promptCache, { short: 120, long: 1800 });
  assert.deepEqual(custom?.thinkingLevelMap, { high: "max", off: null });
  assert.equal(custom?.compat?.supportsFinishReason, false);
  assert.deepEqual(custom?.compat?.openRouterRouting, { order: ["alpha"], extra: true, only: ["beta"] });

  const listed = runtime.getModel("gateway", "listed-chat");
  assert.deepEqual(listed?.samplingParams, { top_p: 0.9 });
  assert.deepEqual(listed?.samplingParamsByThinkingLevel, { high: { temperature: 0.8 } });
  assert.deepEqual(listed?.promptCache, { short: 300 });

  assert.deepEqual(runtime.getModel("gateway", "cached-chat")?.promptCache, { short: 300, long: 1800 });
  assert.equal(runtime.getModel("gateway", "plain-chat")?.samplingParams, undefined);
  assert.equal(runtime.getModel("gateway", "plain-chat")?.promptCache, undefined);
});

test("dynamic extension models receive thinkingLevelMap overrides", async t => {
  const runtime = await createRuntime(t, {
    "extension-gateway": {
      modelOverrides: {
        "extension-chat": {
          name: "Overridden Extension Model",
          thinkingLevelMap: { off: null, high: "max" },
        },
      },
    },
  });
  runtime.registerProvider("extension-gateway", {
    baseUrl: "https://provider.test/v1",
    apiKey: "test-key",
    api: "openai-completions",
    models: [{
      id: "extension-chat", name: "Extension Model", reasoning: true, input: ["text"],
      contextWindow: 1000, maxTokens: 100, thinkingLevelMap: { high: "high", low: "low" },
    }],
  });

  const model = runtime.getModel("extension-gateway", "extension-chat");
  assert.equal(model?.name, "Overridden Extension Model");
  assert.deepEqual(model?.thinkingLevelMap, { high: "max", low: "low", off: null });
});

test("oauth name is the display name only when provider names are absent", async t => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose?.());

  runtime.registerProvider("oauth-gateway", {
    baseUrl: "https://provider.test/v1",
    api: "openai-completions",
    oauth: oauthConfig("OAuth Gateway"),
    models: [{ id: "oauth-chat", name: "OAuth chat", api: "openai-completions", baseUrl: "https://provider.test/v1" }],
  });
  assert.equal(runtime.getProvider("oauth-gateway")?.name, "OAuth Gateway");

  runtime.registerProvider("named-gateway", {
    name: "Named Gateway",
    baseUrl: "https://provider.test/v1",
    api: "openai-completions",
    oauth: oauthConfig("OAuth Gateway"),
    models: [{ id: "named-chat", name: "Named chat", api: "openai-completions", baseUrl: "https://provider.test/v1" }],
  });
  assert.equal(runtime.getProvider("named-gateway")?.name, "Named Gateway");

  runtime.registerNativeProvider(nativeProvider("native-gateway", [{ id: "native-chat" }], { name: "Native Gateway" }));
  runtime.registerProvider("native-gateway", { oauth: oauthConfig("OAuth Gateway") });
  assert.equal(runtime.getProvider("native-gateway")?.name, "Native Gateway");
});
