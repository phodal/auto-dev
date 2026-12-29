import assert from "node:assert/strict";
import { test } from "node:test";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

const providerId = "oauth-validity";
const model = {
  id: "model", name: "Model", api: "openai-completions", provider: providerId,
  baseUrl: "https://example.test/v1", reasoning: false, input: ["text"],
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 1000, maxTokens: 100,
};

function memoryStore(initial) {
  const data = { ...initial };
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
    async read(id) { return data[id]; },
    async list() {
      return Object.entries(data).map(([id, credential]) => ({ providerId: id, type: credential.type }));
    },
    async modify(id, update, options) {
      const previous = chain;
      let release;
      chain = new Promise(resolve => { release = resolve; });
      try {
        await wait(previous, options?.signal);
        options?.signal?.throwIfAborted();
        const next = await update(data[id]);
        options?.signal?.throwIfAborted();
        if (next) data[id] = next;
        return next ?? data[id];
      } finally {
        release();
      }
    },
    async delete(id) { delete data[id]; },
  };
}

function nativeProvider(refresh) {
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

function namedProvider(refreshToken) {
  return {
    api: "openai-completions",
    baseUrl: "https://example.test/v1",
    oauth: {
      name: "OAuth",
      login: async () => { throw new Error("unused"); },
      refreshToken,
      getApiKey: credential => credential.access,
    },
    models: [model],
    streamSimple() { throw new Error("unused"); },
  };
}

function withTimeout(promise, label, ms = 500) {
  return Promise.race([
    promise,
    new Promise((_, reject) => setTimeout(() => reject(new Error(label + " timed out")), ms)),
  ]);
}

async function openRuntime(credentials, provider, named = false) {
  const runtime = await ModelRuntime.create({
    credentials, modelsPath: null, allowModelNetwork: false,
  });
  if (named) runtime.registerProvider(providerId, provider);
  else runtime.registerNativeProvider(provider);
  return runtime;
}

function rotating(credentials, refreshMs = 3_600_000) {
  let refreshCount = 0;
  let markStarted;
  const started = new Promise(resolve => { markStarted = resolve; });
  let respond;
  const response = new Promise(resolve => { respond = resolve; });
  const refresh = async () => {
    refreshCount++;
    markStarted();
    await response;
    return { type: "oauth", access: "new-access", refresh: "new-refresh", expires: Date.now() + refreshMs };
  };
  return { refresh, started, respond, refreshCount: () => refreshCount };
}

test("getAuth returns promptly when cancelled after OAuth refresh starts and still saves the rotated token", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old-access", refresh: "old-refresh", expires: Date.now() - 1000 },
  });
  const login = rotating(credentials);
  const runtime = await openRuntime(credentials, nativeProvider(login.refresh));
  const controller = new AbortController();
  const auth = runtime.getAuth(providerId, { signal: controller.signal });
  await withTimeout(login.started, "refresh", 2000);
  controller.abort();
  await withTimeout(assert.rejects(() => auth), "cancelled getAuth");
  login.respond();
  await runtime.settleCredentialWrites();
  assert.equal((await credentials.read(providerId)).refresh, "new-refresh");
  assert.equal(login.refreshCount(), 1);
  await runtime.close();
});

test("cancelling getAuth while waiting for the credential lock sends no token request", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old-access", refresh: "old-refresh", expires: Date.now() - 1000 },
  });
  let refreshCount = 0;
  const runtime = await openRuntime(credentials, nativeProvider(async credential => {
    refreshCount++;
    return { ...credential, access: "new-access", refresh: "new-refresh", expires: Date.now() + 3_600_000 };
  }));
  let releaseLock;
  const lockReleased = new Promise(resolve => { releaseLock = resolve; });
  let markLockHeld;
  const lockHeld = new Promise(resolve => { markLockHeld = resolve; });
  const holder = credentials.modify(providerId, async () => {
    markLockHeld();
    await lockReleased;
    return undefined;
  });
  await lockHeld;
  const controller = new AbortController();
  const auth = runtime.getAuth(providerId, { signal: controller.signal });
  await new Promise(resolve => setTimeout(resolve, 20));
  controller.abort();
  await withTimeout(assert.rejects(() => auth), "lock-wait cancel");
  releaseLock();
  await holder;
  await runtime.settleCredentialWrites();
  assert.equal(refreshCount, 0);
  assert.equal((await credentials.read(providerId)).refresh, "old-refresh");
  await runtime.close();
});

test("an already aborted getAuth starts no OAuth refresh", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old-access", refresh: "old-refresh", expires: Date.now() - 1000 },
  });
  let refreshCount = 0;
  const runtime = await openRuntime(credentials, nativeProvider(async credential => {
    refreshCount++;
    return { ...credential, access: "new-access", refresh: "new-refresh", expires: Date.now() + 3_600_000 };
  }));
  const controller = new AbortController();
  controller.abort();
  await assert.rejects(() => runtime.getAuth(providerId, { signal: controller.signal }));
  assert.equal(refreshCount, 0);
  assert.equal((await credentials.read(providerId)).refresh, "old-refresh");
  await runtime.close();
});

test("explicit minOAuthValidityMs fails when refresh still returns a short-lived token", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "short", refresh: "r", expires: Date.now() + 60_000 },
  });
  let refreshCount = 0;
  const runtime = await openRuntime(credentials, nativeProvider(async credential => {
    refreshCount++;
    return { ...credential, access: "short", expires: Date.now() + 60_000 };
  }));
  await assert.rejects(
    () => runtime.getAuth(providerId, { minOAuthValidityMs: 30 * 60_000 }),
    /expires too soon/,
  );
  assert.equal(refreshCount, 1);
  await runtime.close();
});

test("explicit minOAuthValidityMs succeeds when refresh returns a long enough token", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old-token", refresh: "r", expires: Date.now() + 10 * 60_000 },
  });
  let refreshCount = 0;
  const runtime = await openRuntime(credentials, nativeProvider(async credential => {
    refreshCount++;
    return { ...credential, access: "new-token", expires: Date.now() + 60 * 60_000 };
  }));
  const auth = await runtime.getAuth(providerId, { minOAuthValidityMs: 30 * 60_000 });
  assert.equal(auth?.auth.apiKey, "new-token");
  assert.equal(refreshCount, 1);
  await runtime.close();
});

test("default five-minute window skips a ten-minute token and refreshes a one-minute token", async () => {
  const kept = memoryStore({
    [providerId]: { type: "oauth", access: "keep", refresh: "r", expires: Date.now() + 10 * 60_000 },
  });
  let keepRefresh = 0;
  const keepRuntime = await openRuntime(kept, nativeProvider(async credential => {
    keepRefresh++;
    return { ...credential, access: "new", expires: Date.now() + 3_600_000 };
  }));
  assert.equal((await keepRuntime.getAuth(providerId))?.auth.apiKey, "keep");
  assert.equal(keepRefresh, 0);
  await keepRuntime.close();

  const soon = memoryStore({
    [providerId]: { type: "oauth", access: "old", refresh: "r", expires: Date.now() + 60_000 },
  });
  let soonRefresh = 0;
  const soonRuntime = await openRuntime(soon, nativeProvider(async credential => {
    soonRefresh++;
    return { ...credential, access: "fresh", expires: Date.now() + 3_600_000 };
  }));
  assert.equal((await soonRuntime.getAuth(providerId))?.auth.apiKey, "fresh");
  assert.equal(soonRefresh, 1);
  await soonRuntime.close();
});

test("without minOAuthValidityMs a still-short refreshed token is accepted", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old", refresh: "r", expires: Date.now() + 60_000 },
  });
  const runtime = await openRuntime(credentials, nativeProvider(async credential => (
    { ...credential, access: "short", expires: Date.now() + 60_000 }
  )));
  assert.equal((await runtime.getAuth(providerId))?.auth.apiKey, "short");
  await runtime.close();
});

test("checkAuth does not refresh an expired OAuth credential", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old", refresh: "r", expires: Date.now() - 1000 },
  });
  let refreshCount = 0;
  const runtime = await openRuntime(credentials, nativeProvider(async credential => {
    refreshCount++;
    return { ...credential, access: "new", expires: Date.now() + 3_600_000 };
  }));
  const checked = await runtime.checkAuth(providerId);
  assert.equal(checked?.type, "oauth");
  assert.equal(refreshCount, 0);
  await runtime.close();
});

test("named provider OAuth uses the same cancel and min validity rules", async () => {
  const credentials = memoryStore({
    [providerId]: { type: "oauth", access: "old-access", refresh: "old-refresh", expires: Date.now() - 1000 },
  });
  const login = rotating(credentials);
  const runtime = await openRuntime(credentials, namedProvider(async () => login.refresh()), true);
  const controller = new AbortController();
  const auth = runtime.getAuth(providerId, { signal: controller.signal });
  await withTimeout(login.started, "named refresh", 2000);
  controller.abort();
  await withTimeout(assert.rejects(() => auth), "named cancelled getAuth");
  login.respond();
  await runtime.settleCredentialWrites();
  assert.equal((await credentials.read(providerId)).refresh, "new-refresh");
  await runtime.close();

  const short = memoryStore({
    [providerId]: { type: "oauth", access: "short", refresh: "r", expires: Date.now() + 60_000 },
  });
  const shortRuntime = await openRuntime(short, namedProvider(async credential => (
    { ...credential, access: "short", expires: Date.now() + 60_000 }
  )), true);
  await assert.rejects(
    () => shortRuntime.getAuth(providerId, { minOAuthValidityMs: 30 * 60_000 }),
    /expires too soon/,
  );
  await shortRuntime.close();
});
