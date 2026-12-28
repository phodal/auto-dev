import assert from "node:assert/strict";
import { test } from "node:test";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

function model(provider, id) {
  return {
    id, name: id, api: "memory", provider, baseUrl: "https://example.test/v1",
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 100,
  };
}

function mapStore(seed = {}) {
  const data = new Map(Object.entries(seed).map(([id, entry]) => [id, structuredClone(entry)]));
  const writes = [];
  return {
    data,
    writes,
    async read(providerId, options) {
      writes.push({ op: "read", providerId, signal: options?.signal });
      const entry = data.get(providerId);
      return entry === undefined ? undefined : entry;
    },
    async write(providerId, entry, options) {
      writes.push({ op: "write", providerId, entry, signal: options?.signal });
      data.set(providerId, entry);
    },
    async delete(providerId, options) {
      writes.push({ op: "delete", providerId, signal: options?.signal });
      data.delete(providerId);
    },
  };
}

function nativeProvider(id, extras = {}) {
  let models = extras.models ?? [];
  return {
    id,
    auth: {
      apiKey: {
        name: "API key",
        check: async () => ({ type: "api_key", source: "registered" }),
        resolve: async () => ({ auth: {}, source: "registered" }),
      },
    },
    getModels: extras.getModels ?? (() => models),
    refreshModels: extras.refreshModels,
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
    setModels(next) { models = next; },
  };
}

test("injected Map store keeps persist omitted, deletes null, and clones writes", async t => {
  const store = mapStore({
    dynamic: { models: [model("dynamic", "stored")], checkedAt: 1 },
  });
  const runtime = await ModelRuntime.create({ modelsStore: store, modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  const seen = [];
  let refreshSignal;
  const persist = { models: [model("dynamic", "fresh")], checkedAt: 2 };
  runtime.registerNativeProvider(nativeProvider("dynamic", {
    refreshModels: async context => {
      refreshSignal = context.signal;
      seen.push(context.stored?.models[0]?.id);
      context.stored.models[0].id = "mutated-stored";
      await context.publish({
        persist: null,
        update: () => { seen.push(store.data.has("dynamic") ? "kept" : "deleted"); },
      });
      await context.publish({
        update: () => { seen.push("ephemeral"); },
      });
      const published = await context.publish({ persist });
      persist.models[0].id = "mutated-persist";
      seen.push(published);
    },
  }));

  await runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  assert.deepEqual(seen, ["stored", "deleted", "ephemeral", true]);
  assert.equal(store.data.get("dynamic").models[0].id, "fresh");
  assert.notEqual(store.data.get("dynamic"), persist);
  assert.deepEqual(store.writes.map(entry => entry.op), ["read", "delete", "write"]);
  assert.equal(store.writes.every(entry => entry.providerId === "dynamic"), true);
  assert.equal(store.writes[2].entry.models[0].id, "fresh");
  assert.equal(store.writes.every(entry => entry.signal === refreshSignal), true);
  assert.equal((await store.read("dynamic")).models[0].id, "fresh");
  assert.equal(store.data.get("dynamic").models[0].id, "fresh");
});

test("same provider publications stay serial and recover after a failed write", async t => {
  const store = mapStore();
  let release;
  const blocked = new Promise(resolve => { release = resolve; });
  let writesStarted = 0;
  const originalWrite = store.write.bind(store);
  store.write = async (providerId, entry, options) => {
    writesStarted += 1;
    if (writesStarted === 1) await blocked;
    if (entry.models[0].id === "boom") throw new Error("write failed");
    return originalWrite(providerId, entry, options);
  };
  const runtime = await ModelRuntime.create({ modelsStore: store, modelsPath: null });
  t.after(() => runtime.dispose());
  const order = [];
  runtime.registerNativeProvider(nativeProvider("ordered", {
    refreshModels: async context => {
      const first = context.publish({ persist: { models: [model("ordered", "one")] } }).then(() => order.push("one"));
      const second = context.publish({ persist: { models: [model("ordered", "boom")] } }).then(
        () => order.push("boom-ok"),
        () => order.push("boom-fail"),
      );
      const third = context.publish({ persist: { models: [model("ordered", "three")] } }).then(() => order.push("three"));
      await Promise.all([first, second, third]);
    },
  }));
  const pending = runtime.refresh({ allowNetwork: false, providers: ["ordered"] });
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(writesStarted, 1);
  assert.deepEqual(store.writes.filter(entry => entry.op !== "read"), []);
  release();
  await pending;
  assert.deepEqual(order, ["one", "boom-fail", "three"]);
  assert.deepEqual(store.writes.filter(entry => entry.op === "write").map(entry => entry.entry.models[0].id), ["one", "three"]);
  assert.equal(store.data.get("ordered").models[0].id, "three");
});

test("different providers publish together", async t => {
  const store = mapStore();
  const marks = { one: false, two: false };
  let release;
  const both = new Promise(resolve => { release = resolve; });
  store.write = async (providerId, entry) => {
    marks[providerId] = true;
    await both;
    store.writes.push({ op: "write", providerId, entry });
    store.data.set(providerId, entry);
  };
  const runtime = await ModelRuntime.create({ modelsStore: store, modelsPath: null });
  t.after(() => runtime.dispose());
  for (const id of ["one", "two"]) {
    runtime.registerNativeProvider(nativeProvider(id, {
      refreshModels: async context => {
        await context.publish({ persist: { models: [model(id, id)] } });
      },
    }));
  }
  const pending = runtime.refresh({ allowNetwork: false });
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(marks.one && marks.two, true);
  release();
  await pending;
  assert.deepEqual(store.writes.filter(entry => entry.op === "write").map(entry => entry.providerId).sort(), ["one", "two"]);
});

test("cancelled or superseded publication skips update and keeps the newer write", async t => {
  const store = mapStore();
  const runtime = await ModelRuntime.create({ modelsStore: store, modelsPath: null });
  t.after(() => runtime.dispose());
  let state = "initial";
  let calls = 0;
  let markFirst;
  let finishFirst;
  const firstStarted = new Promise(resolve => { markFirst = resolve; });
  const firstBlocked = new Promise(resolve => { finishFirst = resolve; });
  runtime.registerNativeProvider(nativeProvider("dynamic", {
    refreshModels: async context => {
      calls += 1;
      const current = calls;
      if (current === 1) {
        markFirst();
        await firstBlocked;
      }
      const value = `generation-${current}`;
      await context.publish({
        persist: { models: [model("dynamic", value)] },
        update: () => { state = value; },
      });
    },
  }));

  const first = runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  await firstStarted;
  const second = runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  await second;
  finishFirst();
  await first;
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(state, "generation-2");
  assert.equal(store.data.get("dynamic").models[0].id, "generation-2");
  assert.deepEqual(store.writes.filter(entry => entry.op === "write").map(entry => entry.entry.models[0].id), ["generation-2"]);

  let markWrite;
  let finishWrite;
  const writeStarted = new Promise(resolve => { markWrite = resolve; });
  const writeBlocked = new Promise(resolve => { finishWrite = resolve; });
  store.write = async (providerId, entry, options) => {
    markWrite();
    await writeBlocked;
    store.writes.push({ op: "write", providerId, entry, signal: options?.signal });
    store.data.set(providerId, entry);
  };
  let updated = false;
  runtime.registerNativeProvider(nativeProvider("delayed", {
    refreshModels: async context => {
      await context.publish({
        persist: { models: [model("delayed", "late")] },
        update: () => { updated = true; },
      });
    },
  }));
  const controller = new AbortController();
  const refresh = runtime.refresh({ allowNetwork: false, providers: ["delayed"], signal: controller.signal });
  await writeStarted;
  controller.abort();
  finishWrite();
  assert.equal((await refresh).aborted, true);
  assert.equal(updated, false);
});

test("replaced, unregistered and disposed providers cannot commit a late publication", async t => {
  const store = mapStore();
  const runtime = await ModelRuntime.create({ modelsStore: store, modelsPath: null });
  t.after(() => runtime.dispose());

  async function blockedProvider(id) {
    let markStarted;
    let finish;
    const started = new Promise(resolve => { markStarted = resolve; });
    const blocked = new Promise(resolve => { finish = resolve; });
    let updated = false;
    const provider = nativeProvider(id, {
      refreshModels: async context => {
        markStarted();
        await blocked;
        await context.publish({
          persist: { models: [model(id, "late")] },
          update: () => { updated = true; },
        });
      },
    });
    return { provider, started, finish: () => finish(), updated: () => updated };
  }

  const replaced = await blockedProvider("replace");
  runtime.registerNativeProvider(replaced.provider);
  const replaceRefresh = runtime.refresh({ allowNetwork: false, providers: ["replace"] });
  await replaced.started;
  runtime.registerNativeProvider(nativeProvider("replace"));
  replaced.finish();
  await replaceRefresh;
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(replaced.updated(), false);
  assert.equal(store.data.has("replace"), false);

  const removed = await blockedProvider("gone");
  runtime.registerNativeProvider(removed.provider);
  const removeRefresh = runtime.refresh({ allowNetwork: false, providers: ["gone"] });
  await removed.started;
  runtime.unregisterProvider("gone");
  removed.finish();
  await removeRefresh;
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(removed.updated(), false);
  assert.equal(store.data.has("gone"), false);

  const disposed = await blockedProvider("retire");
  runtime.registerNativeProvider(disposed.provider);
  const disposeRefresh = runtime.refresh({ allowNetwork: false, providers: ["retire"] });
  await disposed.started;
  await runtime.dispose();
  disposed.finish();
  await disposeRefresh;
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(disposed.updated(), false);
  assert.deepEqual(store.writes.filter(entry => entry.providerId === "retire").map(entry => entry.op), ["read"]);
});

test("refresh-only array results leave the injected Map store untouched", async t => {
  const store = mapStore();
  const runtime = await ModelRuntime.create({ modelsStore: store, modelsPath: null });
  t.after(() => runtime.dispose());
  runtime.registerProvider("lazy", {
    api: "memory", apiKey: "fixture", refreshModels: async () => [model("lazy", "live")],
  });
  await runtime.refresh({ allowNetwork: false, providers: ["lazy"] });
  assert.deepEqual(runtime.getModels("lazy").map(entry => entry.id), ["live"]);
  assert.deepEqual(store.writes.filter(entry => entry.op !== "read"), []);
  assert.equal(store.data.size, 0);
});

test("disk model store paths stay rejected", async () => {
  await assert.rejects(
    () => ModelRuntime.create({ modelsStorePath: "/tmp/models-store.json", modelsPath: null }),
    /Disk model store is not supported/,
  );
});
