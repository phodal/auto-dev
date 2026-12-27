import assert from "node:assert/strict";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

const catalogRoot = fileURLToPath(new URL("../../build/overlay-catalogs", import.meta.url));

function memoryStream(calls, text = "from base") {
  return (model, context, options) => {
    calls.push({ id: model.id, api: model.api, baseUrl: model.baseUrl, options });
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

function nativeProvider(id, models, extras = {}) {
  const calls = extras.calls ?? [];
  const streamSimple = extras.streamSimple ?? memoryStream(calls);
  return {
    id,
    name: extras.name ?? id,
    auth: extras.auth ?? { apiKey: { name: "Key", resolve: async () => ({ auth: {}, source: "test" }) } },
    getModels: extras.getModels ?? (() => models.map(model => ({
      api: "openai-completions", provider: id, input: ["text"], baseUrl: "https://native.test/v1",
      reasoning: false, contextWindow: 1000, maxTokens: 100, ...model,
    }))),
    stream: extras.stream ?? streamSimple,
    streamSimple,
    ...extras.provider,
  };
}

function writeCatalog(name, value) {
  mkdirSync(catalogRoot, { recursive: true });
  const modelsPath = join(catalogRoot, name);
  writeFileSync(modelsPath, JSON.stringify(value));
  return modelsPath;
}

async function createRuntime(modelsJson) {
  if (!modelsJson) return ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  return ModelRuntime.create({
    modelsPath: writeCatalog(`overlay-${Date.now()}-${Math.random().toString(16).slice(2)}.json`, modelsJson),
    allowModelNetwork: false,
  });
}

function requireRuntimeApi(runtime) {
  for (const name of [
    "getProvider", "getRegisteredNativeProvider", "getRegisteredProviderIds", "fetchDeferred", "cancelDeferred",
  ]) {
    assert.equal(typeof runtime[name], "function", `production ModelRuntime must expose ${name} from Kotlin`);
  }
}

test("models.json merges onto native models and keeps extension getter fallback", async () => {
  const runtime = await createRuntime({
    providers: {
      native: {
        baseUrl: "http://127.0.0.1:9/v1",
        headers: { "X-Overlay": "1" },
        models: [{ id: "local", api: "openai-completions" }],
        modelOverrides: { account: { contextWindow: 4242 } },
      },
    },
  });
  requireRuntimeApi(runtime);
  const native = nativeProvider("native", [{ id: "account", name: "Account" }], {
    provider: { getDefaultModelId: () => "account", chatApis: ["openai-completions"] },
  });
  runtime.registerNativeProvider(native);
  runtime.registerProvider("native", {
    getDefaultModelId() { throw new Error("extension failed"); },
  });

  assert.equal(runtime.getRegisteredNativeProvider("native"), native);
  assert.equal(runtime.getProvider("native").getDefaultModelId(), "account");
  assert.deepEqual(runtime.getRegisteredProviderIds().slice().sort(), ["native"]);
  assert.equal(runtime.getModel("native", "account").contextWindow, 4242);
  assert.equal(runtime.getModel("native", "account").baseUrl, "http://127.0.0.1:9/v1");
  assert.equal(runtime.getModel("native", "local").baseUrl, "http://127.0.0.1:9/v1");
  const auth = await runtime.getAuth(runtime.getModel("native", "account"));
  assert.equal(auth.auth.headers["X-Overlay"], "1");
});

test("listed chat api uses native stream before a model exists on it", async () => {
  const runtime = await createRuntime({
    providers: {
      native: { baseUrl: "http://127.0.0.1:9/v1", models: [{ id: "local", api: "openai-completions" }] },
    },
  });
  requireRuntimeApi(runtime);
  const calls = [];
  runtime.registerNativeProvider(nativeProvider("native", [], {
    calls,
    getModels: () => [],
    provider: { chatApis: ["openai-completions"] },
  }));

  const result = await runtime.completeSimple(runtime.getModel("native", "local"), { messages: [] });
  assert.equal(result.errorMessage, undefined);
  assert.deepEqual(calls.map(call => call.id), ["local"]);
  assert.equal(calls[0].baseUrl, "http://127.0.0.1:9/v1");
});

test("native stream is unused when the provider lists no chat api", async () => {
  const runtime = await createRuntime({
    providers: {
      native: { baseUrl: "http://127.0.0.1:9/v1", models: [{ id: "local", api: "openai-completions" }] },
    },
  });
  requireRuntimeApi(runtime);
  const calls = [];
  runtime.registerNativeProvider(nativeProvider("native", [], { calls, getModels: () => [] }));

  const result = await runtime.completeSimple(runtime.getModel("native", "local"), { messages: [] });
  assert.deepEqual(calls, []);
  assert.equal(result.stopReason, "error");
});

test("config streamSimple wins only for its own api", async () => {
  const runtime = await createRuntime({
    providers: {
      native: {
        models: [{ id: "proxy", api: "overlay-api", baseUrl: "https://overlay.test/v1" }],
      },
    },
  });
  requireRuntimeApi(runtime);
  const nativeCalls = [];
  const overlayCalls = [];
  runtime.registerNativeProvider(nativeProvider("native", [
    { id: "account", name: "Account", api: "openai-completions" },
  ], { calls: nativeCalls, provider: { chatApis: ["openai-completions"] } }));
  runtime.registerProvider("native", {
    api: "overlay-api",
    streamSimple: memoryStream(overlayCalls, "from overlay"),
  });

  const overlay = await runtime.completeSimple(runtime.getModel("native", "proxy"), { messages: [] });
  const base = await runtime.completeSimple(runtime.getModel("native", "account"), { messages: [] });
  assert.equal(overlay.content[0].text, "from overlay");
  assert.equal(base.content[0].text, "from base");
  assert.deepEqual(overlayCalls.map(call => call.id), ["proxy"]);
  assert.deepEqual(nativeCalls.map(call => call.id), ["account"]);
});

test("extension models replace undeclared native models", async () => {
  const runtime = await createRuntime();
  requireRuntimeApi(runtime);
  runtime.registerNativeProvider(nativeProvider("mixed", [
    { id: "built-in-chat", name: "Built-in chat", api: "memory" },
  ], {
    provider: {
      getAllModels: () => [
        { id: "built-in-chat", name: "Built-in chat", api: "memory", provider: "mixed", baseUrl: "https://native.test/v1" },
        { id: "built-in-image", type: "image", api: "test-images", provider: "mixed", baseUrl: "https://images.test/v1" },
        { id: "built-in-classifier", type: "classifier", api: "test-classifier", provider: "mixed", baseUrl: "https://score.test/v1", contextWindow: 1000 },
      ],
    },
  }));
  runtime.registerProvider("mixed", {
    api: "memory",
    apiKey: "extension-secret",
    models: [{ id: "extension-chat", name: "Extension chat", api: "memory", baseUrl: "https://chat-proxy.test/v1" }],
    streamSimple: memoryStream([]),
  });
  assert.deepEqual(runtime.getAllModels("mixed").map(model => [model.type ?? "chat", model.id]), [
    ["chat", "extension-chat"],
  ]);
  assert.equal(runtime.getModel("mixed", "extension-chat")?.baseUrl, "https://chat-proxy.test/v1");
  assert.deepEqual(runtime.getModelsOfType("image", "mixed"), []);
  assert.deepEqual(runtime.getModelsOfType("classifier", "mixed"), []);
});

test("unregister removes both layers and a broken overlay keeps native models", async () => {
  const runtime = await createRuntime();
  requireRuntimeApi(runtime);
  const native = nativeProvider("native", [{ id: "account", name: "Account" }]);
  runtime.registerNativeProvider(native);
  assert.equal(runtime.getProvider("native"), native);
  runtime.registerProvider("native", { baseUrl: "https://overlay.test/v1" });
  assert.equal(runtime.getModel("native", "account").baseUrl, "https://overlay.test/v1");

  assert.throws(
    () => runtime.registerProvider("native", { models: [{ name: "broken" }] }),
    /model id/,
  );
  assert.equal(runtime.getModel("native", "account").id, "account");
  assert.equal(runtime.getRegisteredNativeProvider("native").id, "native");

  runtime.unregisterProvider("native");
  assert.equal(runtime.getProvider("native"), undefined);
  assert.equal(runtime.getRegisteredNativeProvider("native"), undefined);
  assert.equal(runtime.getModel("native", "account"), undefined);
  assert.deepEqual(runtime.getRegisteredProviderIds(), []);
});

test("deferred methods pass through overlays with resolved auth and transformed headers", async () => {
  const runtime = await createRuntime({
    providers: { "extension-native-deferred": { baseUrl: "https://overlay.test/v1" } },
  });
  requireRuntimeApi(runtime);
  let fetchedBaseUrl;
  let fetchedOptions;
  let cancelledId;
  let cancelledOptions;
  const nativeModel = {
    id: "native-deferred", name: "native-deferred", api: "openai-completions",
    provider: "extension-native-deferred", baseUrl: "https://native.test/v1",
  };
  runtime.registerNativeProvider({
    id: "extension-native-deferred",
    name: "Extension Native Deferred",
    auth: { apiKey: { name: "Native key", resolve: async () => ({ auth: { apiKey: "key" }, source: "native" }) } },
    getModels: () => [nativeModel],
    stream: () => { throw new Error("unused"); },
    streamSimple: () => { throw new Error("unused"); },
    fetchDeferred: (requestModel, _handle, options) => {
      fetchedBaseUrl = requestModel.baseUrl;
      fetchedOptions = options;
      const message = {
        role: "assistant", content: [], api: requestModel.api, provider: requestModel.provider,
        model: requestModel.id, stopReason: "stop", timestamp: 0,
      };
      return {
        async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
        result: async () => message,
      };
    },
    cancelDeferred: async (_requestModel, handle, options) => {
      cancelledId = handle.id;
      cancelledOptions = options;
    },
  });

  const composedModel = runtime.getModel("extension-native-deferred", nativeModel.id);
  assert.equal(composedModel.baseUrl, "https://overlay.test/v1");
  await runtime.fetchDeferred(composedModel, {
    provider: "extension-native-deferred", modelId: nativeModel.id, api: nativeModel.api, id: "fetch-id",
  }, {
    wait: 25,
    headers: { "X-Fetch": "fetch" },
    transformHeaders: headers => ({ ...headers, "X-Transformed": "fetch" }),
  });
  await runtime.cancelDeferred(composedModel, {
    provider: "extension-native-deferred", modelId: nativeModel.id, api: nativeModel.api, id: "cancel-id",
  }, {
    timeoutMs: 100,
    transformHeaders: headers => ({ ...headers, "X-Transformed": "cancel" }),
  });

  assert.equal(fetchedBaseUrl, "https://overlay.test/v1");
  assert.equal(fetchedOptions.apiKey, "key");
  assert.equal(fetchedOptions.wait, 25);
  assert.equal(fetchedOptions.headers["X-Fetch"], "fetch");
  assert.equal(fetchedOptions.headers["X-Transformed"], "fetch");
  assert.equal(cancelledId, "cancel-id");
  assert.equal(cancelledOptions.apiKey, "key");
  assert.equal(cancelledOptions.timeoutMs, 100);
  assert.equal(cancelledOptions.headers["X-Transformed"], "cancel");
});

test("image-only and getModelsOfType providers can register without chat stream", async () => {
  const runtime = await createRuntime();
  requireRuntimeApi(runtime);
  runtime.registerNativeProvider({
    id: "painter",
    getModelsOfType: type => type === "image"
      ? [{ id: "pic", type: "image", api: "local-image", baseUrl: "https://images.test/v1" }]
      : [],
    generateImages: async () => ({ stopReason: "stop" }),
  });
  runtime.registerProvider("scorer", {
    models: [{ id: "grade", type: "classifier", api: "local-score", baseUrl: "https://score.test/v1" }],
    classifiers: { "local-score": { classify: async () => ({}) } },
  });
  runtime.registerNativeProvider({
    id: "typed",
    getModelsOfType: type => type === "chat"
      ? [{ id: "chat", name: "Chat", api: "memory", baseUrl: "https://typed.test/v1" }]
      : [],
    stream: memoryStream([]),
    streamSimple: memoryStream([]),
    auth: { apiKey: { name: "typed", resolve: async () => ({ auth: {}, source: "typed" }) } },
  });

  assert.equal(runtime.getRegisteredNativeProvider("painter").id, "painter");
  assert.ok(runtime.getRegisteredProviderIds().includes("painter"));
  assert.ok(runtime.getRegisteredProviderIds().includes("scorer"));
  assert.equal(runtime.getModel("typed", "chat").id, "chat");
  assert.equal(runtime.getModel("painter", "pic"), undefined);
});

test("named config registration still streams and stays offline", async () => {
  const runtime = await createRuntime();
  requireRuntimeApi(runtime);
  const calls = [];
  runtime.registerProvider("local", {
    api: "memory",
    apiKey: "local-key",
    models: [{ id: "chat", name: "Chat", maxTokens: 32 }],
    streamSimple: memoryStream(calls),
  });
  const message = await runtime.completeSimple(runtime.getModel("local", "chat"), { messages: [] });
  assert.equal(message.stopReason, "stop");
  assert.equal(calls[0].options.apiKey, "local-key");
  await assert.rejects(() => ModelRuntime.create({ modelsPath: "models.json" }), /absolute/);
  await assert.rejects(() => ModelRuntime.create({ allowModelNetwork: true }), /Network model discovery/);
});
