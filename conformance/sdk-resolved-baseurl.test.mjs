import assert from "node:assert/strict";
import { test } from "node:test";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime is required");
}

const CATALOG = "https://catalog.example.test/v1";
const RESOLVED = "https://resolved.example.test/v1";
const TOKEN = "resolved-token";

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

function chatModel(headers) {
  return {
    id: "chat", name: "Chat", api: "memory", provider: "local", baseUrl: CATALOG,
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 100,
    ...(headers ? { headers } : {}),
  };
}

function streamOf(seen) {
  return (model, context, options) => {
    seen.push({
      baseUrl: model.baseUrl,
      apiKey: options?.apiKey,
      headers: options?.headers ?? null,
    });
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

function oauthAuth() {
  return {
    apiKey: {
      name: "token",
      resolve: async ({ credential }) =>
        credential?.key ? { auth: { apiKey: credential.key }, source: "explicit token" } : undefined,
    },
    oauth: {
      name: "OAuth",
      login: async () => { throw new Error("unused"); },
      refresh: async credential => credential,
      toAuth: async credential => ({ apiKey: credential.access, baseUrl: RESOLVED }),
    },
  };
}

async function withRuntime(setup) {
  const credentials = memoryStore();
  const runtime = await ModelRuntime.create({ credentials, modelsPath: null, allowModelNetwork: false });
  const seen = [];
  await setup(runtime, streamOf(seen));
  await credentials.modify("local", async () => ({
    type: "oauth", access: TOKEN, refresh: "refresh-token", expires: Date.now() + 3_600_000,
  }));
  await runtime.refresh({ allowNetwork: false, providers: ["local"] });
  return { runtime, seen };
}

test("oauth getAuth and stream keep the resolved baseUrl without configured headers", async () => {
  const { runtime, seen } = await withRuntime(async (runtime, stream) => {
    runtime.registerNativeProvider({
      id: "local", name: "Local", baseUrl: CATALOG, auth: oauthAuth(),
      getModels: () => [chatModel()], stream, streamSimple: stream,
    });
  });
  const catalog = runtime.getModel("local", "chat");
  const auth = await runtime.getAuth(catalog);
  assert.equal(auth.auth.apiKey, TOKEN);
  assert.equal(auth.auth.baseUrl, RESOLVED);
  assert.equal(auth.auth.headers, undefined);
  assert.equal(JSON.stringify(catalog).includes(TOKEN), false);

  await runtime.completeSimple(catalog, { messages: [{ role: "user", content: "hi", timestamp: 1 }] });
  assert.equal(seen[0].baseUrl, RESOLVED);
  assert.equal(seen[0].apiKey, TOKEN);
  assert.equal(seen[0].headers, null);

  await runtime.completeSimple(
    { ...catalog, baseUrl: RESOLVED },
    { messages: [{ role: "user", content: "hi", timestamp: 1 }] },
    { apiKey: TOKEN },
  );
  assert.equal(seen[1].baseUrl, RESOLVED);
  assert.equal(seen[1].apiKey, TOKEN);

  await runtime.completeSimple(
    { ...catalog, baseUrl: "https://spoof.example.test/v1" },
    { messages: [{ role: "user", content: "hi", timestamp: 1 }] },
    { apiKey: TOKEN },
  );
  assert.equal(seen[2].baseUrl, CATALOG);
  await runtime.dispose();
});

test("configured headers stay on authorized callbacks while resolved baseUrl is kept", async () => {
  const { runtime, seen } = await withRuntime(async (runtime, stream) => {
    runtime.registerProvider("local", {
      api: "memory",
      baseUrl: CATALOG,
      headers: { "x-provider": "p" },
      oauth: {
        name: "OAuth",
        login: async () => ({ access: TOKEN, refresh: "refresh-token", expires: Date.now() + 3_600_000 }),
        refresh: async credential => credential,
        toAuth: async credential => ({ apiKey: credential.access, baseUrl: RESOLVED }),
      },
      models: [chatModel({ "x-model": "m" })],
      streamSimple: stream,
    });
  });
  const catalog = runtime.getModel("local", "chat");
  const auth = await runtime.getAuth(catalog);
  assert.equal(auth.auth.apiKey, TOKEN);
  assert.equal(auth.auth.baseUrl, RESOLVED);
  assert.equal(auth.auth.headers["x-provider"], "p");
  assert.equal(auth.auth.headers["x-model"], "m");
  assert.equal(JSON.stringify(catalog).includes(TOKEN), false);
  assert.equal(JSON.stringify(runtime.getProvider("local")).includes(TOKEN), false);

  await runtime.completeSimple(catalog, { messages: [{ role: "user", content: "hi", timestamp: 1 }] });
  assert.equal(seen[0].baseUrl, RESOLVED);
  assert.equal(seen[0].apiKey, TOKEN);
  assert.equal(seen[0].headers["x-provider"], "p");
  assert.equal(seen[0].headers["x-model"], "m");

  await runtime.completeSimple(
    { ...catalog, baseUrl: RESOLVED },
    { messages: [{ role: "user", content: "hi", timestamp: 1 }] },
    { apiKey: TOKEN },
  );
  assert.equal(seen[1].baseUrl, RESOLVED);
  assert.equal(seen[1].headers["x-provider"], "p");
  assert.equal(seen[1].headers["x-model"], "m");
  await runtime.dispose();
});
