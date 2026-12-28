import assert from "node:assert/strict";
import {
  chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, statSync, writeFileSync,
} from "node:fs";
import * as fs from "node:fs";
import path, { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { FileModelsStore, openFileModelsStore } from "../coding-agent/js/models-store.mjs";

if (typeof kotlin.JsFileModelsStore !== "function") {
  throw new Error("Compiled Kotlin JsFileModelsStore is required");
}

const { JsFileModelsStore, JsFileAuthBackend } = kotlin;
const workspace = fileURLToPath(new URL("../../build/sdk-models-store-tests", import.meta.url));

function localLock() {
  const held = new Set();
  const calls = [];
  function acquire(file) {
    calls.push(file);
    if (held.has(file)) {
      const error = new Error("locked");
      error.code = "ELOCKED";
      throw error;
    }
    held.add(file);
    return () => { held.delete(file); };
  }
  return {
    calls,
    held,
    lockSync: acquire,
    async lock(file) {
      const release = acquire(file);
      return async () => release();
    },
  };
}

function host(lockfile) {
  return { fs, path, lockfile, platform: () => process.platform };
}

function tempDir(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(workspace, "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function delay(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

function delayedLock() {
  let grantLock;
  const granted = new Promise(resolve => { grantLock = resolve; });
  let locks = 0;
  let releases = 0;
  return {
    get locks() { return locks; },
    get releases() { return releases; },
    grant() { grantLock(); },
    lockSync() { throw new Error("sync lock unused"); },
    async lock() {
      locks += 1;
      await granted;
      return async () => { releases += 1; };
    },
  };
}

async function waitFor(predicate, label) {
  const start = Date.now();
  while (!predicate()) {
    if (Date.now() - start > 2000) throw new Error(label);
    await delay(10);
  }
}

function model(provider, id) {
  return {
    id,
    name: id,
    api: "openai-completions",
    provider,
    baseUrl: "https://example.test/v1",
    reasoning: false,
    input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000,
    maxTokens: 100,
  };
}

test("requires an explicit absolute json path and injected lockfile or storage", t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  const lockfile = localLock();
  assert.throws(() => new FileModelsStore(), /path|JSON|lockfile|storage|options/i);
  assert.throws(() => new FileModelsStore(modelsPath), /lockfile|storage|options/i);
  assert.throws(() => new FileModelsStore("models-store.json", { lockfile }), /absolute|JSON/i);
  assert.equal(existsSync(modelsPath), false);
  assert.deepEqual(lockfile.calls, []);
});

test("persists provider catalogs without replacing unrelated providers", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  const lockfile = localLock();
  const store = new FileModelsStore(modelsPath, { lockfile });

  await store.write("one", { models: [model("one", "m1")], checkedAt: 100 });
  await store.write("two", { models: [model("two", "m2")], checkedAt: 200 });

  const reloaded = new FileModelsStore(modelsPath, { lockfile });
  assert.deepEqual((await reloaded.read("one"))?.models.map(entry => entry.id), ["m1"]);
  assert.equal((await reloaded.read("one"))?.checkedAt, 100);
  assert.deepEqual((await reloaded.read("two"))?.models.map(entry => entry.id), ["m2"]);

  await reloaded.delete("one");
  assert.equal(await reloaded.read("one"), undefined);
  assert.deepEqual((await reloaded.read("two"))?.models.map(entry => entry.id), ["m2"]);
});

test("preserves stored catalog fields and isolates returned clones", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  const lockfile = localLock();
  const store = openFileModelsStore(modelsPath, { lockfile });
  const entry = {
    models: [model("one", "m1")],
    checkedAt: 100,
    lastModified: 90,
    etag: "\"catalog-1\"",
    source: "https://example.test/catalog",
  };
  await store.write("one", entry);
  const stored = JSON.parse(readFileSync(modelsPath, "utf8"));
  assert.deepEqual(stored.one, entry);
  const read = await store.read("one");
  assert.deepEqual(read, entry);
  read.models[0].id = "mutated";
  read.etag = "changed";
  assert.deepEqual(await store.read("one"), entry);
});

test("reads a BOM-prefixed models file", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  writeFileSync(modelsPath, "\uFEFF" + JSON.stringify({ one: { models: [model("one", "bom")] } }));
  const store = new FileModelsStore(modelsPath, { lockfile: localLock() });
  assert.deepEqual((await store.read("one"))?.models.map(entry => entry.id), ["bom"]);
});

test("preserves the mode of an existing models file", { skip: process.platform === "win32" }, async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "managed-mode.json");
  writeFileSync(modelsPath, "{}");
  chmodSync(modelsPath, 0o660);
  const store = new FileModelsStore(modelsPath, { lockfile: localLock() });
  await store.write("one", { models: [model("one", "m1")], checkedAt: 100 });
  assert.equal(statSync(modelsPath).mode & 0o777, 0o660);
});

test("coalesces file reloads across concurrent readers and interleaved storage instances", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  writeFileSync(modelsPath, JSON.stringify({
    one: { models: [model("one", "old")] },
    two: { models: [model("two", "m2")] },
  }));
  const lockfile = localLock();
  const first = new FileModelsStore(modelsPath, { lockfile });
  const second = new FileModelsStore(modelsPath, { lockfile });

  const [one, two, missing] = await Promise.all([
    first.read("one", { signal: new AbortController().signal }),
    second.read("two", { signal: new AbortController().signal }),
    first.read("missing", { signal: new AbortController().signal }),
  ]);
  assert.deepEqual(one?.models.map(entry => entry.id), ["old"]);
  assert.deepEqual(two?.models.map(entry => entry.id), ["m2"]);
  assert.equal(missing, undefined);
  assert.equal(lockfile.calls.length, 1);

  assert.equal((await second.read("one"))?.models[0].id, "old");
  assert.equal(lockfile.calls.length, 1);

  const otherPath = join(dir, "other-models-store.json");
  writeFileSync(otherPath, "{}");
  const other = new FileModelsStore(otherPath, { lockfile });
  assert.equal(await other.read("one"), undefined);
  assert.equal(await other.read("one"), undefined);
  const third = new FileModelsStore(modelsPath, { lockfile });
  writeFileSync(modelsPath, JSON.stringify({ one: { models: [model("one", "newest-model")] } }));
  const [firstReload, thirdReload] = await Promise.all([first.read("one"), third.read("one")]);
  assert.equal(firstReload?.models[0].id, "newest-model");
  assert.equal(thirdReload?.models[0].id, "newest-model");
  assert.equal(lockfile.calls.length, 3);
});

test("keeps a coalesced reload alive while another reader is still waiting", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  writeFileSync(modelsPath, JSON.stringify({ one: { models: [model("one", "stored")] } }));
  let grantLock;
  const lockGranted = new Promise(resolve => { grantLock = resolve; });
  let locks = 0;
  let releases = 0;
  const lockfile = {
    lockSync() { throw new Error("sync lock unused"); },
    async lock() {
      locks += 1;
      await lockGranted;
      return async () => { releases += 1; };
    },
  };
  const store = new FileModelsStore(modelsPath, { lockfile });
  const firstController = new AbortController();
  const secondController = new AbortController();
  const first = store.read("one", { signal: firstController.signal });
  const second = store.read("one", { signal: secondController.signal });
  await waitFor(() => locks === 1, "coalesced reload did not request the lock");

  firstController.abort();
  await assert.rejects(first, error => error.name === "AbortError");
  grantLock();
  assert.equal((await second)?.models[0].id, "stored");
  assert.equal(locks, 1);
  assert.equal(releases, 1);
});

test("cancels a catalog write waiting for a held file lock without writing later", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  writeFileSync(modelsPath, JSON.stringify({ one: { models: [model("one", "existing")] } }));
  const lockfile = localLock();
  const store = new FileModelsStore(modelsPath, { lockfile });
  const release = lockfile.lockSync(realpathSync(modelsPath));
  const controller = new AbortController();
  const heldCalls = lockfile.calls.length;
  const pending = store.write("two", { models: [model("two", "cancelled")] }, { signal: controller.signal });

  await waitFor(() => lockfile.calls.length > heldCalls, "write did not wait on the held lock");
  controller.abort();
  await assert.rejects(pending, error => error.name === "AbortError");
  release();
  await delay(150);

  const stored = JSON.parse(readFileSync(modelsPath, "utf8"));
  assert.equal(stored.one != null, true);
  assert.equal(stored.two, undefined);
});

test("injects the same backend into two stores and the same lockfile into two file stores", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  writeFileSync(modelsPath, JSON.stringify({ one: { models: [model("one", "shared")] } }));
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(modelsPath, host(lockfile));
  const first = FileModelsStore.fromStorage(backend, modelsPath, { lockfile });
  const second = FileModelsStore.fromStorage(backend, modelsPath, { lockfile });
  const [one, again] = await Promise.all([first.read("one"), second.read("one")]);
  assert.equal(one?.models[0].id, "shared");
  assert.equal(again?.models[0].id, "shared");
  assert.equal(lockfile.calls.length, 1);

  const otherLock = localLock();
  const left = new FileModelsStore(modelsPath, { lockfile: otherLock });
  const right = new FileModelsStore(modelsPath, { lockfile: otherLock });
  await Promise.all([left.read("one"), right.read("one")]);
  assert.equal(otherLock.calls.length, 1);
});

test("does not share cached catalogs across different hosts for the same path key", async t => {
  const dir = tempDir(t);
  const pathKey = join(dir, "models-store.json");
  const pathA = join(dir, "a-models-store.json");
  const pathB = join(dir, "b-models-store.json");
  writeFileSync(pathA, JSON.stringify({ one: { models: [model("one", "from-a")] } }));
  writeFileSync(pathB, JSON.stringify({ one: { models: [model("one", "from-b")] } }));
  const hostA = host(localLock());
  const hostB = host(localLock());
  const first = new JsFileModelsStore(pathKey, {
    storage: new JsFileAuthBackend(pathA, hostA),
    host: hostA,
  });
  const second = new JsFileModelsStore(pathKey, {
    storage: new JsFileAuthBackend(pathB, hostB),
    host: hostB,
  });
  const [one, two] = await Promise.all([first.read("one"), second.read("one")]);
  assert.equal(one?.models[0].id, "from-a");
  assert.equal(two?.models[0].id, "from-b");
  assert.equal((await first.read("one"))?.models[0].id, "from-a");
  assert.equal((await second.read("one"))?.models[0].id, "from-b");
});

test("does not merge overlapping fromStorage reads that share a path key across backends", async t => {
  const dir = tempDir(t);
  const pathKey = join(dir, "shared-key.json");
  const pathC = join(dir, "backend-c.json");
  const pathD = join(dir, "backend-d.json");
  writeFileSync(pathC, JSON.stringify({ one: { models: [model("one", "from-c")] } }));
  writeFileSync(pathD, JSON.stringify({ one: { models: [model("one", "from-d")] } }));
  const lockfile = delayedLock();
  const backendHost = host(lockfile);
  const first = FileModelsStore.fromStorage(new JsFileAuthBackend(pathC, backendHost), pathKey, { lockfile });
  const second = FileModelsStore.fromStorage(new JsFileAuthBackend(pathD, backendHost), pathKey, { lockfile });
  const firstController = new AbortController();
  const pendingC = first.read("one", { signal: firstController.signal });
  const pendingD = second.read("one", { signal: new AbortController().signal });
  await waitFor(() => lockfile.locks >= 1, "cross-backend reload did not request a lock");
  await delay(20);
  firstController.abort();
  await assert.rejects(pendingC, error => error.name === "AbortError");
  lockfile.grant();
  assert.equal((await pendingD)?.models[0].id, "from-d");
  assert.equal((await first.read("one"))?.models[0].id, "from-c");
  assert.equal((await second.read("one"))?.models[0].id, "from-d");
  writeFileSync(pathD, JSON.stringify({ one: { models: [model("one", "from-d-fresh")] } }));
  assert.equal((await second.read("one"))?.models[0].id, "from-d-fresh");
  assert.equal((await first.read("one"))?.models[0].id, "from-c");
});

test("keeps concurrent reload coalescing for the same physical models file", async t => {
  const dir = tempDir(t);
  const modelsPath = join(dir, "models-store.json");
  writeFileSync(modelsPath, JSON.stringify({ one: { models: [model("one", "shared-file")] } }));
  const fileLock = delayedLock();
  const first = new FileModelsStore(modelsPath, { lockfile: fileLock });
  const second = new FileModelsStore(modelsPath, { lockfile: fileLock });
  const pendingFirst = first.read("one");
  const pendingSecond = second.read("one");
  await waitFor(() => fileLock.locks === 1, "same-file reload did not request the lock");
  await delay(20);
  assert.equal(fileLock.locks, 1);
  fileLock.grant();
  assert.equal((await pendingFirst)?.models[0].id, "shared-file");
  assert.equal((await pendingSecond)?.models[0].id, "shared-file");
  assert.equal(fileLock.locks, 1);

  const backendLock = delayedLock();
  const backend = new JsFileAuthBackend(modelsPath, host(backendLock));
  const left = FileModelsStore.fromStorage(backend, modelsPath, { lockfile: backendLock });
  const right = FileModelsStore.fromStorage(backend, modelsPath, { lockfile: backendLock });
  const pendingLeft = left.read("one");
  const pendingRight = right.read("one");
  await waitFor(() => backendLock.locks === 1, "same-backend reload did not request the lock");
  await delay(20);
  assert.equal(backendLock.locks, 1);
  backendLock.grant();
  assert.equal((await pendingLeft)?.models[0].id, "shared-file");
  assert.equal((await pendingRight)?.models[0].id, "shared-file");
  assert.equal(backendLock.locks, 1);
});
