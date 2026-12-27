import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import {
  AgentSessionRuntime, createAgentSessionFromServices, createAgentSessionServices,
} from "../coding-agent/js/runtime.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

const workspace = fileURLToPath(new URL("../../build/oauth-shutdown-tests", import.meta.url));
const providerId = "rotating-oauth";
const model = {
  id: "model", name: "Model", api: "openai-completions", provider: providerId,
  baseUrl: "https://example.test/v1", reasoning: false, input: ["text"],
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 1000, maxTokens: 100,
};

function settle() {
  return new Promise(resolve => setTimeout(resolve, 0));
}

function fileStore(authPath) {
  const load = () => JSON.parse(readFileSync(authPath, "utf8"));
  let chain = Promise.resolve();
  const wait = (previous, signal) => new Promise((resolve, reject) => {
    const onAbort = () => reject(signal.reason ?? new Error("aborted"));
    if (signal?.aborted) return onAbort();
    signal?.addEventListener("abort", onAbort, { once: true });
    previous.then(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, reject);
  });
  return {
    async read(id) { return load()[id]; },
    async list() {
      return Object.entries(load()).map(([id, credential]) => ({ providerId: id, type: credential.type }));
    },
    async modify(id, update, options) {
      const previous = chain;
      let release;
      chain = new Promise(resolve => { release = resolve; });
      try {
        await wait(previous, options?.signal);
        options?.signal?.throwIfAborted();
        const data = load();
        const next = await update(data[id]);
        options?.signal?.throwIfAborted();
        if (next) {
          data[id] = next;
          writeFileSync(authPath, JSON.stringify(data));
        }
        return next ?? data[id];
      } finally {
        release();
      }
    },
    async delete(id) {
      const data = load();
      delete data[id];
      writeFileSync(authPath, JSON.stringify(data));
    },
  };
}

function oauthProvider(refresh) {
  return {
    id: providerId,
    name: providerId,
    auth: {
      oauth: {
        name: "OAuth",
        login: async () => { throw new Error("unused"); },
        refresh,
        toAuth: async credential => ({ apiKey: credential.access }),
      },
    },
    getModels: () => [model],
    refreshModels: async () => {},
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  };
}

function rotatingLogin(dir) {
  const authPath = join(dir, "auth.json");
  writeFileSync(authPath, JSON.stringify({
    [providerId]: { type: "oauth", access: "old-access", refresh: "old-refresh", expires: Date.now() - 1000 },
  }));
  const credentials = fileStore(authPath);
  let refreshCount = 0;
  let markRefreshStarted;
  const refreshStarted = new Promise(resolve => { markRefreshStarted = resolve; });
  let respond;
  const response = new Promise(resolve => { respond = resolve; });
  const provider = oauthProvider(async () => {
    refreshCount++;
    markRefreshStarted();
    await response;
    return { type: "oauth", access: "new-access", refresh: "new-refresh", expires: Date.now() + 3_600_000 };
  });
  return { credentials, provider, refreshStarted, respond, refreshCount: () => refreshCount };
}

async function createModelRuntime(login) {
  const runtime = await ModelRuntime.create({
    credentials: login.credentials, modelsPath: null, allowModelNetwork: false,
  });
  runtime.registerNativeProvider(login.provider);
  return runtime;
}

async function openSession(cwd, modelRuntime) {
  const services = await createAgentSessionServices({ cwd, agentDir: cwd, modelRuntime });
  const created = await createAgentSessionFromServices({
    services, sessionManager: SessionManager.inMemory(cwd), noTools: "all",
  });
  return { ...created, services, diagnostics: [] };
}

async function replacingRuntime(login, cwd, shared = false) {
  const modelRuntime = await createModelRuntime(login);
  const first = await openSession(cwd, modelRuntime);
  const factory = async ({ sessionManager }) => {
    const nextRuntime = shared ? modelRuntime : await createModelRuntime(login);
    const created = await createAgentSessionFromServices({
      services: { ...first.services, modelRuntime: nextRuntime },
      sessionManager, noTools: "all",
    });
    return { ...created, services: { ...first.services, modelRuntime: nextRuntime }, diagnostics: [] };
  };
  return { runtime: new AgentSessionRuntime(first.session, first.services, factory), modelRuntime };
}

async function fixture(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(workspace, "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function withTimeout(promise, label, ms = 2000) {
  return Promise.race([
    promise,
    new Promise((_, reject) => setTimeout(() => reject(new Error(label + " timed out")), ms)),
  ]);
}

test("dispose waits until a catalog OAuth refresh saves the rotated token", async t => {
  const dir = await fixture(t);
  const login = rotatingLogin(dir);
  const { runtime, modelRuntime } = await replacingRuntime(login, dir);
  t.after(() => { login.respond(); return runtime.dispose(); });
  const catalogRefresh = modelRuntime.refresh({ allowNetwork: true, providers: [providerId] });
  await withTimeout(login.refreshStarted, "refresh");
  let disposed = false;
  const disposing = runtime.dispose().then(() => { disposed = true; });
  await settle();
  assert.equal(disposed, false);
  login.respond();
  await disposing;
  assert.equal((await login.credentials.read(providerId)).refresh, "new-refresh");
  await catalogRefresh;
});

test("dispose waits for a refresh started on a runtime retired by session replacement", async t => {
  const dir = await fixture(t);
  const login = rotatingLogin(dir);
  const { runtime, modelRuntime } = await replacingRuntime(login, dir);
  t.after(() => { login.respond(); return runtime.dispose(); });
  const catalogRefresh = modelRuntime.refresh({ allowNetwork: true, providers: [providerId] });
  await withTimeout(login.refreshStarted, "refresh");
  await runtime.newSession();
  await runtime.newSession();
  assert.notEqual(runtime.session.modelRuntime, modelRuntime);
  let disposed = false;
  const disposing = runtime.dispose().then(() => { disposed = true; });
  await settle();
  assert.equal(disposed, false);
  login.respond();
  await disposing;
  assert.equal((await login.credentials.read(providerId)).refresh, "new-refresh");
  assert.equal(login.refreshCount(), 1);
  await catalogRefresh;
});

test("a retired model runtime starts no new OAuth refresh", async t => {
  const dir = await fixture(t);
  const login = rotatingLogin(dir);
  const { runtime, modelRuntime } = await replacingRuntime(login, dir);
  t.after(() => { login.respond(); return runtime.dispose(); });
  await runtime.newSession();
  const refreshResult = await modelRuntime.refresh({ allowNetwork: true, providers: [providerId] });
  await assert.rejects(() => modelRuntime.getAuth(providerId));
  assert.equal(refreshResult.aborted, true);
  assert.equal(login.refreshCount(), 0);
  assert.equal((await login.credentials.read(providerId)).refresh, "old-refresh");
});

test("a refresh waiting on the credential lock sends no token request after retirement", async t => {
  const dir = await fixture(t);
  const login = rotatingLogin(dir);
  const { runtime, modelRuntime } = await replacingRuntime(login, dir);
  t.after(() => { login.respond(); return runtime.dispose(); });
  let releaseLock;
  const lockReleased = new Promise(resolve => { releaseLock = resolve; });
  let markLockHeld;
  const lockHeld = new Promise(resolve => { markLockHeld = resolve; });
  const holder = login.credentials.modify(providerId, async () => {
    markLockHeld();
    await lockReleased;
    return undefined;
  });
  await lockHeld;
  const auth = assert.rejects(() => modelRuntime.getAuth(providerId));
  await runtime.newSession();
  releaseLock();
  await holder;
  await auth;
  assert.equal(login.refreshCount(), 0);
  assert.equal((await login.credentials.read(providerId)).refresh, "old-refresh");
});

test("a shared model runtime stays usable after session replacement", async t => {
  const dir = await fixture(t);
  const login = rotatingLogin(dir);
  const { runtime, modelRuntime } = await replacingRuntime(login, dir, true);
  t.after(() => { login.respond(); return runtime.dispose(); });
  await runtime.newSession();
  const auth = modelRuntime.getAuth(providerId);
  await withTimeout(login.refreshStarted, "refresh");
  login.respond();
  assert.equal((await auth)?.auth.apiKey, "new-access");
});

test("replacement aborts a login catalog refresh without dropping a spent token", async t => {
  const dir = await fixture(t);
  const login = rotatingLogin(dir);
  const { runtime, modelRuntime } = await replacingRuntime(login, dir);
  t.after(() => { login.respond(); return runtime.dispose(); });
  const refresh = modelRuntime.refresh({ allowNetwork: true, providers: [providerId] });
  await withTimeout(login.refreshStarted, "refresh");
  await runtime.newSession();
  await settle();
  const result = await refresh;
  assert.equal(result.aborted, true);
  login.respond();
  await runtime.dispose();
  assert.equal((await login.credentials.read(providerId)).refresh, "new-refresh");
});
