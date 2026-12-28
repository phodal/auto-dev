import assert from "node:assert/strict";
import { test } from "node:test";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { findInitialModel } from "../coding-agent/js/model-resolver.mjs";

if (typeof JsModelRuntime !== "function") throw new Error("Compiled Kotlin ModelRuntime is required");

function chat(provider, id) {
  return {
    id, name: id, api: "memory", provider, baseUrl: "https://chat.test/v1",
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 32,
  };
}

function memoryStore(seed = {}) {
  const data = new Map(Object.entries(seed));
  return {
    data,
    async read(providerId) { return data.get(providerId); },
    async list() {
      return [...data.entries()].map(([providerId, credential]) => ({ providerId, type: credential.type }));
    },
    async modify(providerId, update) {
      const next = await update(data.get(providerId));
      if (next === undefined) data.delete(providerId);
      else data.set(providerId, next);
      return next;
    },
    async delete(providerId) { data.delete(providerId); },
  };
}

function nativeProvider(id, models, extras = {}) {
  return {
    id,
    auth: extras.auth ?? {
      apiKey: {
        name: id,
        check: extras.check ?? (async () => ({ type: "api_key", source: "test" })),
        resolve: async () => ({ auth: {}, source: "test" }),
      },
    },
    getModels: () => models.map(model => chat(id, model)),
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
    filterModels: extras.filterModels,
    refreshModels: extras.refreshModels,
  };
}

function watchRefresh(runtime) {
  const calls = [];
  const original = runtime.refresh.bind(runtime);
  runtime.refresh = options => {
    const pending = original(options);
    calls.push({ options: options ?? {}, pending });
    return pending;
  };
  return { calls, original };
}

test("successful registration starts offline refresh through the public runtime", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  const { calls } = watchRefresh(runtime);
  runtime.registerProvider("overlay", {
    api: "memory", apiKey: "fixture", models: [chat("overlay", "one")],
    getDefaultModelId: () => "one",
  });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].options.allowNetwork, false);
  await calls[0].pending;
  runtime.registerNativeProvider(nativeProvider("native", ["account"]));
  assert.equal(calls.length, 2);
  assert.equal(calls[1].options.allowNetwork, false);
  await calls[1].pending;
  await runtime.dispose();
});

test("registration refresh restores the credential-filtered snapshot and recommendation", async () => {
  const credentials = memoryStore({
    account: { type: "api_key", key: "limited" },
  });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider(nativeProvider("account", ["first", "second"], {
    filterModels: (models, credential) =>
      credential?.key === "limited" ? models.filter(model => model.id === "second") : models,
  }));
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual(
    runtime.getAvailableSnapshot().filter(model => model.provider === "account").map(model => model.id),
    ["second"],
  );

  const { calls, original } = watchRefresh(runtime);
  runtime.registerProvider("account", { getDefaultModelId: () => "second" });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].options.allowNetwork, false);
  const overlay = runtime.getProvider("account");
  assert.equal(overlay.getDefaultModelId(), "second");
  const snapshot = runtime.getAvailableSnapshot.bind(runtime);
  runtime.getAvailableSnapshot = () => snapshot().filter(model => model.provider === "account");
  let availability = 0;
  const getAvailable = runtime.getAvailable.bind(runtime);
  runtime.getAvailable = async (...args) => {
    availability += 1;
    return getAvailable(...args);
  };
  const selected = await findInitialModel({ modelRuntime: runtime, scopedModels: [], isContinuing: false });
  await calls[0].pending;
  assert.equal(runtime.getProvider("account").getDefaultModelId(), "second");
  assert.notEqual(runtime.getProvider("account"), overlay);
  assert.equal(selected.model?.id, "second");
  assert.equal(availability, 0);
  assert.deepEqual(snapshot().filter(model => model.provider === "account").map(model => model.id), ["second"]);
  await original({ allowNetwork: false });
  await runtime.dispose();
});

test("failed registration does not refresh and keeps the previous snapshot", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  runtime.registerProvider("demo", {
    api: "memory", apiKey: "fixture", models: [chat("demo", "kept")],
  });
  await runtime.refresh({ allowNetwork: false });
  const { calls } = watchRefresh(runtime);
  assert.throws(() => runtime.registerProvider("demo", {
    models: [{ name: "broken" }],
  }), /model id/);
  assert.equal(calls.length, 0);
  assert.equal(runtime.getModel("demo", "kept")?.id, "kept");
  assert.equal(runtime.getModel("demo", "broken"), undefined);
  assert.deepEqual(
    runtime.getAvailableSnapshot().filter(model => model.provider === "demo").map(model => model.id),
    ["kept"],
  );
  await runtime.dispose();
});

test("a later registration is not overwritten by an earlier refresh", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  let release;
  const blocked = new Promise(resolve => { release = resolve; });
  let started = false;
  let block = false;
  runtime.registerNativeProvider(nativeProvider("race", ["old"], {
    refreshModels: async () => {
      if (!block) return [chat("race", "old")];
      started = true;
      await blocked;
      return [chat("race", "stale")];
    },
  }));
  await runtime.refresh({ allowNetwork: false });
  block = true;
  const { calls } = watchRefresh(runtime);
  runtime.registerProvider("race", { getDefaultModelId: () => "old" });
  const deadline = Date.now() + 1000;
  while (!started && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(started, true);
  runtime.registerProvider("race", {
    api: "memory",
    models: [chat("race", "fresh")],
    getDefaultModelId: () => "fresh",
  });
  release();
  await Promise.all(calls.map(call => call.pending));
  await runtime.refresh({ allowNetwork: false });
  assert.equal(runtime.getProvider("race").getDefaultModelId(), "fresh");
  assert.equal(runtime.getModel("race", "fresh")?.id, "fresh");
  await runtime.dispose();
});

test("registration refresh drops revoked credentials and stays offline", async () => {
  const credentials = memoryStore({
    gated: {
      type: "oauth", access: "token", refresh: "refresh", expires: Date.now() - 1,
    },
  });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider({
    id: "gated",
    auth: {
      oauth: {
        name: "gated",
        isSubscription: true,
        login: async () => { throw new Error("offline"); },
        refresh: async () => { throw new Error("network refresh is forbidden"); },
      },
    },
    getModels: () => [chat("gated", "live")],
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  });
  await runtime.refresh({ allowNetwork: false });
  const { calls } = watchRefresh(runtime);
  runtime.registerProvider("gated", { getDefaultModelId: () => "live" });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].options.allowNetwork, false);
  await calls[0].pending;

  await credentials.delete("gated");
  runtime.registerProvider("gated", { getDefaultModelId: () => "live" });
  await calls.at(-1).pending;
  await runtime.refresh({ allowNetwork: false });
  assert.equal(runtime.hasConfiguredAuth("gated"), false);
  assert.equal(runtime.getAvailableSnapshot().some(model => model.provider === "gated"), false);
  await runtime.dispose();
});
