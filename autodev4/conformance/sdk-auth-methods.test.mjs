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

function testModel(id) {
  return {
    id, name: id, reasoning: false, input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 10000, maxTokens: 1000,
  };
}

function authOptions(runtime, type) {
  return runtime.getProviders().flatMap(provider => [
    ...(!type || type === "oauth"
      ? provider.auth?.oauth
        ? [{ type: "oauth", provider, method: provider.auth.oauth }]
        : []
      : []),
    ...(!type || type === "api_key"
      ? provider.auth?.apiKey
        ? [{ type: "api_key", provider, method: provider.auth.apiKey }]
        : []
      : []),
  ]);
}

function leaks(value, secrets) {
  const text = JSON.stringify(value);
  return secrets.some(secret => text.includes(secret));
}

test("default runtime stays offline and registers no builtins", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  assert.deepEqual(runtime.getProviders(), []);
  assert.deepEqual(runtime.getRegisteredProviderIds(), []);
});

test("extension api_key provider exposes a real login method", async () => {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerProvider("extension-api-key", {
    name: "Extension API Key",
    baseUrl: "https://example.test/v1",
    apiKey: "$EXTENSION_TEST_API_KEY",
    api: "openai-completions",
    models: [testModel("extension-model")],
  });

  const options = authOptions(runtime).filter(option => option.provider.id === "extension-api-key");
  assert.equal(options.length, 1);
  assert.equal(options[0].type, "api_key");
  assert.equal(options[0].provider.id, "extension-api-key");
  assert.equal(options[0].provider.name, "Extension API Key");
  assert.equal(options[0].method.name, "API key");
  assert.equal(typeof options[0].method.login, "function");
  assert.equal(leaks(runtime.getProvider("extension-api-key"), ["typed-extension-key"]), false);

  const prompted = await options[0].method.login({
    prompt: async request => {
      assert.equal(request.type, "secret");
      return "typed-extension-key";
    },
    notify() {},
  });
  assert.deepEqual(prompted, { type: "api_key", key: "typed-extension-key" });

  await runtime.login("extension-api-key", "api_key", {
    prompt: async () => "typed-extension-key",
    notify() {},
  });
  assert.deepEqual(await credentials.read("extension-api-key"), { type: "api_key", key: "typed-extension-key" });
  assert.equal((await runtime.getAuth("extension-api-key")).auth.apiKey, "typed-extension-key");
  assert.equal(leaks(runtime.getProvider("extension-api-key"), ["typed-extension-key"]), false);
  assert.equal(await runtime.getAuth("extension-api-key", { env: {} }).then(auth => auth?.auth?.apiKey), "typed-extension-key");
});

test("oauth-only extension does not fabricate an api_key method", async () => {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  runtime.registerProvider("extension-oauth", {
    name: "Extension OAuth",
    baseUrl: "https://example.test/v1",
    api: "openai-completions",
    oauth: {
      name: "Extension subscription",
      isSubscription: true,
      login: async () => ({ access: "oauth-access", refresh: "oauth-refresh", expires: Date.now() + 60_000 }),
      refreshToken: async credential => credential,
      getApiKey: credential => credential.access,
    },
    models: [testModel("extension-model")],
  });

  const provider = runtime.getProvider("extension-oauth");
  const options = authOptions(runtime).filter(option => option.provider.id === "extension-oauth");
  assert.equal(options.length, 1);
  assert.equal(options[0].type, "oauth");
  assert.equal(options[0].provider.id, "extension-oauth");
  assert.equal(options[0].provider.name, "Extension OAuth");
  assert.equal(options[0].method.name, "Extension subscription");
  assert.equal(options[0].method.isSubscription, true);
  assert.equal(provider.auth.apiKey, undefined);
  assert.equal(typeof provider.auth.oauth.login, "function");

  const prompted = await provider.auth.oauth.login({ prompt: async () => "unused", notify() {} });
  assert.equal(prompted.type, "oauth");
  assert.equal(prompted.access, "oauth-access");

  await runtime.login("extension-oauth", "oauth", { prompt: async () => "unused", notify() {} });
  const stored = await credentials.read("extension-oauth");
  assert.equal(stored.type, "oauth");
  assert.equal(stored.access, "oauth-access");
  assert.equal((await runtime.getAuth("extension-oauth")).auth.apiKey, "oauth-access");
  assert.equal(runtime.isUsingOAuth("extension-oauth"), true);
  assert.equal(runtime.isUsingSubscription("extension-oauth"), true);
  assert.equal(leaks(provider, ["oauth-access", "oauth-refresh"]), false);
});

test("request env overrides resolve to the exact auth structure", async () => {
  const runtime = await ModelRuntime.create({ credentials: memoryStore(), modelsPath: null, allowModelNetwork: false });
  runtime.registerProvider("request-env-provider", {
    baseUrl: "https://example.test/v1",
    apiKey: "$REQUEST_SCOPED_API_KEY",
    headers: { "x-request-value": "$REQUEST_SCOPED_HEADER" },
    api: "openai-completions",
    models: [testModel("request-env-model")],
  });

  const auth = await runtime.getAuth("request-env-provider", {
    env: { REQUEST_SCOPED_API_KEY: "request-key", REQUEST_SCOPED_HEADER: "request-header" },
  });
  assert.deepEqual(auth.auth, { apiKey: "request-key", headers: { "x-request-value": "request-header" } });
  assert.equal(await runtime.getAuth("request-env-provider"), undefined);
  assert.equal(leaks(runtime.getProvider("request-env-provider"), ["request-key", "request-header"]), false);

  auth.auth.apiKey = "mutated";
  const again = await runtime.getAuth("request-env-provider", {
    env: { REQUEST_SCOPED_API_KEY: "request-key", REQUEST_SCOPED_HEADER: "request-header" },
  });
  assert.deepEqual(again.auth, { apiKey: "request-key", headers: { "x-request-value": "request-header" } });
});
