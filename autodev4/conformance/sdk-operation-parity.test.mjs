import assert from "node:assert/strict";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime is required");
}

const catalogRoot = fileURLToPath(new URL("../../build/operation-parity", import.meta.url));

function imageModel(provider, id, extras = {}) {
  return {
    type: "image", id, name: id, api: "test-images", provider,
    baseUrl: "https://images.test/v1", input: ["text"], output: ["image"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, ...extras,
  };
}

function classifierModel(provider, id, extras = {}) {
  return {
    type: "classifier", id, name: id, api: "test-classifier", provider,
    baseUrl: "https://classifier.test/v1", input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 1000, ...extras,
  };
}

function chatModel(provider, id, extras = {}) {
  return {
    id, name: id, api: "test-chat", provider, baseUrl: "https://chat.test/v1",
    reasoning: false, input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000, maxTokens: 100, ...extras,
  };
}

const imageContext = { input: [{ type: "text", text: "a red circle" }] };
const classifierContext = {
  state: { text: "Looks good" },
  questions: {
    approved: {
      type: "bool", instructions: "Does this express approval?",
      criteria: { true: "Approval", false: "No approval" },
    },
  },
};

function okImage(model) {
  return {
    api: model.api, provider: model.provider, model: model.id,
    output: [{ type: "image", data: "aGk=", mimeType: "image/png" }],
    stopReason: "stop", timestamp: 0,
  };
}

function okClassify(model) {
  return {
    api: model.api, provider: model.provider, model: model.id,
    answers: { approved: { type: "bool", probability: 0.9 } },
    stopReason: "stop", timestamp: 0,
  };
}

function writeCatalog(name, value) {
  mkdirSync(catalogRoot, { recursive: true });
  const modelsPath = join(catalogRoot, name);
  writeFileSync(modelsPath, JSON.stringify(value));
  return modelsPath;
}

async function createRuntime(modelsJson) {
  const runtime = modelsJson
    ? await ModelRuntime.create({
      modelsPath: writeCatalog(`parity-${Date.now()}-${Math.random().toString(16).slice(2)}.json`, modelsJson),
      allowModelNetwork: false,
    })
    : await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  for (const name of [
    "getModelsOfType", "getModelOfType", "getAllModels", "getAvailableOfType",
    "generateImages", "classify", "getError", "getAuth",
  ]) {
    if (typeof runtime[name] !== "function") {
      throw new Error(`Compiled Kotlin ModelRuntime does not provide ${name}`);
    }
  }
  return runtime;
}

function nativeOperations(id, models, extras = {}) {
  const chat = models.filter(model => (model.type ?? "chat") === "chat");
  return {
    id,
    auth: extras.auth ?? {
      apiKey: {
        name: `${id} key`,
        resolve: async ({ credential }) =>
          credential?.key ? { auth: { apiKey: credential.key }, source: "stored" } : undefined,
      },
    },
    getModels: () => chat,
    getAllModels: () => models,
    stream: extras.stream ?? (() => { throw new Error("chat dispatch"); }),
    streamSimple: extras.streamSimple ?? (() => { throw new Error("chat dispatch"); }),
    ...extras.provider,
  };
}

test("native image injection resolves auth, skips dispatch when unconfigured, and honours cancel", async () => {
  const runtime = await createRuntime();
  const calls = [];
  runtime.registerNativeProvider(nativeOperations("pixels", [imageModel("pixels", "flux")], {
    provider: {
      imageApis: ["test-images"],
      generateImages: async (model, _context, options) => {
        calls.push(options?.apiKey);
        return okImage(model);
      },
    },
  }));
  const model = runtime.getModelOfType("image", "pixels", "flux");
  assert.equal(runtime.getModelsOfType("image", "pixels")[0], model);
  const unconfigured = await runtime.generateImages(model, imageContext);
  assert.equal(unconfigured.stopReason, "error");
  assert.match(unconfigured.errorMessage, /not configured/);
  assert.deepEqual(calls, []);

  const controller = new AbortController();
  controller.abort();
  const cancelled = await runtime.generateImages(model, imageContext, { signal: controller.signal });
  assert.equal(cancelled.stopReason, "aborted");
  assert.deepEqual(calls, []);

  await runtime.setRuntimeApiKey("pixels", "sk-pixels");
  assert.deepEqual((await runtime.getAvailableOfType("image", "pixels")).map(entry => entry.id), ["flux"]);
  const result = await runtime.generateImages(model, imageContext);
  assert.equal(result.stopReason, "stop");
  assert.deepEqual(calls, ["sk-pixels"]);
});

test("chat entry points reject image models before provider dispatch", async () => {
  const runtime = await createRuntime();
  let chatDispatches = 0;
  const rejectDispatch = () => {
    chatDispatches += 1;
    throw new Error("image reached chat adapter");
  };
  runtime.registerNativeProvider(nativeOperations("hybrid", [imageModel("hybrid", "shared")], {
    stream: rejectDispatch,
    streamSimple: rejectDispatch,
    provider: {
      fetchDeferred: rejectDispatch,
      cancelDeferred: async () => rejectDispatch(),
      generateImages: async model => okImage(model),
    },
  }));
  await runtime.setRuntimeApiKey("hybrid", "sk-hybrid");
  const image = runtime.getModelOfType("image", "hybrid", "shared");
  if (typeof runtime.streamDeferred !== "function") {
    throw new Error("Compiled Kotlin ModelRuntime does not provide streamDeferred");
  }
  const handle = { provider: "hybrid", modelId: image.id, api: image.api, id: "response-1" };
  const results = [
    await runtime.stream(image, { messages: [] }).result(),
    await runtime.complete(image, { messages: [] }),
    await runtime.streamSimple(image, { messages: [] }).result(),
    await runtime.completeSimple(image, { messages: [] }),
    await runtime.streamDeferred(image, handle).result(),
    await runtime.fetchDeferred(image, handle),
  ];
  for (const result of results) {
    assert.equal(result.stopReason, "error");
    assert.match(result.errorMessage, /is not a chat model/);
  }
  await assert.rejects(() => runtime.cancelDeferred(image, handle), /is not a chat model/);
  assert.equal(chatDispatches, 0);
});

test("same id chat and image keep separate auth headers and overrides", async () => {
  const runtime = await createRuntime({
    providers: {
      split: {
        headers: { "X-Title": "runtime" },
        modelOverrides: { shared: { name: "Renamed chat", headers: { "X-Chat-Only": "yes" } } },
        imageModelOverrides: { shared: { name: "Renamed image" } },
      },
    },
  });
  runtime.registerNativeProvider(nativeOperations("split", [
    chatModel("split", "shared"),
    imageModel("split", "shared"),
  ], {
    stream: () => { throw new Error("unused"); },
    streamSimple: () => { throw new Error("unused"); },
    provider: { generateImages: async model => okImage(model), imageApis: ["test-images"] },
  }));
  await runtime.setRuntimeApiKey("split", "sk-split");
  const chat = runtime.getModel("split", "shared");
  const image = runtime.getModelOfType("image", "split", "shared");
  assert.equal(chat.name, "Renamed chat");
  assert.equal(image.name, "Renamed image");
  const chatAuth = await runtime.getAuth(chat);
  const imageAuth = await runtime.getAuth(image);
  assert.equal(imageAuth?.auth.apiKey, "sk-split");
  assert.equal(chatAuth?.auth.headers["X-Title"], "runtime");
  assert.equal(chatAuth?.auth.headers["X-Chat-Only"], "yes");
  assert.deepEqual(imageAuth?.auth.headers, { "X-Title": "runtime" });
  assert.equal(typeof runtime.getProvider("split").generateImages, "function");
});

test("models.json image defaults, classifier compat filter, and unknown classifier API", async () => {
  const runtime = await createRuntime({
    providers: {
      studio: {
        baseUrl: "https://studio.test/api/v1",
        apiKey: "studio-key",
        models: [{
          type: "image", id: "flux", api: "studio-images",
          cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
        }],
      },
      home: {
        baseUrl: "http://grace:4000/v1",
        api: "memory",
        apiKey: "home-key",
        compat: { supportsStore: false, imageInput: "state-image-urls" },
        models: [
          { id: "gemma4" },
          { type: "classifier", id: "gemma4", api: "home-score", contextWindow: 32768 },
        ],
      },
      typed: {
        apiKey: "typed-key",
        models: [{
          type: "classifier", id: "typo", api: "openai-decision",
          baseUrl: "https://x.test", contextWindow: 1000,
        }],
      },
    },
  });
  assert.equal(runtime.getError(), undefined);
  assert.deepEqual(runtime.getModels("studio"), []);
  assert.deepEqual(runtime.getModelOfType("image", "studio", "flux"), {
    type: "image", id: "flux", api: "studio-images",
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    provider: "studio", name: "flux", baseUrl: "https://studio.test/api/v1",
    input: ["text"], output: ["image"],
  });
  assert.equal(runtime.getModel("home", "gemma4")?.api, "memory");
  assert.equal(runtime.getModelOfType("classifier", "home", "gemma4")?.contextWindow, 32768);
  assert.deepEqual(runtime.getModelOfType("classifier", "home", "gemma4")?.compat, {
    imageInput: "state-image-urls",
  });
  assert.equal(typeof runtime.getProvider("typed").classify, "function");
  let fetched = 0;
  const unknown = await runtime.classify(
    runtime.getModelOfType("classifier", "typed", "typo"),
    classifierContext,
    { fetch: async () => { fetched += 1; return {}; } },
  );
  assert.equal(unknown.stopReason, "error");
  assert.match(unknown.errorMessage, /no classifier implementation for "openai-decision"/);
  assert.equal(fetched, 0);
});

test("classifier overrides stay off chat modelOverrides and keep input limits", async () => {
  const runtime = await createRuntime({
    providers: {
      scorer: {
        classifierModelOverrides: {
          judge: {
            name: "Judge renamed",
            contextWindow: 2000,
            inputLimits: { images: { maxPerRequest: 2 } },
            headers: { "X-Classifier": "yes" },
          },
        },
        modelOverrides: { judge: { name: "Chat name", headers: { "X-Chat": "yes" } } },
      },
    },
  });
  const seen = [];
  runtime.registerNativeProvider(nativeOperations("scorer", [
    classifierModel("scorer", "judge", { input: ["text", "image"] }),
  ], {
    provider: {
      classifierApis: ["test-classifier"],
      classify: async (model, _context, options) => {
        seen.push(options?.headers);
        return okClassify(model);
      },
    },
  }));
  const judge = runtime.getModelOfType("classifier", "scorer", "judge");
  assert.equal(judge.name, "Judge renamed");
  assert.equal(judge.contextWindow, 2000);
  assert.equal(judge.inputLimits?.images?.maxPerRequest, 2);
  await runtime.setRuntimeApiKey("scorer", "secret");
  assert.equal((await runtime.classify(judge, classifierContext)).stopReason, "stop");
  assert.equal(seen[0]["X-Classifier"], "yes");
  assert.equal(seen[0]["X-Chat"], undefined);
});

test("base classifier wins for a listed API before any model exists", async () => {
  const runtime = await createRuntime({
    providers: {
      native: {
        baseUrl: "https://native.test/v1",
        models: [{ type: "classifier", id: "jev", api: "listed-score", contextWindow: 1000 }],
      },
    },
  });
  const calls = [];
  runtime.registerNativeProvider(nativeOperations("native", [], {
    auth: { apiKey: { name: "Native key", resolve: async () => ({ auth: {} }) } },
    provider: {
      classifierApis: ["listed-score"],
      classify: async model => {
        calls.push(model.id);
        return { ...okClassify(model), answers: {} };
      },
    },
  }));
  const result = await runtime.classify(runtime.getModelOfType("classifier", "native", "jev"), classifierContext);
  assert.equal(result.errorMessage, undefined);
  assert.deepEqual(calls, ["jev"]);
});

test("API type mismatches fail closed once a native provider lists those APIs", async () => {
  const runtime = await createRuntime({
    providers: {
      studio: {
        baseUrl: "https://studio.test/api/v1",
        apiKey: "studio-key",
        models: [{ type: "image", id: "flux", api: "listed-score" }],
      },
      home: {
        baseUrl: "http://grace:4000/v1",
        apiKey: "home-key",
        models: [{ id: "my-score", api: "listed-score" }],
      },
      chatty: {
        baseUrl: "http://grace:4000/v1",
        apiKey: "home-key",
        models: [{ type: "classifier", id: "chatty", api: "listed-chat", contextWindow: 1000 }],
      },
      missing: {
        models: [{ type: "classifier", id: "next", contextWindow: 1000 }],
      },
    },
  });
  runtime.registerNativeProvider(nativeOperations("catalog-chat", [
    chatModel("catalog-chat", "plain", { api: "listed-chat" }),
  ], {
    stream: () => { throw new Error("unused"); },
    streamSimple: () => { throw new Error("unused"); },
    provider: { chatApis: ["listed-chat"] },
  }));
  runtime.registerNativeProvider(nativeOperations("catalog-score", [
    classifierModel("catalog-score", "plain", { api: "listed-score" }),
  ], {
    provider: { classifierApis: ["listed-score"], classify: async model => okClassify(model) },
  }));
  assert.match(runtime.getError(), /"listed-score" is a classifier API. Set "type": "classifier"./);
  assert.match(runtime.getError(), /"listed-chat" is a chat API. Remove "type" or set it to "chat"./);
  assert.match(runtime.getError(), /no "api" specified. Set it on the classifier model./);

  assert.throws(() => runtime.registerProvider("ext-chat", {
    baseUrl: "https://ext.test/v1",
    apiKey: "ext-key",
    api: "listed-score",
    models: [{ ...chatModel("ext-chat", "jev"), api: "listed-score" }],
  }), /"listed-score" is a classifier API. Set "type": "classifier"./);
});

test("chat-only composed providers do not gain image or classifier methods", async () => {
  const runtime = await createRuntime({
    providers: { plain: { headers: { "X-Title": "runtime" } } },
  });
  runtime.registerNativeProvider(nativeOperations("plain", [chatModel("plain", "chat")], {
    stream: () => { throw new Error("unused"); },
    streamSimple: () => { throw new Error("unused"); },
  }));
  const provider = runtime.getProvider("plain");
  assert.equal(provider.generateImages, undefined);
  assert.equal(provider.classify, undefined);
});
