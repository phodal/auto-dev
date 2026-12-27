import assert from "node:assert/strict";
import { test } from "node:test";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

function memoryStream(onRequest) {
  return (model, context, options) => {
    onRequest?.({ model, context, options });
    const message = {
      role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [{ type: "text", text: "ok" }], stopReason: "stop", timestamp: 1,
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

function nativeProvider(id, models, onRequest) {
  const streamSimple = memoryStream(onRequest);
  return {
    id,
    auth: { apiKey: { name: id, resolve: async () => ({ auth: {} }) } },
    getModels: () => models.map(model => ({ api: "memory", provider: id, input: ["text"], ...model })),
    stream: streamSimple,
    streamSimple,
  };
}

async function runtimeWithCatalog() {
  const seen = [];
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider(nativeProvider("alpha", [
    { id: "small", name: "Small", contextWindow: 1000, maxTokens: 100, reasoning: false },
    { id: "large", name: "Large", contextWindow: 50000, maxTokens: 5000, reasoning: true,
      thinkingLevelMap: { off: "off", high: "high" } },
  ], request => seen.push(request)));
  runtime.registerVirtualModel({
    provider: "router",
    id: "auto",
    name: "Auto",
    thinkingLevels: ["low", "high"],
    route(request) {
      const target = runtime.getModel("alpha", request.thinkingLevel === "high" ? "large" : "small");
      return { model: target, thinkingLevel: "high" };
    },
  });
  await runtime.refresh({ allowNetwork: false });
  return { runtime, seen, virtual: runtime.getModel("router", "auto") };
}

test("create stays offline and rejects relative paths and implicit network catalogs", async () => {
  const runtime = await ModelRuntime.create({});
  assert.deepEqual(runtime.getModels(), []);
  await assert.rejects(() => ModelRuntime.create({ modelsPath: "models.json" }), /absolute/);
  await assert.rejects(() => ModelRuntime.create({ allowModelNetwork: true }), /Network model discovery/);
  await assert.rejects(() => runtime.refresh({ allowNetwork: true }), /Network model refresh/);
  await assert.rejects(() => runtime.login("alpha", "api_key", {}), /login is not supported/);
});

test("virtual streamSimple routes, caps maxTokens and strips foreign credentials", async () => {
  const { runtime, seen, virtual } = await runtimeWithCatalog();
  assert.equal(virtual.api, "pi-virtual");
  assert.deepEqual(runtime.getModels("alpha").map(model => model.id), ["small", "large"]);
  assert.deepEqual((await runtime.getAvailable()).map(model => model.id), ["small", "large", "auto"]);

  const context = { messages: [{ role: "user", content: "hi", timestamp: 1 }] };
  const routed = await runtime.completeSimple(virtual, context, {
    reasoning: "high", maxTokens: 20000, apiKey: "caller-key", headers: { "x-caller": "1" }, env: { TOKEN: "x" },
  });
  assert.equal(routed.provider, "alpha");
  assert.equal(routed.model, "large");
  assert.equal(seen[0].options.maxTokens, 5000);
  assert.equal(seen[0].options.apiKey, undefined);
  assert.equal(seen[0].options.headers, undefined);
  assert.equal(seen[0].options.env, undefined);

  runtime.registerVirtualModel({
    provider: "alpha", id: "auto", name: "Auto", thinkingLevels: ["high"],
    route: () => ({ model: runtime.getModel("alpha", "large"), thinkingLevel: "high" }),
  });
  await runtime.completeSimple(runtime.getModel("alpha", "auto"), context, {
    apiKey: "caller-key", headers: { "x-caller": "1" },
  });
  assert.equal(seen[1].options.apiKey, "caller-key");
  assert.equal(seen[1].options.headers["x-caller"], "1");
});

test("unrouted virtual stream fails and abort stops setup", async () => {
  const { runtime, virtual } = await runtimeWithCatalog();
  const failed = await runtime.complete(virtual, { messages: [{ role: "user", content: "hi", timestamp: 1 }] });
  assert.equal(failed.stopReason, "error");
  assert.match(failed.errorMessage, /must be routed before streaming/);

  const controller = new AbortController();
  controller.abort();
  const aborted = await runtime.completeSimple(runtime.getModel("alpha", "small"), {
    messages: [{ role: "user", content: "hi", timestamp: 1 }],
  }, { signal: controller.signal });
  assert.equal(aborted.stopReason, "aborted");
});

test("registerProvider config streams and unknown virtual targets stay rejected", async () => {
  const runtime = await ModelRuntime.create({});
  const seen = [];
  runtime.registerProvider("local", {
    api: "memory",
    apiKey: "local-key",
    models: [{ id: "chat", name: "Chat", maxTokens: 32 }],
    streamSimple: memoryStream(request => seen.push(request)),
  });
  runtime.registerVirtualModel({
    provider: "local", id: "auto", name: "Auto",
    route: () => ({ model: { provider: "local", id: "missing" }, thinkingLevel: "off" }),
  });
  assert.throws(() => runtime.registerVirtualModel({
    provider: "local", id: "chat", name: "Chat", route() {},
  }), /conflicts with a physical model/);
  await assert.rejects(
    () => runtime.resolveModel(runtime.getModel("local", "auto"), [], { reason: "user", thinkingLevel: "off" }),
    /not a physical model/,
  );
  const message = await runtime.completeSimple(runtime.getModel("local", "chat"), {
    messages: [{ role: "user", content: "hi", timestamp: 1 }],
  });
  assert.equal(message.stopReason, "stop");
  assert.equal(seen[0].options.apiKey, "local-key");
});
