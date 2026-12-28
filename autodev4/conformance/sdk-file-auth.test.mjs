import assert from "node:assert/strict";
import * as fs from "node:fs";
import {
  existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, renameSync, rmSync, symlinkSync, unlinkSync,
  writeFileSync,
} from "node:fs";
import path, { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsAuthStorage, JsConfigValues, JsFileAuthBackend } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof JsFileAuthBackend !== "function" || typeof JsAuthStorage !== "function") {
  throw new Error("Compiled Kotlin JsFileAuthBackend is required");
}

const workspace = fileURLToPath(new URL("../../build/sdk-file-auth-tests", import.meta.url));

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

function writeJson(file, data) {
  writeFileSync(file, JSON.stringify(data));
}

function openStore(authPath, lockfile, configValues = new JsConfigValues()) {
  return new JsAuthStorage(new JsFileAuthBackend(authPath, host(lockfile)), configValues, authPath);
}

function atomicRewrite(file, data) {
  const next = `${file}.next`;
  writeJson(next, data);
  renameSync(next, file);
}

function delay(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

async function waitFor(predicate, label) {
  const start = Date.now();
  while (!predicate()) {
    if (Date.now() - start > 2000) throw new Error(label);
    await delay(10);
  }
}

test("explicit absolute json path reads and writes the backing file", t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, host(lockfile));
  const current = backend.withLock(text => ({ result: text }));
  assert.deepEqual(JSON.parse(current), { anthropic: { type: "api_key", key: "stored" } });
  backend.withLock(() => ({ result: undefined, next: JSON.stringify({ openai: { type: "api_key", key: "next" } }) }));
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { openai: { type: "api_key", key: "next" } });
  assert.equal(lockfile.calls.every(file => file === realpathSync(authPath)), true);
});

test("alias to an existing json file shares the resolved lock and writes the real file", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  const aliasPath = join(dir, "alias.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  symlinkSync(authPath, aliasPath);
  const resolved = realpathSync(authPath);
  const lockfile = localLock();
  const release = lockfile.lockSync(resolved);
  const alias = new JsFileAuthBackend(aliasPath, host(lockfile));
  const real = new JsFileAuthBackend(authPath, host(lockfile));
  const update = async () => ({ result: undefined, next: JSON.stringify({ openai: { type: "api_key", key: "alias" } }) });
  const before = lockfile.calls.length;
  const pending = alias.withLockAsync(update);
  await waitFor(() => lockfile.calls.slice(before).includes(resolved), "alias lock did not use the resolved path");
  assert.equal(lockfile.held.has(resolved), true);
  assert.throws(() => real.withLock(() => ({ result: undefined })), error => error.code === "ELOCKED");
  release();
  await pending;
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { openai: { type: "api_key", key: "alias" } });
  assert.equal(readFileSync(aliasPath, "utf8"), readFileSync(authPath, "utf8"));
});

test("two backends on the same json file share revision identity through resolved stats", t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  const aliasPath = join(dir, "alias.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "one" } });
  symlinkSync(authPath, aliasPath);
  const lockfile = localLock();
  const first = new JsFileAuthBackend(authPath, host(lockfile));
  const second = new JsFileAuthBackend(aliasPath, host(lockfile));
  first.withLock(() => ({ result: undefined, next: JSON.stringify({ anthropic: { type: "api_key", key: "two" } }) }));
  const seen = second.withLock(text => ({ result: text }));
  assert.deepEqual(JSON.parse(seen), { anthropic: { type: "api_key", key: "two" } });
  const before = fs.statSync(realpathSync(authPath), { bigint: true });
  writeJson(authPath, { anthropic: { type: "api_key", key: "three-longer" } });
  const after = fs.statSync(realpathSync(aliasPath), { bigint: true });
  assert.equal(before.ino, after.ino);
  assert.notEqual(String(before.size), String(after.size));
  assert.deepEqual(JSON.parse(first.withLock(text => ({ result: text }))), {
    anthropic: { type: "api_key", key: "three-longer" },
  });
});

test("rejects a json alias that resolves to a non-json file", t => {
  const dir = tempDir(t);
  const secretPath = join(dir, "secret.env");
  const aliasPath = join(dir, "alias.json");
  writeFileSync(secretPath, "TOKEN=synthetic\n");
  symlinkSync(secretPath, aliasPath);
  const lockfile = localLock();
  assert.throws(() => new JsFileAuthBackend(aliasPath, host(lockfile)), /JSON/);
  assert.equal(readFileSync(secretPath, "utf8"), "TOKEN=synthetic\n");
  assert.deepEqual(lockfile.calls, []);
});

test("rejects a dangling json symlink and does not create the missing target", t => {
  const dir = tempDir(t);
  const aliasPath = join(dir, "dangling.json");
  const missingPath = join(dir, "missing.json");
  symlinkSync(missingPath, aliasPath);
  const lockfile = localLock();
  assert.throws(() => new JsFileAuthBackend(aliasPath, host(lockfile)));
  assert.equal(existsSync(missingPath), false);
  assert.deepEqual(lockfile.calls, []);
});

test("rejects replacement to another file or env while waiting for the resolved lock", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  const otherPath = join(dir, "other.json");
  const secretPath = join(dir, "secret.env");
  const aliasPath = join(dir, "alias.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  writeJson(otherPath, { stolen: true });
  writeFileSync(secretPath, "TOKEN=synthetic\n");
  symlinkSync(authPath, aliasPath);
  const resolved = realpathSync(authPath);
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(aliasPath, host(lockfile));

  const heldOther = lockfile.lockSync(resolved);
  const beforeOther = lockfile.calls.length;
  const pendingOther = backend.withLockAsync(async () => ({
    result: undefined,
    next: JSON.stringify({ overwritten: true }),
  }));
  await waitFor(() => lockfile.calls.slice(beforeOther).includes(resolved), "alias did not wait on resolved lock");
  unlinkSync(aliasPath);
  symlinkSync(otherPath, aliasPath);
  // Concurrent calls must not rebind the first operation to a different target.
  assert.throws(() => backend.withLock(() => ({ result: null, next: "{}" })), /identity changed/);
  heldOther();
  await assert.rejects(pendingOther);
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { anthropic: { type: "api_key", key: "stored" } });
  assert.deepEqual(JSON.parse(readFileSync(otherPath, "utf8")), { stolen: true });

  unlinkSync(aliasPath);
  symlinkSync(authPath, aliasPath);
  const rebound = new JsFileAuthBackend(aliasPath, host(lockfile));
  const heldEnv = lockfile.lockSync(resolved);
  const beforeEnv = lockfile.calls.length;
  const pendingEnv = rebound.withLockAsync(async () => ({
    result: undefined,
    next: JSON.stringify({ overwritten: true }),
  }));
  await waitFor(() => lockfile.calls.slice(beforeEnv).includes(resolved), "alias did not retry resolved lock");
  unlinkSync(aliasPath);
  symlinkSync(secretPath, aliasPath);
  heldEnv();
  await assert.rejects(pendingEnv);
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { anthropic: { type: "api_key", key: "stored" } });
  assert.equal(readFileSync(secretPath, "utf8"), "TOKEN=synthetic\n");
});

test("aborts while waiting for a held resolved lock without running the mutation later", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  const aliasPath = join(dir, "alias.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  symlinkSync(authPath, aliasPath);
  const resolved = realpathSync(authPath);
  const lockfile = localLock();
  const release = lockfile.lockSync(resolved);
  const backend = new JsFileAuthBackend(aliasPath, host(lockfile));
  const controller = new AbortController();
  let ran = false;
  const before = lockfile.calls.length;
  const pending = backend.withLockAsync(async () => {
    ran = true;
    return { result: undefined, next: JSON.stringify({}) };
  }, { signal: controller.signal });
  await waitFor(() => lockfile.calls.slice(before).includes(resolved), "backend did not wait on the resolved lock");
  controller.abort();
  await assert.rejects(pending, error => error.name === "AbortError");
  release();
  await delay(150);
  assert.equal(ran, false);
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { anthropic: { type: "api_key", key: "stored" } });
});

test("pre-aborted file operations do not create the backing file", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, host(lockfile));
  const controller = new AbortController();
  controller.abort();
  let ran = false;
  await assert.rejects(
    () => backend.withLockAsync(async () => {
      ran = true;
      return { result: undefined, next: "{}" };
    }, { signal: controller.signal }),
    error => error.name === "AbortError",
  );
  assert.equal(ran, false);
  assert.equal(existsSync(authPath), false);
  assert.deepEqual(lockfile.calls, []);
});

test("rejects replacing the bound parent directory at the same path", async t => {
  const dir = tempDir(t);
  const live = join(dir, "live");
  mkdirSync(live);
  const authPath = join(live, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "original" } });
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, host(lockfile));
  assert.equal(backend.withLock(text => ({ result: JSON.parse(text).anthropic.key })), "original");
  renameSync(live, join(dir, "live-old"));
  mkdirSync(live);
  writeJson(authPath, { anthropic: { type: "api_key", key: "replaced" } });
  assert.throws(() => backend.withLock(text => ({ result: JSON.parse(text).anthropic.key })), /identity changed/);
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { anthropic: { type: "api_key", key: "replaced" } });
  assert.deepEqual(JSON.parse(readFileSync(join(dir, "live-old", "auth.json"), "utf8")), {
    anthropic: { type: "api_key", key: "original" },
  });
  const store = openStore(join(dir, "live-old", "auth.json"), localLock());
  renameSync(join(dir, "live-old"), join(dir, "live-bound"));
  mkdirSync(join(dir, "live-old"));
  writeJson(join(dir, "live-old", "auth.json"), { anthropic: { type: "api_key", key: "replaced-again" } });
  await assert.rejects(() => store.read("anthropic"), /identity changed/);
});

test("reads a rotated key after an atomic rewrite or delete-recreate in the same directory", t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "first" } });
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, host(lockfile));
  assert.equal(backend.withLock(text => ({ result: JSON.parse(text).anthropic.key })), "first");
  atomicRewrite(authPath, { anthropic: { type: "api_key", key: "rotated" } });
  assert.equal(backend.withLock(text => ({ result: JSON.parse(text).anthropic.key })), "rotated");
  unlinkSync(authPath);
  writeJson(authPath, { anthropic: { type: "api_key", key: "recreated" } });
  assert.equal(backend.withLock(text => ({ result: JSON.parse(text).anthropic.key })), "recreated");
});

test("rejects replacing the authorized file while waiting for the lock", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  const resolved = realpathSync(authPath);
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, host(lockfile));
  const held = lockfile.lockSync(resolved);
  const before = lockfile.calls.length;
  const pending = backend.withLockAsync(async () => ({
    result: undefined,
    next: JSON.stringify({ stolen: true }),
  }));
  await waitFor(() => lockfile.calls.slice(before).includes(resolved), "backend did not wait on the resolved lock");
  atomicRewrite(authPath, { anthropic: { type: "api_key", key: "swapped" } });
  held();
  await assert.rejects(pending, /identity changed/);
  assert.deepEqual(JSON.parse(readFileSync(authPath, "utf8")), { anthropic: { type: "api_key", key: "swapped" } });
});

test("binds a missing parent lazily and preabort does not create it", async t => {
  const dir = tempDir(t);
  const nested = join(dir, "nested");
  const authPath = join(nested, "auth.json");
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, host(lockfile));
  assert.equal(existsSync(nested), false);
  const controller = new AbortController();
  controller.abort();
  await assert.rejects(
    () => backend.withLockAsync(async () => ({ result: undefined, next: "{}" }), { signal: controller.signal }),
    error => error.name === "AbortError",
  );
  assert.equal(existsSync(nested), false);
  assert.equal(existsSync(authPath), false);
  backend.withLock(() => ({ result: undefined, next: JSON.stringify({ anthropic: { type: "api_key", key: "created" } }) }));
  assert.equal(JSON.parse(readFileSync(authPath, "utf8")).anthropic.key, "created");
  renameSync(nested, join(dir, "nested-old"));
  mkdirSync(nested);
  writeJson(authPath, { anthropic: { type: "api_key", key: "other-root" } });
  assert.throws(() => backend.withLock(() => ({ result: undefined })), /identity changed/);
  assert.equal(JSON.parse(readFileSync(authPath, "utf8")).anthropic.key, "other-root");
});

test("unsignaled file reads throw after a parent reroot instead of returning cached credentials", async t => {
  const dir = tempDir(t);
  const rootA = join(dir, "root-a");
  const rootB = join(dir, "root-b");
  const link = join(dir, "link");
  mkdirSync(rootA);
  mkdirSync(rootB);
  writeJson(join(rootA, "auth.json"), { anthropic: { type: "api_key", key: "from-a" } });
  writeJson(join(rootB, "auth.json"), { anthropic: { type: "api_key", key: "from-b" } });
  symlinkSync(rootA, link);
  const aliasPath = join(link, "auth.json");
  const shared = new JsConfigValues();
  const store = openStore(aliasPath, localLock(), shared);
  const peer = openStore(aliasPath, localLock(), shared);
  assert.equal((await store.read("anthropic")).key, "from-a");
  unlinkSync(link);
  symlinkSync(rootB, link);
  writeJson(join(rootA, "auth.json"), { anthropic: { type: "api_key", key: "from-a-updated" } });
  await assert.rejects(() => store.read("anthropic"), /identity changed/);
  await assert.rejects(() => store.list(), /identity changed/);
  assert.throws(() => store.reload(), /identity changed/);
  await assert.rejects(() => peer.read("anthropic"), /identity changed/);
  assert.equal(JSON.parse(readFileSync(join(rootA, "auth.json"), "utf8")).anthropic.key, "from-a-updated");
  assert.equal(JSON.parse(readFileSync(join(rootB, "auth.json"), "utf8")).anthropic.key, "from-b");
});

test("file storage keeps the last valid snapshot when auth text is malformed", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  const store = openStore(authPath, localLock());
  assert.equal((await store.read("anthropic")).key, "stored");
  writeFileSync(authPath, "{invalid-json");
  store.reload();
  assert.equal((await store.read("anthropic")).key, "stored");
  await assert.rejects(() => store.modify("openai", async () => ({ type: "api_key", key: "new" })));
  assert.equal(readFileSync(authPath, "utf8"), "{invalid-json");
});

test("file storage surfaces a write failure and leaves the previous credential readable", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "stored" } });
  let failWrite = false;
  const wrappedFs = {
    ...fs,
    writeFileSync(...args) {
      if (failWrite) throw new Error("write failed");
      return fs.writeFileSync(...args);
    },
  };
  const lockfile = localLock();
  const backend = new JsFileAuthBackend(authPath, { fs: wrappedFs, path, lockfile, platform: () => process.platform });
  const store = new JsAuthStorage(backend, new JsConfigValues(), authPath);
  assert.equal((await store.read("anthropic")).key, "stored");
  failWrite = true;
  await assert.rejects(
    () => store.modify("anthropic", async () => ({ type: "api_key", key: "next" })),
    error => error.message === "write failed",
  );
  failWrite = false;
  assert.equal(JSON.parse(readFileSync(authPath, "utf8")).anthropic.key, "stored");
  assert.equal((await store.read("anthropic")).key, "stored");
});

test("storage reads a rotated key after the bound file is rewritten in place", async t => {
  const dir = tempDir(t);
  const authPath = join(dir, "auth.json");
  writeJson(authPath, { anthropic: { type: "api_key", key: "old" } });
  const store = openStore(authPath, localLock());
  assert.equal((await store.read("anthropic")).key, "old");
  writeJson(authPath, { anthropic: { type: "api_key", key: "rotated" } });
  assert.equal((await store.read("anthropic")).key, "rotated");
  atomicRewrite(authPath, { anthropic: { type: "api_key", key: "atomic" } });
  assert.equal((await store.read("anthropic")).key, "atomic");
});
