import assert from "node:assert/strict";
import * as fs from "node:fs";
import {
  existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, unlinkSync, writeFileSync,
} from "node:fs";
import path, { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsFileAuthBackend } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof JsFileAuthBackend !== "function") {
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
