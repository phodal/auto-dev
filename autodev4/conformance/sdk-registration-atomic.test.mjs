import assert from "node:assert/strict";
import { test } from "node:test";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") throw new Error("Compiled Kotlin ModelRuntime is required");

function streamOf(text) {
  return () => {
    const message = {
      role: "assistant", content: [{ type: "text", text }], stopReason: "stop", timestamp: 1,
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

function chat(provider, id) {
  return {
    id, name: id, api: "memory", provider, baseUrl: "https://chat.test/v1",
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 32,
  };
}

function image(provider, id) {
  return {
    type: "image", id, name: id, api: "test-images", provider,
    baseUrl: "https://images.test/v1", input: ["text"], output: ["image"],
  };
}

function native(id, extras = {}) {
  return {
    id,
    auth: { apiKey: { name: id, resolve: async () => ({ auth: {}, source: "test" }) } },
    getModels: extras.getModels ?? (() => [chat(id, "account")]),
    getAllModels: extras.getAllModels ?? (() => [chat(id, "account"), image(id, "pic")]),
    stream: extras.stream ?? streamOf("ok"),
    streamSimple: extras.streamSimple ?? streamOf("ok"),
    images: { "test-images": { generateImages: async () => ({ stopReason: "stop" }) } },
    filterModels: extras.filterModels,
    filterAllModels: extras.filterAllModels,
  };
}

async function assertNativeIntact(runtime, original) {
  assert.equal(runtime.getRegisteredNativeProvider("native"), original);
  assert.deepEqual(runtime.getAllModels("native").map(model => [model.type ?? "chat", model.id]), [
    ["chat", "account"], ["image", "pic"],
  ]);
  assert.deepEqual(runtime.getAvailableSnapshot().map(model => model.id), ["account"]);
  const message = await runtime.completeSimple(runtime.getModel("native", "account"), { messages: [] });
  assert.equal(message.stopReason, "stop");
  assert.equal(message.content[0].text, "ok");
  assert.equal((await runtime.refresh({ allowNetwork: false })).aborted, false);
}

test("failed native re-registration keeps original native, snapshot, stream and refresh", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  const original = native("native");
  runtime.registerNativeProvider(original);
  await runtime.refresh({ allowNetwork: false });

  assert.throws(() => runtime.registerNativeProvider({
    getModels: original.getModels, getAllModels: original.getAllModels,
    stream: streamOf("bad"), streamSimple: streamOf("bad"),
  }), /Provider id must not be empty/);
  await assertNativeIntact(runtime, original);

  assert.throws(() => runtime.registerNativeProvider(native("native", {
    getModels: () => [{ name: "broken", api: "memory", provider: "native" }],
    getAllModels: () => [{ name: "broken", api: "memory", provider: "native" }, image("native", "pic")],
    stream: streamOf("bad"), streamSimple: streamOf("bad"),
  })), /model id/);
  await assertNativeIntact(runtime, original);
  await runtime.dispose();
});

test("failed registerProvider keeps demo-model and image pic", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  runtime.registerProvider("demo-provider", {
    baseUrl: "https://provider.test/v1", apiKey: "test-key", api: "memory",
    models: [
      { id: "demo-model", name: "Demo Model", reasoning: false, input: ["text"],
        cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 128000, maxTokens: 4096 },
      image("demo-provider", "pic"),
    ],
    streamSimple: streamOf("ok"),
    images: { "test-images": { generateImages: async () => ({ stopReason: "stop" }) } },
  });
  assert.equal(runtime.getModel("demo-provider", "demo-model")?.id, "demo-model");
  assert.equal(runtime.getModelOfType("image", "demo-provider", "pic")?.id, "pic");

  assert.throws(() => runtime.registerProvider("demo-provider", {
    baseUrl: "https://provider.test/v2", apiKey: "test-key",
    models: [{
      id: "broken-model", name: "Broken Model", reasoning: false, input: ["text"],
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 128000, maxTokens: 4096,
    }],
  }), /no ["']?api["']? specified/);

  assert.equal(runtime.getModel("demo-provider", "demo-model")?.baseUrl, "https://provider.test/v1");
  assert.equal(runtime.getModelOfType("image", "demo-provider", "pic")?.id, "pic");
  assert.equal(runtime.getModel("demo-provider", "broken-model"), undefined);
  assert.equal((await runtime.refresh({ allowNetwork: false })).aborted, false);
  assert.equal(runtime.getModel("demo-provider", "demo-model")?.id, "demo-model");
  await runtime.dispose();
});

test("getAvailableOfType follows chat filters and prefers filterAllModels", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider(native("filter", {
    getModels: () => [chat("filter", "keep"), chat("filter", "drop"), chat("filter", "shared")],
    getAllModels: () => [
      chat("filter", "keep"), chat("filter", "drop"), chat("filter", "shared"),
      image("filter", "pic"), image("filter", "shared"),
    ],
    filterModels: models => models.filter(model => model.id === "keep"),
  }));
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual((await runtime.getAvailable("filter")).map(model => model.id), ["keep"]);
  assert.deepEqual((await runtime.getAvailableOfType("chat", "filter")).map(model => model.id), ["keep"]);
  assert.deepEqual((await runtime.getAvailableOfType("image", "filter")).map(model => model.id), ["pic", "shared"]);

  runtime.registerNativeProvider(native("all", {
    getModels: () => [chat("all", "keep"), chat("all", "drop")],
    getAllModels: () => [chat("all", "keep"), chat("all", "drop"), image("all", "pic"), image("all", "hide")],
    filterModels: models => models.filter(model => model.id === "keep"),
    filterAllModels: models => models.filter(model => model.id === "keep" || model.id === "pic"),
  }));
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual((await runtime.getAvailableOfType("chat", "all")).map(model => model.id), ["keep"]);
  assert.deepEqual((await runtime.getAvailableOfType("image", "all")).map(model => model.id), ["pic"]);
  await runtime.dispose();
});
