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

function chatModel(provider, extras = {}) {
  return {
    id: "caller-model",
    name: "Caller Model",
    api: "openai-completions",
    provider,
    baseUrl: "https://capture.invalid/v1",
    reasoning: false,
    input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000,
    maxTokens: 32,
    headers: { "x-model": "model" },
    ...extras,
  };
}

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

function hostApis() {
  return {
    getImagesApiProvider() { return undefined; },
    getClassifierApiProvider(api) {
      return api === "typesafe-system-one" ? { api, classify: async () => ({ stopReason: "stop" }) } : undefined;
    },
  };
}

async function openRuntime(credentials, extras = {}) {
  const runtime = await ModelRuntime.create({
    modelsPath: null,
    allowModelNetwork: false,
    credentials,
    apiProviders: hostApis(),
    ...extras,
  });
  for (const name of ["registerProvider", "streamSimple", "getAuth"]) {
    if (typeof runtime[name] !== "function") {
      throw new Error(`Compiled Kotlin ModelRuntime does not provide ${name}`);
    }
  }
  return runtime;
}

test("catalog-less streamSimple keeps caller metadata, credentials and request options", async () => {
  const credentials = memoryStore({
    capture: { type: "api_key", key: "stored-key" },
  });
  const runtime = await openRuntime(credentials);
  const seen = [];
  runtime.registerProvider("capture", {
    api: "openai-completions",
    headers: { "x-provider": "provider" },
    streamSimple: memoryStream(request => seen.push(request)),
  });
  assert.equal(runtime.getModel("capture", "caller-model"), undefined);

  const model = chatModel("capture");
  const message = await runtime.completeSimple(model, { messages: [] }, {
    sessionId: "session-1",
    timeoutMs: 1234,
    identity: { userAgent: "detailed", client: "pi-coding-agent" },
    headers: { "x-explicit": "explicit" },
  });
  assert.equal(message.stopReason, "stop", message.errorMessage);
  assert.equal(seen.length, 1);
  assert.equal(seen[0].options.apiKey, "stored-key");
  assert.equal(seen[0].options.sessionId, "session-1");
  assert.equal(seen[0].options.timeoutMs, 1234);
  assert.deepEqual(seen[0].options.identity, { userAgent: "detailed", client: "pi-coding-agent" });
  assert.equal(seen[0].options.headers["x-provider"], "provider");
  assert.equal(seen[0].options.headers["x-model"], "model");
  assert.equal(seen[0].options.headers["x-explicit"], "explicit");
  assert.equal(seen[0].model.headers["x-model"], "model");
  await runtime.dispose();
});

test("OpenCode session headers stay below configured provider headers", async () => {
  const runtime = await openRuntime(memoryStore({
    "custom-opencode": { type: "api_key", key: "stored-key" },
  }));
  const seen = [];
  runtime.registerProvider("custom-opencode", {
    api: "openai-completions",
    headers: { "x-opencode-session": "configured-session" },
    streamSimple: memoryStream(request => seen.push(request)),
  });
  const model = chatModel("custom-opencode", { baseUrl: "https://opencode.ai/zen/v1" });
  await runtime.completeSimple(model, { messages: [] }, { sessionId: "opencode-session" });
  assert.equal(seen[0].options.headers["x-opencode-session"], "configured-session");

  runtime.registerProvider("session-opencode", {
    api: "openai-completions",
    streamSimple: memoryStream(request => seen.push(request)),
  });
  await runtime.completeSimple(
    chatModel("session-opencode", { baseUrl: "https://opencode.ai/zen/v1" }),
    { messages: [] },
    { sessionId: "opencode-session" },
  );
  assert.equal(seen[1].options.headers["x-opencode-session"], "opencode-session");
  await runtime.dispose();
});

test("stored credentials stay off unknown endpoints that only have a global transport", async () => {
  const seen = [];
  const runtime = await openRuntime(memoryStore({
    remote: { type: "api_key", key: "stored-secret" },
  }), {
    streamFn: memoryStream(request => seen.push(request)),
  });
  runtime.registerProvider("remote", {
    api: "openai-completions",
    apiKey: "configured-key",
    baseUrl: "https://known.test/v1",
    models: [{ id: "listed", name: "Listed", api: "openai-completions", baseUrl: "https://known.test/v1" }],
  });
  const listed = await runtime.completeSimple(runtime.getModel("remote", "listed"), { messages: [] });
  assert.equal(listed.stopReason, "stop", listed.errorMessage);
  assert.equal(seen[0].options.apiKey, "stored-secret");

  const unknown = await runtime.completeSimple(
    chatModel("remote", { id: "missing", baseUrl: "https://unknown.invalid/v1" }),
    { messages: [] },
  );
  assert.equal(unknown.stopReason, "error");
  assert.match(unknown.errorMessage, /Unknown model/);
  assert.equal(seen.length, 1);
  assert.equal(seen[0].model.id, "listed");
  await runtime.dispose();
});

test("uncatalogued endpoints never inherit a global, native or mismatched stream", async t => {
  const seen = [];
  const global = memoryStream(request => seen.push(["transport", request]));
  const runtime = await openRuntime(memoryStore({ remote: { type: "api_key", key: "fake-stored-key" } }), {
    streamFn: global,
  });
  t.after(() => runtime.dispose());
  const native = memoryStream(request => seen.push(["native", request]));
  runtime.registerNativeProvider({
    id: "remote", getModels: () => [chatModel("remote", { id: "known" })],
    stream: native, streamSimple: native,
  });
  runtime.registerProvider("remote", {
    api: "openai-completions",
    headers: { authorization: "Bearer fake-value" },
    streamSimple: memoryStream(request => seen.push(["extension", request])),
  });
  for (const api of [undefined, null, "", " ", "another-api", "pi-virtual"]) {
    const result = await runtime.completeSimple(chatModel("remote", { api }), { messages: [] });
    assert.equal(result.stopReason, "error", String(api));
    assert.match(result.errorMessage, /Unknown model/);
  }
  const captured = await runtime.completeSimple(chatModel("remote"), { messages: [] });
  assert.equal(captured.stopReason, "stop", captured.errorMessage);
  assert.deepEqual(seen.map(([owner]) => owner), ["extension"]);
  seen.length = 0;
  for (const [id, callbacks] of [
    ["no-owner", { streamSimple: global }],
    ["stream-only", { stream: native }],
  ]) {
    runtime.registerProvider(id, { api: "openai-completions", apiKey: "fake-configured-key", ...callbacks });
    const message = await runtime.completeSimple(chatModel(id), { messages: [] }, { apiKey: "fake-explicit-key" });
    assert.equal(message.stopReason, "error", id);
  }
  assert.deepEqual(seen, []);
});

test("ad-hoc streams cannot switch provider ownership across async request setup", async t => {
  const seen = [];
  const stream = memoryStream(request => seen.push(request));
  const runtime = await openRuntime(memoryStore(), { streamFn: memoryStream(request => seen.push(request)) });
  t.after(() => runtime.dispose());
  runtime.registerProvider("replacement", { api: "openai-completions", apiKey: "first", streamSimple: stream });
  const message = await runtime.completeSimple(chatModel("replacement"), { messages: [] }, {
    async transformHeaders(headers) {
      runtime.unregisterProvider("replacement");
      runtime.registerProvider("replacement", { api: "openai-completions", apiKey: "second", streamSimple: stream });
      return headers;
    },
  });
  assert.equal(message.stopReason, "error");
  assert.match(message.errorMessage, /changed during dispatch/);
  assert.deepEqual(seen, []);
});

test("a global transport does not declare a classifier API as chat", async () => {
  const runtime = await openRuntime(memoryStore(), {
    streamFn: memoryStream(),
  });
  assert.throws(() => runtime.registerProvider("ext-chat", {
    baseUrl: "https://ext.test/v1",
    apiKey: "ext-key",
    api: "typesafe-system-one",
    models: [{
      id: "jev",
      name: "Jev",
      reasoning: false,
      input: ["text"],
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
      contextWindow: 1000,
      maxTokens: 100,
    }],
  }), /"typesafe-system-one" is a classifier API/);
  await runtime.dispose();
});

test("baseUrl-only registration still needs model definitions", async () => {
  const runtime = await openRuntime(memoryStore());
  assert.throws(
    () => runtime.registerProvider("broken", { baseUrl: "https://unused.invalid" }),
    /needs model definitions/,
  );
  await runtime.dispose();
});
