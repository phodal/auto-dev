import assert from "node:assert/strict";
import { test } from "node:test";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

function memoryStream(onRequest) {
  return (model, context, options) => {
    onRequest?.({ model, context, options });
    const message = {
      role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [{ type: "text", text: "ok" }], stopReason: "stop", timestamp: 1,
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

function nativeProvider(id, models, extras = {}) {
  const streamSimple = extras.streamSimple ?? memoryStream(extras.onRequest);
  return {
    id,
    getModels: () => models.map(model => ({ api: "memory", provider: id, input: ["text"], ...model })),
    stream: streamSimple,
    streamSimple,
    ...extras.provider,
  };
}

test("named and native getAuth use only local registration and stay offline", async () => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  const seen = [];
  runtime.registerProvider("local", {
    api: "memory",
    apiKey: "local-key",
    headers: { "x-local": "1" },
    models: [{ id: "chat", name: "Chat", maxTokens: 32, headers: { "x-model": "m" } }],
    streamSimple: memoryStream(),
  });
  runtime.registerNativeProvider(nativeProvider("native", [{ id: "n", name: "N", maxTokens: 8 }], {
    provider: {
      auth: {
        apiKey: {
          name: "native",
          async resolve({ ctx, credential }) {
            seen.push({
              env: await ctx.env("HOME"),
              file: await ctx.fileExists("/tmp/auth.json"),
              credential: credential?.key,
            });
            return { auth: { apiKey: credential?.key ?? "native-key", headers: { "x-native": "1" } }, source: "native" };
          },
        },
      },
    },
  }));

  const named = await runtime.getAuth("local");
  assert.equal(named.auth.apiKey, "local-key");
  assert.equal(named.auth.headers["x-local"], "1");
  assert.equal(named.source, "registered");

  const modelAuth = await runtime.getAuth(runtime.getModel("local", "chat"));
  assert.equal(modelAuth.auth.headers["x-local"], "1");
  assert.equal(modelAuth.auth.headers["x-model"], "m");

  const overridden = await runtime.getAuth("local", { apiKey: "override-key" });
  assert.equal(overridden.auth.apiKey, "override-key");

  const native = await runtime.getAuth("native");
  assert.equal(native.auth.apiKey, "native-key");
  assert.deepEqual(seen[0], { env: null, file: false, credential: undefined });

  const nativeOverride = await runtime.getAuth("native", { apiKey: "call-key", env: { HOME: "scoped" } });
  assert.equal(nativeOverride.auth.apiKey, "call-key");
  // Offline registration may also check availability with an empty credential.
  assert.deepEqual(seen.filter(entry => entry.credential != null).map(entry => entry.credential), ["call-key"]);
  assert.deepEqual(seen.filter(entry => entry.env != null), [
    { env: "scoped", file: false, credential: "call-key" },
  ]);
  assert.ok(seen.every(entry => entry.file === false));

  named.auth.apiKey = "mutated";
  assert.equal((await runtime.getAuth("local")).auth.apiKey, "local-key");
  assert.equal(await runtime.getAuth("missing"), undefined);
  assert.deepEqual(await runtime.checkAuth("local"), { type: "api_key", source: "registered" });
  assert.deepEqual(await runtime.checkAuth("native"), { type: "api_key", source: "native" });
});

test("native getAuth, virtual credentials and cleanup stay isolated", async () => {
  const runtime = await ModelRuntime.create({});
  const seen = [];
  runtime.registerNativeProvider(nativeProvider("alpha", [
    { id: "small", name: "Small", maxTokens: 100 },
  ], {
    onRequest: request => seen.push(request),
    provider: {
      async getAuth(providerOrModel, overrides) {
        seen.push({ getAuth: typeof providerOrModel === "string" ? providerOrModel : providerOrModel.provider, key: overrides?.apiKey });
        return { auth: { apiKey: overrides?.apiKey ?? "alpha-key", baseUrl: "https://alpha.test/v1" }, source: "alpha" };
      },
    },
  }));
  runtime.registerProvider("beta", {
    api: "memory",
    apiKey: "beta-key",
    models: [{ id: "chat", name: "Chat", maxTokens: 16 }],
    streamSimple: memoryStream(request => seen.push(request)),
  });
  runtime.registerVirtualModel({
    provider: "router",
    id: "auto",
    name: "Auto",
    route: () => ({ model: runtime.getModel("beta", "chat"), thinkingLevel: "off" }),
  });

  const alpha = await runtime.getAuth(runtime.getModel("alpha", "small"));
  assert.equal(alpha.auth.apiKey, "alpha-key");
  assert.equal(alpha.auth.baseUrl, "https://alpha.test/v1");
  assert.equal(seen[0].getAuth, "alpha");

  const virtualAuth = await runtime.getAuth("router");
  assert.deepEqual(virtualAuth, { auth: {}, source: "virtual" });
  assert.deepEqual(await runtime.checkAuth("router"), { type: "api_key", source: "virtual" });

  const context = { messages: [{ role: "user", content: "hi", timestamp: 1 }] };
  await runtime.completeSimple(runtime.getModel("router", "auto"), context, {
    apiKey: "caller-key", headers: { "x-caller": "1" }, env: { TOKEN: "x" },
  });
  const betaRequest = seen.find(entry => entry.options);
  assert.equal(betaRequest.options.apiKey, "beta-key");
  assert.equal(betaRequest.options.headers?.["x-caller"], undefined);
  assert.equal(betaRequest.model.provider, "beta");

  await runtime.completeSimple(runtime.getModel("alpha", "small"), context, { apiKey: "caller-key" });
  const alphaRequest = seen.find(entry => entry.options && entry.model?.provider === "alpha");
  assert.equal(alphaRequest.options.apiKey, "caller-key");
  assert.equal(alphaRequest.model.baseUrl, "https://alpha.test/v1");

  runtime.unregisterProvider("beta");
  assert.equal(await runtime.getAuth("beta"), undefined);
  runtime.registerVirtualModel({
    provider: "solo", id: "auto", name: "Auto",
    route: () => ({ model: runtime.getModel("alpha", "small"), thinkingLevel: "off" }),
  });
  runtime.unregisterVirtualModel("solo", "auto");
  assert.equal(await runtime.getAuth("solo"), undefined);
});

test("mutable config, abort and close cannot leak or reuse credentials", async () => {
  const runtime = await ModelRuntime.create({});
  const config = {
    api: "memory",
    apiKey: "first-key",
    headers: { "x-local": "1" },
    models: [{ id: "chat", name: "Chat", maxTokens: 8 }],
    streamSimple: memoryStream(),
  };
  runtime.registerProvider("local", config);
  config.apiKey = "mutated-key";
  config.headers["x-local"] = "mutated";
  config.models[0].id = "other";
  const auth = await runtime.getAuth("local");
  assert.equal(auth.auth.apiKey, "first-key");
  assert.equal(auth.auth.headers["x-local"], "1");
  assert.equal(runtime.getModel("local", "chat").id, "chat");
  assert.equal(runtime.getModel("local", "chat").apiKey, undefined);

  const controller = new AbortController();
  controller.abort();
  await assert.rejects(() => runtime.getAuth("local", { signal: controller.signal }));
  await assert.rejects(() => runtime.checkAuth("local", { signal: controller.signal }));

  let release;
  runtime.registerNativeProvider(nativeProvider("slow", [{ id: "s", name: "S", maxTokens: 4 }], {
    provider: {
      auth: {
        apiKey: {
          resolve: () => new Promise(resolve => { release = resolve; }),
        },
      },
    },
  }));
  const pending = new AbortController();
  const waiting = runtime.getAuth("slow", { signal: pending.signal });
  pending.abort();
  await assert.rejects(() => waiting);
  release?.({ auth: { apiKey: "late" } });

  await runtime.close();
  await assert.rejects(() => runtime.getAuth("local"), /closed/);
  await assert.rejects(() => runtime.checkAuth("local"), /closed/);
  await assert.rejects(() => runtime.login("local", "api_key", {}), /login is not supported/);
  await assert.rejects(() => runtime.logout("local"), /logout is not supported/);
  assert.equal(typeof runtime.generateImages, "function");
  assert.equal(typeof runtime.classify, "function");
  assert.equal(typeof runtime.streamDeferred, "function");
});
