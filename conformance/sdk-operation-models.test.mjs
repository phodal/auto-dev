import assert from "node:assert/strict";
import { test } from "node:test";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime is required");
}

const required = [
  "getModelsOfType", "getModelOfType", "getAllModels", "getAvailableOfType", "generateImages", "classify",
];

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
    id, name: id, api: "memory", provider, baseUrl: "https://chat.test/v1",
    input: ["text"], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000, maxTokens: 32, reasoning: false, ...extras,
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

function memoryStream(onRequest) {
  return (model, context, options) => {
    onRequest?.({ model, context, options });
    const message = {
      role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [{ type: "text", text: "chat" }], stopReason: "stop", timestamp: 1,
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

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

async function openRuntime() {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  for (const name of required) {
    if (typeof runtime[name] !== "function") {
      throw new Error(`Compiled Kotlin ModelRuntime does not provide ${name}`);
    }
  }
  return runtime;
}

test("typed catalog keeps chat, image and classifier models isolated by type", async () => {
  const runtime = await openRuntime();
  const chatCalls = [];
  runtime.registerNativeProvider({
    id: "hybrid",
    auth: { apiKey: { name: "hybrid", resolve: async () => ({ auth: { apiKey: "native-key" } }) } },
    getModels: () => [chatModel("hybrid", "shared")],
    getAllModels: () => [
      chatModel("hybrid", "shared"),
      imageModel("hybrid", "shared"),
      classifierModel("hybrid", "judge"),
    ],
    stream: memoryStream(request => chatCalls.push(request)),
    streamSimple: memoryStream(request => chatCalls.push(request)),
    images: { "test-images": { generateImages: async model => okImage(model) } },
    classifiers: { "test-classifier": { classify: async model => okClassify(model) } },
  });

  assert.deepEqual(runtime.getModels("hybrid").map(model => model.id), ["shared"]);
  assert.equal(runtime.getModel("hybrid", "shared")?.api, "memory");
  assert.equal(runtime.getModelOfType("image", "hybrid", "shared")?.type, "image");
  assert.equal(runtime.getModelOfType("classifier", "hybrid", "judge")?.type, "classifier");
  assert.equal(runtime.getModel("hybrid", "judge"), undefined);
  assert.deepEqual(runtime.getModelsOfType("image", "hybrid").map(model => model.id), ["shared"]);
  assert.deepEqual(runtime.getModelsOfType("classifier", "hybrid").map(model => model.id), ["judge"]);
  assert.equal(runtime.getAllModels("hybrid").length, 3);
  assert.equal(runtime.getModels("hybrid").every(model => (model.type ?? "chat") === "chat"), true);
  assert.deepEqual((await runtime.getAvailableOfType("image", "hybrid")).map(model => model.id), ["shared"]);
});

test("extension image and classifier calls stay off chat and keep model headers", async () => {
  const runtime = await openRuntime();
  const observed = [];
  const chatCalls = [];
  runtime.registerProvider("extension-operations", {
    api: "memory",
    apiKey: "extension-secret",
    models: [
      imageModel("ignored", "shared", { headers: { "X-Operation": "image" } }),
      classifierModel("ignored", "shared", { headers: { "X-Operation": "classifier" } }),
    ],
    streamSimple: memoryStream(request => chatCalls.push(request)),
    images: {
      "test-images": {
        generateImages: async (model, _context, options) => {
          observed.push({ apiKey: options?.apiKey, headers: options?.headers, type: model.type });
          return okImage(model);
        },
      },
    },
    classifiers: {
      "test-classifier": {
        classify: async (model, _context, options) => {
          observed.push({ apiKey: options?.apiKey, headers: options?.headers, type: model.type });
          return okClassify(model);
        },
      },
    },
  });

  const image = runtime.getModelOfType("image", "extension-operations", "shared");
  const classifier = runtime.getModelOfType("classifier", "extension-operations", "shared");
  assert.equal(runtime.getModels("extension-operations").length, 0);
  assert.equal((await runtime.generateImages(image, imageContext)).stopReason, "stop");
  assert.equal((await runtime.classify(classifier, classifierContext)).stopReason, "stop");
  assert.deepEqual(observed, [
    { apiKey: "extension-secret", headers: { "X-Operation": "image" }, type: "image" },
    { apiKey: "extension-secret", headers: { "X-Operation": "classifier" }, type: "classifier" },
  ]);
  assert.equal(chatCalls.length, 0);
});

test("same id chat and image dispatch stay on their own callbacks", async () => {
  const runtime = await openRuntime();
  const chatCalls = [];
  const imageCalls = [];
  runtime.registerProvider("split", {
    api: "memory",
    apiKey: "split-key",
    models: [
      chatModel("split", "shared", { headers: { "X-Chat": "yes" } }),
      imageModel("split", "shared", { headers: { "X-Operation": "image" } }),
    ],
    streamSimple: memoryStream(request => chatCalls.push(request)),
    images: {
      "test-images": {
        generateImages: async (model, _context, options) => {
          imageCalls.push({ type: model.type, api: model.api, headers: options?.headers, apiKey: options?.apiKey });
          return okImage(model);
        },
      },
    },
  });

  const chat = runtime.getModel("split", "shared");
  const image = runtime.getModelOfType("image", "split", "shared");
  assert.equal((await runtime.completeSimple(chat, { messages: [] })).stopReason, "stop");
  assert.equal((await runtime.generateImages(image, imageContext)).stopReason, "stop");
  assert.equal(chatCalls.length, 1);
  assert.equal(chatCalls[0].model.api, "memory");
  assert.deepEqual(imageCalls, [{
    type: "image", api: "test-images", headers: { "X-Operation": "image" }, apiKey: "split-key",
  }]);
});

test("chat entry points reject image models before provider dispatch", async () => {
  const runtime = await openRuntime();
  let chatDispatches = 0;
  const rejectDispatch = () => {
    chatDispatches += 1;
    throw new Error("image reached chat adapter");
  };
  runtime.registerNativeProvider({
    id: "pixels",
    auth: {
      apiKey: {
        name: "pixels",
        resolve: async ({ credential }) =>
          credential?.key ? { auth: { apiKey: credential.key } } : undefined,
      },
    },
    getModels: () => [],
    getAllModels: () => [imageModel("pixels", "flux")],
    stream: rejectDispatch,
    streamSimple: rejectDispatch,
    images: { "test-images": { generateImages: async model => okImage(model) } },
  });

  const image = runtime.getModelOfType("image", "pixels", "flux");
  const results = [
    await runtime.stream(image, { messages: [] }).result(),
    await runtime.complete(image, { messages: [] }),
    await runtime.streamSimple(image, { messages: [] }).result(),
    await runtime.completeSimple(image, { messages: [] }),
  ];
  for (const result of results) {
    assert.equal(result.stopReason, "error");
    assert.match(result.errorMessage, /is not a chat model/);
  }
  assert.equal(chatDispatches, 0);

  const unconfigured = await runtime.generateImages(image, imageContext);
  assert.equal(unconfigured.stopReason, "error");
  assert.match(unconfigured.errorMessage, /not configured/);

  const controller = new AbortController();
  controller.abort();
  const cancelled = await runtime.generateImages(image, imageContext, { signal: controller.signal });
  assert.equal(cancelled.stopReason, "aborted");

  const generated = await runtime.generateImages(image, imageContext, { apiKey: "sk-pixels" });
  assert.equal(generated.stopReason, "stop");
  assert.deepEqual((await runtime.getAvailableOfType("image", "pixels")).map(model => model.id), []);
  runtime.registerProvider("ready-pixels", {
    apiKey: "ready-key",
    models: [imageModel("ready-pixels", "flux")],
    images: { "test-images": { generateImages: async model => okImage(model) } },
  });
  assert.deepEqual((await runtime.getAvailableOfType("image", "ready-pixels")).map(model => model.id), ["flux"]);
});

test("missing implementations fail closed and classifier image input is checked", async () => {
  const runtime = await openRuntime();
  let fetched = 0;
  runtime.registerProvider("bare", {
    apiKey: "bare-key",
    models: [imageModel("bare", "flux", { api: "openrouter-images" })],
  });
  const missing = await runtime.generateImages(
    runtime.getModelOfType("image", "bare", "flux"),
    imageContext,
    { fetch: async () => { fetched += 1; return {}; } },
  );
  assert.equal(missing.stopReason, "error");
  assert.match(missing.errorMessage, /does not support image generation|no image implementation/);
  assert.equal(fetched, 0);

  runtime.registerProvider("typed", {
    apiKey: "typed-key",
    models: [
      classifierModel("typed", "judge"),
      classifierModel("typed", "typo", { api: "openai-decision" }),
    ],
    classifiers: {
      "test-classifier": { classify: async model => okClassify(model) },
    },
  });
  const judge = runtime.getModelOfType("classifier", "typed", "judge");
  const imageInput = await runtime.classify(judge, {
    ...classifierContext,
    images: [{ type: "image", data: "cG5n", mimeType: "image/png" }],
  });
  assert.equal(imageInput.stopReason, "error");
  assert.match(imageInput.errorMessage, /does not accept image input/);

  const unknown = await runtime.classify(
    runtime.getModelOfType("classifier", "typed", "typo"),
    classifierContext,
    { fetch: async () => { fetched += 1; return {}; } },
  );
  assert.equal(unknown.stopReason, "error");
  assert.match(unknown.errorMessage, /no classifier implementation for "openai-decision"/);
  assert.equal(fetched, 0);

  const chat = chatModel("typed", "judge");
  const wrong = await runtime.generateImages(chat, imageContext);
  assert.equal(wrong.stopReason, "error");
  assert.match(wrong.errorMessage, /is not an image model/);
});

test("named registration replaces undeclared models of every operation", async () => {
  const runtime = await openRuntime();
  runtime.registerNativeProvider({
    id: "mixed",
    auth: { apiKey: { name: "mixed", resolve: async () => ({ auth: {} }) } },
    getModels: () => [chatModel("mixed", "built-in-chat")],
    getAllModels: () => [
      chatModel("mixed", "built-in-chat"),
      imageModel("mixed", "built-in-image"),
      classifierModel("mixed", "built-in-classifier"),
    ],
    streamSimple: memoryStream(),
    images: { "test-images": { generateImages: async model => okImage(model) } },
    classifiers: { "test-classifier": { classify: async model => okClassify(model) } },
  });
  runtime.registerProvider("mixed", {
    api: "memory",
    apiKey: "extension-secret",
    models: [chatModel("mixed", "extension-chat", { baseUrl: "https://chat-proxy.test/v1" })],
    streamSimple: memoryStream(),
  });
  assert.deepEqual(runtime.getAllModels("mixed").map(model => [model.type ?? "chat", model.id]), [
    ["chat", "extension-chat"],
  ]);
  assert.equal(runtime.getModel("mixed", "extension-chat")?.baseUrl, "https://chat-proxy.test/v1");
  assert.deepEqual(runtime.getModelsOfType("image", "mixed"), []);
  assert.deepEqual(runtime.getModelsOfType("classifier", "mixed"), []);
});
