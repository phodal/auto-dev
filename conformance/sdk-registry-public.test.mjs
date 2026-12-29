import assert from "node:assert/strict";
import { test } from "node:test";
import * as sdk from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { ModelRegistry, clearApiKeyCache } from "../coding-agent/js/model-registry.mjs";

if (typeof sdk.JsModelRuntime !== "function") throw new Error("Compiled Kotlin ModelRuntime is required");
if (typeof sdk.JsModelRegistry !== "function") throw new Error("Compiled Kotlin ModelRegistry is required");
if (ModelRegistry !== sdk.JsModelRegistry) throw new Error("model-registry.mjs must export the Kotlin class");

function streamOf(text, onRequest) {
  return (model, context, options) => {
    onRequest?.({ model, context, options });
    const message = {
      role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [{ type: "text", text }], stopReason: "stop", timestamp: 1,
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

function chat(id, extras = {}) {
  return {
    id, name: id, api: "memory", reasoning: false, input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000, maxTokens: 32, ...extras,
  };
}

function image(id) {
  return {
    type: "image", id, name: id, api: "test-images",
    baseUrl: "https://images.test/v1", input: ["text"], output: ["image"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
  };
}

function classifier(id) {
  return {
    type: "classifier", id, name: id, api: "test-classifier",
    baseUrl: "https://classifier.test/v1", input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 1000,
  };
}

function memoryStore(seed = {}) {
  const data = { ...seed };
  return {
    async read(providerId) { return data[providerId]; },
    async list() {
      return Object.entries(data).map(([providerId, credential]) => ({ providerId, type: credential.type }));
    },
    async modify(providerId, update) {
      const next = await update(data[providerId]);
      if (next) data[providerId] = next;
      else delete data[providerId];
      return data[providerId];
    },
    async delete(providerId) { delete data[providerId]; },
  };
}

async function openRegistry(credentials) {
  const runtime = await ModelRuntime.create({
    modelsPath: null, allowModelNetwork: false, credentials,
  });
  return { runtime, registry: new ModelRegistry(runtime) };
}

function namedConfig(id, extras = {}) {
  return {
    name: extras.name ?? "Demo Provider",
    baseUrl: "https://provider.test/v1",
    apiKey: extras.apiKey ?? "literal-key",
    api: "memory",
    headers: extras.headers,
    authHeader: extras.authHeader,
    models: extras.models ?? [chat(id, extras.model)],
    streamSimple: extras.streamSimple ?? streamOf("ok"),
    images: extras.images,
    classifiers: extras.classifiers,
  };
}

test("named and native registration stay on the public facade", async () => {
  const { runtime, registry } = await openRegistry();
  registry.registerProvider("demo", namedConfig("demo-model", { headers: { "x-provider": "p" }, model: { headers: { "x-model": "m" } } }));
  assert.equal(registry.find("demo", "demo-model")?.id, "demo-model");
  assert.equal(registry.getAll().some(model => model.provider === "demo"), true);
  assert.equal(registry.getAvailable().some(model => model.id === "demo-model"), true);
  assert.equal(registry.getProviderDisplayName("demo"), "Demo Provider");
  assert.equal(registry.getProviderDisplayName("missing-provider"), "missing-provider");
  assert.deepEqual([...registry.getRegisteredProviderIds()], ["demo"]);
  assert.equal(registry.hasConfiguredAuth(registry.find("demo", "demo-model")), true);
  assert.equal(registry.isUsingOAuth(registry.find("demo", "demo-model")), false);

  const listed = registry.getAll();
  listed.pop();
  assert.equal(registry.find("demo", "demo-model")?.id, "demo-model");

  registry.registerProvider({
    id: "native",
    name: "Native Provider",
    auth: { apiKey: { name: "native", resolve: async () => ({ auth: { apiKey: "native-key" }, source: "native" }) } },
    getModels: () => [{ ...chat("n"), api: "memory", provider: "native", baseUrl: "https://native.test/v1" }],
    stream: streamOf("n"),
    streamSimple: streamOf("n"),
  });
  assert.equal(registry.getRegisteredNativeProvider("native")?.id, "native");
  assert.equal(registry.getProviderDisplayName("native"), "Native Provider");
  assert.equal(await registry.getApiKeyForProvider("native"), "native-key");

  registry.unregisterProvider("demo");
  assert.equal(registry.find("demo", "demo-model"), undefined);
  assert.equal(registry.getRegisteredProviderIds().includes("demo"), false);
  await runtime.close();
});

test("registerProvider rejects missing config and failed replacements stay atomic", async () => {
  const { runtime, registry } = await openRegistry();
  assert.throws(() => registry.registerProvider("demo"), /Provider config is required when registering by name/);
  registry.registerProvider("keep", namedConfig("keep-model"));
  assert.throws(() => registry.registerProvider("broken", { streamSimple: streamOf("no") }), /"api" is required when registering streamSimple/);
  assert.throws(() => registry.registerProvider("keep", {
    baseUrl: "https://provider.test/v2", apiKey: "keep-key",
    models: [{ id: "broken-model", name: "Broken Model", reasoning: false, input: ["text"] }],
  }), /no "api" specified/);
  assert.equal(registry.find("keep", "keep-model")?.id, "keep-model");
  await registry.refresh();
  assert.equal(registry.find("keep", "keep-model")?.id, "keep-model");
  await runtime.close();
});

test("credential routing uses registered literals and stored keys only", async () => {
  const { runtime, registry } = await openRegistry(memoryStore({
    stored: { type: "api_key", key: "stored-key" },
  }));
  registry.registerProvider("demo", namedConfig("demo-model", {
    headers: { "x-provider": "p" }, model: { headers: { "x-model": "m" } },
  }));
  const model = registry.find("demo", "demo-model");
  assert.equal(await registry.getApiKeyForProvider("demo"), "literal-key");
  const auth = await registry.getApiKeyAndHeaders(model);
  assert.equal(auth.ok, true);
  assert.equal(auth.apiKey, "literal-key");
  assert.equal(auth.headers?.["x-provider"], "p");
  assert.equal(auth.headers?.["x-model"], "m");
  const named = await registry.getProviderAuth("demo");
  assert.equal(named.auth.apiKey, "literal-key");

  registry.registerProvider("stored", namedConfig("stored-model", { apiKey: "config-key" }));
  assert.equal(await registry.getApiKeyForProvider("stored"), "stored-key");

  registry.registerProvider("env-ref", namedConfig("env-model", { apiKey: "$OFFLINE_KEY" }));
  assert.equal(await registry.getApiKeyForProvider("env-ref"), undefined);

  registry.registerProvider("command-key", namedConfig("cmd-model", { apiKey: "!echo unique-token-not-run" }));
  assert.equal(await registry.getApiKeyForProvider("command-key"), undefined);
  assert.deepEqual(registry.getProviderAuthStatus("command-key"), { configured: false });

  registry.registerProvider("header-only", {
    baseUrl: "https://example.test/v1", api: "memory", authHeader: true,
    models: [chat("test-model")], streamSimple: streamOf("ok"),
  });
  assert.deepEqual(await registry.getApiKeyAndHeaders(registry.find("header-only", "test-model")), {
    ok: false, error: 'No API key found for "header-only"',
  });

  const missing = { ...model, provider: "missing-provider", headers: { "X-Static-Model": "static-value" } };
  assert.deepEqual(await registry.getApiKeyAndHeaders(missing), {
    ok: true, headers: { "X-Static-Model": "static-value" },
  });
  await runtime.close();
});

test("virtual models register, resolve credentials on the physical target, and unregister", async () => {
  const seen = [];
  const { runtime, registry } = await openRegistry();
  registry.registerProvider("beta", namedConfig("chat", {
    apiKey: "beta-key", streamSimple: streamOf("routed", request => seen.push(request)),
  }));
  registry.registerVirtualModel({
    provider: "router", id: "auto", name: "Auto",
    route: () => ({ model: registry.find("beta", "chat"), thinkingLevel: "off" }),
  });
  const virtual = registry.find("router", "auto");
  assert.equal(virtual?.api, "pi-virtual");
  assert.equal(registry.hasConfiguredAuth(virtual), true);
  assert.deepEqual(await registry.getProviderAuth("router"), { auth: {}, source: "virtual" });
  const stream = registry.streamSimple(virtual, { messages: [{ role: "user", content: "hi", timestamp: 1 }] });
  const message = await stream.result();
  assert.equal(message.content[0].text, "routed");
  assert.equal(seen[0].model.provider, "beta");
  assert.equal(seen[0].options.apiKey, "beta-key");
  registry.unregisterVirtualModel("router", "auto");
  assert.equal(registry.find("router", "auto"), undefined);
  await runtime.close();
});

test("chat image and classifier lookups stay isolated by type", async () => {
  const observed = [];
  const { runtime, registry } = await openRegistry();
  registry.registerProvider("hybrid", {
    api: "memory",
    apiKey: "extension-secret",
    models: [chat("shared"), image("shared"), classifier("judge")],
    streamSimple: streamOf("chat"),
    images: { "test-images": { generateImages: async (model, _context, options) => {
      observed.push({ kind: "image", apiKey: options?.apiKey, type: model.type });
      return { api: model.api, provider: model.provider, model: model.id, output: [], stopReason: "stop", timestamp: 0 };
    } } },
    classifiers: { "test-classifier": { classify: async (model, _context, options) => {
      observed.push({ kind: "classifier", apiKey: options?.apiKey, type: model.type });
      return { api: model.api, provider: model.provider, model: model.id, answers: {}, stopReason: "stop", timestamp: 0 };
    } } },
  });
  assert.deepEqual(registry.getAll().map(model => model.id), ["shared"]);
  assert.equal(registry.find("hybrid", "judge"), undefined);
  assert.equal(registry.findOfType("image", "hybrid", "shared")?.type, "image");
  assert.equal(registry.getModelOfType("classifier", "hybrid", "judge")?.type, "classifier");
  assert.deepEqual(registry.getModelsOfType("image", "hybrid").map(model => model.id), ["shared"]);
  assert.equal((await registry.generateImages(registry.getModelOfType("image", "hybrid", "shared"), { input: [{ type: "text", text: "x" }] })).stopReason, "stop");
  assert.equal((await registry.classify(registry.getModelOfType("classifier", "hybrid", "judge"), {
    state: {}, questions: { approved: { type: "bool", instructions: "ok?", criteria: { true: "y", false: "n" } } },
  })).stopReason, "stop");
  assert.deepEqual(observed, [
    { kind: "image", apiKey: "extension-secret", type: "image" },
    { kind: "classifier", apiKey: "extension-secret", type: "classifier" },
  ]);
  await runtime.close();
});

test("auth status and registration reflect the active layer only", async () => {
  const { runtime, registry } = await openRegistry();
  registry.registerProvider("demo", namedConfig("demo-model"));
  const snapshot = registry.getRegisteredProviderConfig("demo");
  assert.equal(snapshot.apiKey, "literal-key");
  snapshot.apiKey = "replaced";
  assert.equal(registry.getRegisteredProviderConfig("demo").apiKey, "literal-key");
  assert.deepEqual(registry.getProviderAuthStatus("demo"), { configured: true, source: "fallback" });
  registry.unregisterProvider("demo");
  assert.equal(registry.getRegisteredProviderConfig("demo"), undefined);
  assert.deepEqual(registry.getProviderAuthStatus("demo"), { configured: false });
  clearApiKeyCache();
  assert.equal(registry.getError(), undefined);
  await runtime.close();
});

test("unloading a registration restores its underlying host provider", async t => {
  const builtin = {
    id: "host", name: "Host", getModels: () => [chat("original", { provider: "host" })],
    streamSimple: streamOf("host"), stream: streamOf("host"),
  };
  const runtime = await ModelRuntime.create({ builtinProviders: [builtin] });
  t.after(() => runtime.dispose());
  const registry = new ModelRegistry(runtime);
  assert.equal(registry.find("host", "original").id, "original");
  assert.equal(registry.getRegisteredNativeProvider("host"), undefined);
  assert.deepEqual(registry.getRegisteredProviderIds(), []);
  registry.registerProvider("host", namedConfig("temporary"));
  assert.equal(registry.find("host", "temporary").id, "temporary");
  assert.deepEqual(registry.getRegisteredProviderIds(), ["host"]);
  registry.unregisterProvider("host");
  assert.deepEqual(registry.getRegisteredProviderIds(), []);
  assert.equal(registry.find("host", "temporary"), undefined);
  assert.equal(registry.find("host", "original").id, "original");
  assert.equal(registry.getProvider("host").name, "Host");
});
