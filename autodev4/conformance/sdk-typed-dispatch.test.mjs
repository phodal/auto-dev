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

const catalogRoot = fileURLToPath(new URL("../../build/typed-dispatch", import.meta.url));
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

function writeCatalog(name, value) {
  mkdirSync(catalogRoot, { recursive: true });
  const modelsPath = join(catalogRoot, name);
  writeFileSync(modelsPath, JSON.stringify(value));
  return modelsPath;
}

function hostProviders(calls) {
  return {
    getImagesApiProvider(api) {
      if (api !== "openrouter-images") return undefined;
      return {
        api,
        generateImages: async (model, _context, options) => {
          calls.push({ kind: "image", api, url: model.baseUrl, apiKey: options?.apiKey });
          return {
            api: model.api, provider: model.provider, model: model.id,
            output: [{ type: "image", data: "aGk=", mimeType: "image/png" }],
            stopReason: "stop", timestamp: 0,
          };
        },
      };
    },
    getClassifierApiProvider(api) {
      if (api !== "typesafe-system-one") return undefined;
      return {
        api,
        classify: async (model, _context, options) => {
          calls.push({ kind: "classifier", api, url: model.baseUrl, apiKey: options?.apiKey });
          return {
            api: model.api, provider: model.provider, model: model.id,
            answers: { approved: { type: "bool", probability: 0.8 } },
            stopReason: "stop", timestamp: 0,
          };
        },
      };
    },
  };
}

async function createRuntime(modelsJson, apiProviders) {
  const options = { modelsPath: null, allowModelNetwork: false, apiProviders };
  if (modelsJson) {
    options.modelsPath = writeCatalog(`dispatch-${Date.now()}-${Math.random().toString(16).slice(2)}.json`, modelsJson);
  }
  const runtime = await ModelRuntime.create(options);
  for (const name of ["generateImages", "classify", "getModelOfType"]) {
    if (typeof runtime[name] !== "function") {
      throw new Error(`Compiled Kotlin ModelRuntime does not provide ${name}`);
    }
  }
  return runtime;
}

test("custom catalog models use injected host image and classifier APIs", async () => {
  const calls = [];
  const runtime = await createRuntime({
    providers: {
      studio: {
        baseUrl: "https://studio.test/api/v1",
        apiKey: "studio-key",
        models: [{ type: "image", id: "flux", api: "openrouter-images" }],
      },
      home: {
        baseUrl: "http://grace:4000/v1",
        api: "openai-completions",
        apiKey: "home-key",
        models: [
          { id: "gemma4" },
          { type: "classifier", id: "gemma4", api: "typesafe-system-one", contextWindow: 32768 },
        ],
      },
    },
  }, hostProviders(calls));

  const image = await runtime.generateImages(runtime.getModelOfType("image", "studio", "flux"), imageContext);
  const classifier = await runtime.classify(runtime.getModelOfType("classifier", "home", "gemma4"), classifierContext);
  assert.equal(image.stopReason, "stop");
  assert.equal(classifier.stopReason, "stop");
  assert.deepEqual(calls, [
    { kind: "image", api: "openrouter-images", url: "https://studio.test/api/v1", apiKey: "studio-key" },
    { kind: "classifier", api: "typesafe-system-one", url: "http://grace:4000/v1", apiKey: "home-key" },
  ]);
});

test("extension models without maps fall back to the injected host", async () => {
  const calls = [];
  const runtime = await createRuntime(null, hostProviders(calls));
  runtime.registerProvider("ext-images", {
    baseUrl: "https://ext.test/v1",
    apiKey: "ext-key",
    models: [{
      type: "image", id: "flux", name: "Flux", api: "openrouter-images",
      input: ["text"], output: ["image"], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    }],
  });
  runtime.registerProvider("ext-jev", {
    baseUrl: "https://ext.test/v1",
    apiKey: "ext-key",
    models: [{
      type: "classifier", id: "jev", name: "Jev", api: "typesafe-system-one",
      input: ["text"], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow: 1000,
    }],
  });

  assert.equal((await runtime.generateImages(runtime.getModelOfType("image", "ext-images", "flux"), imageContext)).stopReason, "stop");
  assert.equal((await runtime.classify(runtime.getModelOfType("classifier", "ext-jev", "jev"), classifierContext)).stopReason, "stop");
  assert.deepEqual(calls.map(call => [call.kind, call.apiKey]), [["image", "ext-key"], ["classifier", "ext-key"]]);
});

test("native listed APIs win and unlisted APIs use the host", async () => {
  const calls = [];
  const nativeCalls = [];
  const runtime = await createRuntime({
    providers: {
      native: {
        models: [
          { type: "classifier", id: "listed", api: "native-score", baseUrl: "https://native.test/v1", contextWindow: 1000 },
          { type: "classifier", id: "hosted", api: "typesafe-system-one", baseUrl: "https://jev.test/v1", contextWindow: 1000 },
        ],
      },
    },
  }, hostProviders(calls));
  runtime.registerNativeProvider({
    id: "native",
    auth: { apiKey: { name: "Native key", resolve: async () => ({ auth: { apiKey: "native-key" } }) } },
    getModels: () => [],
    getAllModels: () => [],
    classifierApis: ["native-score"],
    classify: async model => {
      nativeCalls.push(model.id);
      return {
        api: model.api, provider: model.provider, model: model.id,
        answers: { approved: { type: "bool", probability: 0.9 } },
        stopReason: "stop", timestamp: 0,
      };
    },
  });

  assert.equal((await runtime.classify(runtime.getModelOfType("classifier", "native", "listed"), classifierContext)).stopReason, "stop");
  assert.equal((await runtime.classify(runtime.getModelOfType("classifier", "native", "hosted"), classifierContext)).stopReason, "stop");
  assert.deepEqual(nativeCalls, ["listed"]);
  assert.deepEqual(calls.map(call => call.api), ["typesafe-system-one"]);
});

test("unknown APIs stay closed and missing host injection does not invent a registry", async () => {
  const calls = [];
  const runtime = await createRuntime({
    providers: {
      studio: {
        baseUrl: "https://studio.test/api/v1",
        apiKey: "studio-key",
        models: [{ type: "image", id: "flux", api: "openrouter-images" }],
      },
    },
  }, hostProviders(calls));
  runtime.registerProvider("typed", {
    apiKey: "typed-key",
    models: [{
      type: "classifier", id: "typo", name: "Typo", api: "openai-decision",
      input: ["text"], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
      contextWindow: 1000, baseUrl: "https://x.test",
    }],
    classifiers: { "test-classifier": { classify: async () => ({ stopReason: "stop" }) } },
  });
  const unknown = await runtime.classify(runtime.getModelOfType("classifier", "typed", "typo"), classifierContext);
  assert.equal(unknown.stopReason, "error");
  assert.match(unknown.errorMessage, /no classifier implementation for "openai-decision"/);
  assert.equal(calls.length, 0);

  const bare = await createRuntime({
    providers: {
      studio: {
        baseUrl: "https://studio.test/api/v1",
        apiKey: "studio-key",
        models: [{ type: "image", id: "flux", api: "openrouter-images" }],
      },
    },
  });
  const missing = await bare.generateImages(bare.getModelOfType("image", "studio", "flux"), imageContext);
  assert.equal(missing.stopReason, "error");
  assert.match(missing.errorMessage, /does not support image generation|no image implementation/);
});
