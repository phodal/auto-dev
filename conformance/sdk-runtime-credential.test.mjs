import assert from "node:assert/strict";
import { test } from "node:test";
import { CredentialSynchronizationError, ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

function memoryStore(initial = {}) {
  const data = { ...initial };
  return {
    async read(providerId) { return data[providerId]; },
    async list() { return Object.entries(data).map(([providerId, credential]) => ({ providerId, type: credential.type })); },
    async modify(providerId, update) {
      const next = await update(data[providerId]);
      if (next) data[providerId] = next;
      return data[providerId];
    },
    async delete(providerId) { delete data[providerId]; },
    data,
  };
}

function model(provider, id = "dynamic") {
  return {
    id, name: id, api: "memory", provider, baseUrl: "https://example.test/v1",
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 100,
  };
}

function nativeProvider(id, extras = {}) {
  return {
    id,
    auth: {
      apiKey: {
        name: "API key",
        login: extras.login ?? (async () => ({ type: "api_key", key: `${id}-key` })),
        check: extras.check ?? (async ({ credential }) => (credential ? { type: "api_key", source: "stored" } : undefined)),
        resolve: extras.resolve ?? (async ({ credential }) =>
          credential ? { auth: { apiKey: credential.key }, source: "stored" } : undefined),
      },
      ...extras.auth,
    },
    getModels: extras.getModels ?? (() => [model(id)]),
    refreshModels: extras.refreshModels,
    filterModels: extras.filterModels,
    stream() { throw new Error("unused"); },
    streamSimple: extras.streamSimple ?? (() => { throw new Error("unused"); }),
  };
}

test("login without an injected store stays an explicit error", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null });
  await assert.rejects(() => runtime.login("local", "api_key", {}), /login is not supported/);
});

test("injected store login and logout update availability", async () => {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider(nativeProvider("dynamic"));
  await runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  assert.equal(runtime.hasConfiguredAuth("dynamic"), false);

  await runtime.login("dynamic", "api_key", { prompt: async () => "unused", notify() {} });
  assert.equal(runtime.hasConfiguredAuth("dynamic"), true);
  assert.equal(runtime.getAvailableSnapshot().some(entry => entry.id === "dynamic"), true);
  assert.deepEqual(await credentials.read("dynamic"), { type: "api_key", key: "dynamic-key" });
  assert.equal((await runtime.getAuth("dynamic")).auth.apiKey, "dynamic-key");

  await runtime.logout("dynamic");
  assert.equal(runtime.hasConfiguredAuth("dynamic"), false);
  assert.equal(await credentials.read("dynamic"), undefined);
});

test("same provider credential operations stay serial and other providers stay parallel", async () => {
  let finishLogin;
  let loginStarted;
  const started = new Promise(resolve => { loginStarted = resolve; });
  const blocked = new Promise(resolve => { finishLogin = resolve; });
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null });
  runtime.registerNativeProvider(nativeProvider("ordered", {
    login: async () => { loginStarted(); await blocked; return { type: "api_key", key: "ordered-key" }; },
  }));
  await runtime.refresh({ allowNetwork: false });

  const login = runtime.login("ordered", "api_key", { prompt: async () => "unused", notify() {} });
  await started;
  const logout = runtime.logout("ordered");
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(await credentials.read("ordered"), undefined);
  finishLogin();
  await Promise.all([login, logout]);
  assert.equal(await credentials.read("ordered"), undefined);

  const marks = { one: false, two: false };
  let release;
  const both = new Promise(resolve => { release = resolve; });
  runtime.registerNativeProvider(nativeProvider("one", {
    login: async () => { marks.one = true; await both; return { type: "api_key", key: "one" }; },
  }));
  runtime.registerNativeProvider(nativeProvider("two", {
    login: async () => { marks.two = true; await both; return { type: "api_key", key: "two" }; },
  }));
  const first = runtime.login("one", "api_key", { prompt: async () => "unused", notify() {} });
  const second = runtime.login("two", "api_key", { prompt: async () => "unused", notify() {} });
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(marks.one && marks.two, true);
  release();
  await Promise.all([first, second]);
});

test("unconfigured native auth is unavailable while local stream providers stay usable", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null });
  runtime.registerNativeProvider(nativeProvider("native"));
  runtime.registerProvider("local", {
    api: "memory",
    models: [{ id: "chat", name: "Chat", maxTokens: 8 }],
    streamSimple() { throw new Error("unused"); },
  });
  await runtime.refresh({ allowNetwork: false });
  assert.equal(runtime.hasConfiguredAuth("native"), false);
  assert.equal(runtime.getAvailableSnapshot().some(entry => entry.provider === "native"), false);
  assert.equal(runtime.hasConfiguredAuth("local"), true);
  assert.equal((await runtime.getAuth("local")).source, "registered");
});

test("stored oauth resolves without treating a missing override as an api key", async () => {
  const credentials = memoryStore({
    oauth: { type: "oauth", access: "oauth-access", refresh: "refresh", expires: Date.now() + 3_600_000 },
  });
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null });
  runtime.registerProvider("oauth", {
    api: "memory",
    apiKey: "UNUSED_ENV_KEY",
    baseUrl: "https://example.test/v1",
    oauth: {
      name: "Subscription",
      isSubscription: true,
      login: async () => ({ access: "oauth-access", refresh: "refresh", expires: Date.now() + 60_000 }),
      refreshToken: async credential => credential,
      getApiKey: credential => credential.access,
    },
    models: [model("oauth", "oauth-model")],
    streamSimple() { throw new Error("unused"); },
  });
  await runtime.refresh({ allowNetwork: false });
  const auth = await runtime.getAuth("oauth");
  assert.equal(auth.auth.apiKey, "oauth-access");
  assert.equal(runtime.isUsingOAuth("oauth"), true);
  assert.equal(runtime.isUsingSubscription("oauth"), true);
});

test("post-commit cancellation reports CredentialSynchronizationError and keeps the credential", async () => {
  let stored;
  let markCommitted;
  let finishMutation;
  const committed = new Promise(resolve => { markCommitted = resolve; });
  const mutationFinished = new Promise(resolve => { finishMutation = resolve; });
  const credentials = {
    async read() { return stored; },
    async list() { return stored ? [{ providerId: "delayed-commit", type: stored.type }] : []; },
    async modify(_providerId, update) {
      const next = await update(stored);
      if (next) stored = next;
      markCommitted();
      await mutationFinished;
      return stored;
    },
    async delete() { stored = undefined; },
  };
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null });
  runtime.registerNativeProvider(nativeProvider("delayed-commit"));
  await runtime.refresh({ allowNetwork: false, providers: ["delayed-commit"] });
  const controller = new AbortController();
  let settled = false;
  const login = runtime.login("delayed-commit", "api_key", {
    signal: controller.signal, prompt: async () => "unused", notify() {},
  });
  const outcome = login.then(
    () => { settled = true; },
    error => { settled = true; return error; },
  );
  await committed;
  controller.abort();
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(settled, false);
  finishMutation();
  await assert.rejects(login, error => {
    assert.equal(error.name, "CredentialSynchronizationError");
    assert.equal(error.providerId, "delayed-commit");
    assert.equal(error.operation, "login");
    assert.deepEqual(error.credential, { type: "api_key", key: "delayed-commit-key" });
    assert.equal(error instanceof CredentialSynchronizationError, true);
    assert.equal(JSON.stringify(error).includes("delayed-commit-key"), false);
    return true;
  });
  await outcome;
  assert.deepEqual(stored, { type: "api_key", key: "delayed-commit-key" });
});

test("cancellation during post-commit synchronization reports CredentialSynchronizationError", async () => {
  let blockCacheRefresh = false;
  let markCacheRefreshStarted;
  const cacheRefreshStarted = new Promise(resolve => { markCacheRefreshStarted = resolve; });
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider(nativeProvider("cancelled-sync", {
    refreshModels: async context => {
      if (!context.allowNetwork && blockCacheRefresh) {
        markCacheRefreshStarted();
        await new Promise(() => {});
      }
    },
  }));
  await runtime.refresh({ allowNetwork: false, providers: ["cancelled-sync"] });
  blockCacheRefresh = true;
  const controller = new AbortController();
  const login = runtime.login("cancelled-sync", "api_key", {
    signal: controller.signal, prompt: async () => "unused", notify() {},
  });
  await cacheRefreshStarted;
  controller.abort();
  await assert.rejects(login, error => {
    assert.equal(error.name, "CredentialSynchronizationError");
    assert.equal(error.providerId, "cancelled-sync");
    assert.equal(error.operation, "login");
    assert.deepEqual(error.credential, { type: "api_key", key: "cancelled-sync-key" });
    assert.equal(error instanceof CredentialSynchronizationError, true);
    assert.equal(JSON.stringify(error).includes("cancelled-sync-key"), false);
    return true;
  });
  assert.deepEqual(await credentials.read("cancelled-sync"), { type: "api_key", key: "cancelled-sync-key" });
});

test("local synchronization failure reports committed credentials", async () => {
  let failCacheRefresh = false;
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerNativeProvider(nativeProvider("broken-sync", {
    refreshModels: async context => {
      if (!context.allowNetwork && failCacheRefresh) throw new Error("cache restore failed");
    },
  }));
  await runtime.refresh({ allowNetwork: false, providers: ["broken-sync"] });
  failCacheRefresh = true;
  const login = runtime.login("broken-sync", "api_key", { prompt: async () => "unused", notify() {} });
  await assert.rejects(login, error => {
    assert.equal(error.name, "CredentialSynchronizationError");
    assert.equal(error.providerId, "broken-sync");
    assert.equal(error.operation, "login");
    assert.deepEqual(error.credential, { type: "api_key", key: "broken-sync-key" });
    assert.equal(error instanceof CredentialSynchronizationError, true);
    assert.equal(JSON.stringify(error).includes("broken-sync-key"), false);
    return true;
  });
  assert.deepEqual(await credentials.read("broken-sync"), { type: "api_key", key: "broken-sync-key" });
});

test("a provider removed from the catalog cannot lend authorization to a replacement", async t => {
  const runtime = await ModelRuntime.create();
  t.after(() => runtime.dispose());
  runtime.registerProvider("replace", { api: "memory", apiKey: "fixture", models: [model("replace")] });
  await runtime.refresh();
  assert.equal(runtime.hasConfiguredAuth("replace"), true);
  runtime.unregisterProvider("replace");
  assert.equal(runtime.hasConfiguredAuth("replace"), false);
  runtime.registerNativeProvider(nativeProvider("replace"));
  assert.equal(runtime.hasConfiguredAuth("replace"), false);
  assert.deepEqual(runtime.getAvailableSnapshot(), []);
  runtime.registerVirtualModel({ provider: "virtual", id: "auto", route() { throw Error("unused"); } });
  assert.equal(runtime.hasConfiguredAuth("virtual"), true);
  runtime.unregisterVirtualModel("virtual", "auto");
  assert.equal(runtime.hasConfiguredAuth("virtual"), false);
});

test("a stored credential is provisional until the provider actually accepts it", async t => {
  const runtime = await ModelRuntime.create({ credentials: memoryStore({ denied: { type: "api_key", key: "fixture" } }) });
  t.after(() => runtime.dispose());
  runtime.registerNativeProvider(nativeProvider("denied", { check: async () => undefined }));
  assert.equal(runtime.hasConfiguredAuth("denied"), true);
  await runtime.refresh({ providers: ["denied"] });
  assert.equal(runtime.hasConfiguredAuth("denied"), false);
  assert.deepEqual(runtime.getAvailableSnapshot(), []);
  runtime.registerProvider("unrelated", { api: "memory", apiKey: "fixture", models: [model("unrelated")] });
  assert.deepEqual(runtime.getAvailableSnapshot().map(entry => entry.provider), ["unrelated"]);
});

test("late availability cannot restore a removed provider", async t => {
  const runtime = await ModelRuntime.create();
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
  assert.equal(runtime.hasConfiguredAuth("retired"), false);
  assert.deepEqual(runtime.getAvailableSnapshot(), []);
});

test("refresh-only catalog providers can replace their result while leaving the injected store alone", async t => {
  const runtime = await ModelRuntime.create();
  t.after(() => runtime.dispose());
  let current = ["a", "b"];
  runtime.registerProvider("lazy", {
    api: "memory", apiKey: "fixture", refreshModels: async () => current.map(id => model("lazy", id)),
  });
  assert.deepEqual(runtime.getModels("lazy"), []);
  await runtime.refresh({ providers: ["lazy"] });
  assert.deepEqual(runtime.getAvailableSnapshot().map(m => m.id), current);
  current = ["b", "c"];
  await runtime.refresh({ providers: ["lazy"] });
  assert.deepEqual(runtime.getAvailableSnapshot().map(m => m.id), current);
});
