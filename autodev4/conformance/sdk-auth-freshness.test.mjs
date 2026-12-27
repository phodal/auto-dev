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
