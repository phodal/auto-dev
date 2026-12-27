import assert from "node:assert/strict";
import { test } from "node:test";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime is required");
}

function memoryStore(initial = {}) {
  const data = { ...initial };
  return {
    data,
    async read(providerId) { return data[providerId]; },
    async list() {
      return Object.entries(data).map(([providerId, credential]) => ({ providerId, type: credential.type }));
    },
    async modify(providerId, update) {
      const next = await update(data[providerId]);
      if (next) data[providerId] = next;
      return data[providerId];
    },
    async delete(providerId) { delete data[providerId]; },
  };
}

function model(provider, id = "model") {
  return {
    id, name: id, api: "openai-completions", provider, baseUrl: "https://example.test/v1",
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 100,
  };
}

function nativeProvider(id, extras = {}) {
  return {
    id,
    auth: {
      apiKey: {
        name: "API key",
        check: extras.check ?? (async ({ credential }) => (credential ? { type: "api_key", source: "stored" } : undefined)),
        resolve: extras.resolve ?? (async ({ credential }) =>
          credential ? { auth: { apiKey: credential.key }, source: "stored" } : undefined),
      },
    },
    getModels: () => [model(id)],
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  };
}

function stallNextList(store) {
  const original = store.list.bind(store);
  let started;
  const startedPromise = new Promise(resolve => { started = resolve; });
  let release;
  let fail;
  const gate = new Promise((resolve, reject) => { release = resolve; fail = reject; });
  let stall = true;
  let calls = 0;
  store.list = async () => {
    const entries = await original();
    calls += 1;
    if (!stall) return entries;
    stall = false;
    started();
    await gate;
    return entries;
  };
  return {
    started: startedPromise,
    release,
    fail,
    calls: () => calls,
  };
}

async function waitFor(predicate, label) {
  const start = Date.now();
  while (!predicate()) {
    if (Date.now() - start > 2000) throw new Error(label);
    await new Promise(resolve => setTimeout(resolve, 10));
  }
}

test("a stalled availability refresh cannot restore deleted credentials", async t => {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerNativeProvider(nativeProvider("stale-provider"));
  runtime.registerNativeProvider(nativeProvider("current-provider"));
  await credentials.modify("stale-provider", async () => ({ type: "api_key", key: "stale-key" }));
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual(runtime.getProviderAuthStatus("stale-provider"), { configured: true, source: "stored" });

  const stalled = stallNextList(credentials);
  const staleRefresh = runtime.getAvailable();
  await stalled.started;
  await credentials.delete("stale-provider");
  await credentials.modify("current-provider", async () => ({ type: "api_key", key: "current-key" }));
  const recovery = runtime.refresh({ allowNetwork: false });
  await waitFor(() => stalled.calls() === 2, "recovery refresh did not list credentials");
  await recovery;
  assert.deepEqual(runtime.getProviderAuthStatus("stale-provider"), { configured: false });
  assert.deepEqual(runtime.getProviderAuthStatus("current-provider"), { configured: true, source: "stored" });

  stalled.release();
  await staleRefresh;
  assert.deepEqual(runtime.getProviderAuthStatus("stale-provider"), { configured: false });
  assert.deepEqual(runtime.getProviderAuthStatus("current-provider"), { configured: true, source: "stored" });
});

test("a stale availability failure cannot overwrite a newer successful refresh", async t => {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  const stalled = stallNextList(credentials);
  const staleRefresh = runtime.getAvailable();
  await stalled.started;
  const recovery = runtime.refresh({ allowNetwork: false });
  await waitFor(() => stalled.calls() === 2, "recovery refresh did not list credentials");
  await recovery;
  assert.equal(runtime.getError(), undefined);

  stalled.fail(new Error("stale credential list failure"));
  await assert.rejects(staleRefresh, /stale credential list failure/);
  assert.equal(runtime.getError(), undefined);
});

test("a stale availability success cannot clear a newer refresh error", async t => {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  const originalList = credentials.list.bind(credentials);
  const stalled = stallNextList(credentials);
  const staleRefresh = runtime.getAvailable();
  await stalled.started;

  credentials.list = async () => { throw new Error("current credential list failure"); };
  await assert.rejects(() => runtime.getAvailable(), /current credential list failure/);
  assert.match(String(runtime.getError()), /Availability refresh: current credential list failure/);
  credentials.list = originalList;

  stalled.release();
  await staleRefresh;
  assert.match(String(runtime.getError()), /Availability refresh: current credential list failure/);
});

test("a stale provider availability failure cannot overwrite a newer pass", async t => {
  const credentials = memoryStore({ scoped: { type: "api_key", key: "scoped-key" } });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  let stall = false;
  let started;
  const startedPromise = new Promise(resolve => { started = resolve; });
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  runtime.registerNativeProvider(nativeProvider("scoped", {
    check: async ({ credential }) => {
      if (!stall) return credential ? { type: "api_key", source: "stored" } : undefined;
      stall = false;
      started();
      await gate;
      throw new Error("stale provider availability failure");
    },
  }));
  await runtime.refresh({ allowNetwork: false, providers: ["scoped"] });
  stall = true;
  const staleRefresh = runtime.getAvailable("scoped");
  await startedPromise;
  await runtime.getAvailable();
  assert.equal(runtime.getError(), undefined);
  release();
  await assert.rejects(staleRefresh, /stale provider availability failure/);
  assert.equal(runtime.getError(), undefined);
});

function stallNextRead(store, providerId) {
  const original = store.read.bind(store);
  let started;
  const startedPromise = new Promise(resolve => { started = resolve; });
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  let stall = true;
  let calls = 0;
  store.read = async (id, options) => {
    const value = await original(id, options);
    if (id === providerId) calls += 1;
    if (!stall || id !== providerId) return value;
    stall = false;
    started();
    await gate;
    return value;
  };
  return { started: startedPromise, release, calls: () => calls };
}

function virtualAuto(provider = "alpha") {
  return {
    provider, id: "auto", name: "Auto",
    route() { throw new Error("unused"); },
  };
}

function availableIds(runtime, provider) {
  return runtime.getAvailableSnapshot()
    .filter(model => model.provider === provider)
    .map(model => model.id)
    .sort();
}

async function runtimeWithAlphaBeta(t) {
  const credentials = memoryStore({
    alpha: { type: "api_key", key: "alpha-key" },
    beta: { type: "api_key", key: "beta-key" },
  });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerNativeProvider(nativeProvider("alpha"));
  runtime.registerNativeProvider(nativeProvider("beta"));
  await runtime.refresh({ allowNetwork: false });
  return { credentials, runtime };
}

test("a stalled full refresh cannot drop a virtual model registered on a physical provider", async t => {
  const { credentials, runtime } = await runtimeWithAlphaBeta(t);
  const stalled = stallNextRead(credentials, "beta");
  const staleRefresh = runtime.getAvailable();
  await stalled.started;
  runtime.registerVirtualModel(virtualAuto());
  assert.deepEqual(availableIds(runtime, "alpha"), ["auto", "model"]);
  stalled.release();
  await staleRefresh;
  assert.deepEqual(availableIds(runtime, "alpha"), ["auto", "model"]);
});

test("a stalled full refresh cannot restore a virtual model removed from a physical provider", async t => {
  const { credentials, runtime } = await runtimeWithAlphaBeta(t);
  runtime.registerVirtualModel(virtualAuto());
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual(availableIds(runtime, "alpha"), ["auto", "model"]);
  const stalled = stallNextRead(credentials, "beta");
  const staleRefresh = runtime.getAvailable();
  await stalled.started;
  runtime.unregisterVirtualModel("alpha", "auto");
  assert.deepEqual(availableIds(runtime, "alpha"), ["model"]);
  stalled.release();
  await staleRefresh;
  assert.deepEqual(availableIds(runtime, "alpha"), ["model"]);
});

test("a stalled full refresh cannot undo a virtual model lease rollback", async t => {
  const { createAgentSession, SessionManager } = await import("../coding-agent/js/index.mjs");
  const { createExtensionResourceLoader } = await import("../coding-agent/js/extensions.mjs");
  const credentials = memoryStore({
    alpha: { type: "api_key", key: "alpha-key" },
    beta: { type: "api_key", key: "beta-key" },
  });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerNativeProvider(nativeProvider("alpha"));
  runtime.registerNativeProvider(nativeProvider("beta"));
  await runtime.refresh({ allowNetwork: false });
  let generation = 0;
  const loader = await createExtensionResourceLoader({
    cwd: process.cwd(),
    factories: [pi => {
      if (++generation === 1) pi.registerVirtualModel(virtualAuto());
    }],
  });
  t.after(() => loader.dispose());
  const { session } = await createAgentSession({
    cwd: process.cwd(), resourceLoader: loader, sessionManager: SessionManager.inMemory(process.cwd()),
    modelRuntime: runtime,
  });
  t.after(() => session.dispose());
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual(availableIds(runtime, "alpha"), ["auto", "model"]);
  const stalled = stallNextRead(credentials, "beta");
  const staleRefresh = runtime.getAvailable();
  await stalled.started;
  await session.reload();
  assert.equal(runtime.getModel("alpha", "auto"), undefined);
  assert.deepEqual(availableIds(runtime, "alpha"), ["model"]);
  stalled.release();
  await staleRefresh;
  assert.deepEqual(availableIds(runtime, "alpha"), ["model"]);
});

test("live availability re-queries a provider re-registered with credentials", async t => {
  const credentials = memoryStore({ live: { type: "api_key", key: "live-key" } });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerNativeProvider(nativeProvider("live"));
  await runtime.refresh({ allowNetwork: false });
  const stalled = stallNextRead(credentials, "live");
  const pending = runtime.getAvailable("live");
  await stalled.started;
  runtime.unregisterProvider("live");
  runtime.registerNativeProvider({
    ...nativeProvider("live"),
    getModels: () => [model("live", "fresh")],
  });
  stalled.release();
  const available = await pending;
  assert.deepEqual(available.map(entry => entry.id), ["fresh"]);
  assert.equal(available.some(entry => entry.id === "model"), false);
  assert.equal(stalled.calls() <= 4, true);

  const again = stallNextRead(credentials, "live");
  const pendingAll = runtime.getAllAvailable("live");
  await again.started;
  runtime.unregisterProvider("live");
  runtime.registerNativeProvider({
    ...nativeProvider("live"),
    getModels: () => [model("live", "later")],
    getAllModels: () => [model("live", "later")],
  });
  again.release();
  assert.deepEqual((await pendingAll).map(entry => entry.id), ["later"]);
  assert.equal(again.calls() <= 4, true);
});

test("live availability stays empty when a re-registered provider is unconfigured or gone", async t => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  const checking = Promise.withResolvers();
  const finish = Promise.withResolvers();
  runtime.registerNativeProvider(nativeProvider("retired", {
    check: async () => { checking.resolve(); await finish.promise; return { type: "api_key", source: "fixture" }; },
  }));
  const pending = runtime.getAvailable("retired");
  await checking.promise;
  runtime.unregisterProvider("retired");
  runtime.registerNativeProvider(nativeProvider("retired"));
  finish.resolve();
  assert.deepEqual(await pending, []);

  const gone = Promise.withResolvers();
  const release = Promise.withResolvers();
  runtime.registerNativeProvider(nativeProvider("gone", {
    check: async () => { gone.resolve(); await release.promise; return { type: "api_key", source: "fixture" }; },
  }));
  const missing = runtime.getAvailable("gone");
  await gone.promise;
  runtime.unregisterProvider("gone");
  release.resolve();
  assert.deepEqual(await missing, []);
});

test("an empty runtime API key falls back to the store without dropping the runtime flag", async t => {
  const credentials = memoryStore({ scoped: { type: "api_key", key: "store-key" } });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerNativeProvider(nativeProvider("scoped"));
  await runtime.refresh({ allowNetwork: false });
  await runtime.setRuntimeApiKey("scoped", "");
  assert.deepEqual(runtime.getProviderAuthStatus("scoped"), { configured: true, source: "runtime" });
  assert.equal((await runtime.getAuth("scoped")).auth.apiKey, "store-key");
  await runtime.removeRuntimeApiKey("scoped");
  assert.equal((await runtime.getAuth("scoped")).auth.apiKey, "store-key");
});
