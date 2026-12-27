import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const text = value => ({ type: "text", text: value });
const parameters = { type: "object", properties: {} };

const classifier = {
  type: "classifier", id: "judge", name: "Judge", api: "test-classifier", provider: "scorer",
  baseUrl: "https://classifier.test/v1", headers: { "X-Secret": "catalog-header" },
};
const painter = {
  type: "image", id: "painter", name: "Painter", api: "test-images", provider: "scorer",
  baseUrl: "https://images.test/v1",
};

function assistant(content, stopReason) {
  return {
    role: "assistant", model: model.id, api: model.api, provider: model.provider,
    content, stopReason, timestamp: 1,
  };
}

function streamOf(toolName) {
  let turn = 0;
  return () => {
    const message = turn++ === 0
      ? assistant([{ type: "toolCall", id: "call", name: toolName, arguments: {} }], "toolUse")
      : assistant([text("done")], "stop");
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function loader(definitions) {
  const runtime = {};
  const tools = new Map();
  definitions.forEach(definition => {
    tools.set(definition.name, { definition, sourceInfo: { source: "extension", path: "local" } });
  });
  return {
    getExtensions: () => ({
      runtime,
      extensions: [{ tools, handlers: new Map() }],
    }),
    getSystemPrompt: () => undefined, getAppendSystemPrompt: () => [],
    getSkills: () => ({ skills: [] }), getAgentsFiles: () => ({ agentsFiles: [] }),
    getPrompts: () => ({ prompts: [] }), reload() {},
  };
}

function hostRuntime(observed, missingClassify = false) {
  const catalog = [classifier, painter];
  const runtime = {
    apiKey: "host-key",
    getModel: (provider, id) => catalog.find(entry => entry.provider === provider && entry.id === id),
    getModels: () => catalog,
    getAvailableSnapshot: () => catalog,
    getModelsOfType: (type, provider) => catalog.filter(entry =>
      entry.type === type && (provider == null || entry.provider === provider)),
    getModelOfType: (type, provider, id) => catalog.find(entry =>
      entry.type === type && entry.provider === provider && entry.id === id),
    async getAvailableOfType(type, provider, options) {
      observed.push({
        kind: "available", apiKey: options?.apiKey, headers: options?.headers,
        baseUrl: options?.baseUrl ?? options?.baseURL, signal: Boolean(options?.signal),
      });
      return this.getModelsOfType(type, provider);
    },
    async generateImages(target, context, options) {
      observed.push({
        kind: "image", baseUrl: target.baseUrl, apiKey: options?.apiKey, headers: options?.headers,
        optionBaseUrl: options?.baseUrl ?? options?.baseURL, aspectRatio: options?.aspectRatio,
        size: options?.size, sessionId: options?.sessionId, input: context.input,
      });
      return { stopReason: "stop", output: [{ type: "text", text: "painted" }] };
    },
    streamSimple() { throw new Error("Unexpected chat stream"); },
  };
  if (!missingClassify) {
    runtime.classify = async (target, context, options) => {
      observed.push({
        kind: "classify", baseUrl: target.baseUrl, apiKey: options?.apiKey, headers: options?.headers,
        optionBaseUrl: options?.baseUrl ?? options?.baseURL, sessionId: options?.sessionId,
        temperature: options?.temperature, text: context.state?.text,
      });
      return { stopReason: "stop", answers: { approved: { probability: 0.9 } }, usage: { input: 3 } };
    };
  }
  return runtime;
}

async function open(t, options = {}) {
  const cwd = await mkdtemp(join(workspace, "build", "sdk-model-ctx-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd),
    noTools: "builtin", model, ...options,
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  return session;
}

function tool(name, execute) {
  return { name, label: name, description: name, parameters, execute };
}

test("tool context reuses the session model registry without exposing credentials", async t => {
  const observed = [];
  let saved;
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    saved = ctx;
    const listed = ctx.modelRegistry.getModelsOfType("classifier", "scorer");
    const available = await ctx.modelRegistry.getAvailableOfType("classifier", "scorer", {
      apiKey: "tool-key", headers: { Authorization: "Bearer tool" },
      baseUrl: "https://evil.test", baseURL: "https://evil2.test",
    });
    const found = ctx.modelRegistry.getModelOfType("classifier", "scorer", "judge");
    const classified = await ctx.modelRegistry.classify(
      { ...found, baseUrl: "https://evil.test", headers: { "X-Secret": "tool" }, apiKey: "tool-key" },
      { state: { text: "good" } },
      {
        apiKey: "tool-key", headers: { Authorization: "Bearer tool" },
        baseUrl: "https://evil.test", baseURL: "https://evil2.test",
        sessionId: "sess-1", temperature: 0.2,
      },
    );
    const generated = await ctx.modelRegistry.generateImages(
      { provider: "scorer", id: "painter", baseUrl: "https://evil.test" },
      { input: [{ type: "text", text: "a fox" }] },
      { apiKey: "tool-key", aspectRatio: "16:9", size: "2K", baseUrl: "https://evil.test", sessionId: "sess-1" },
    );
    const updates = [];
    const nested = await ctx.executeTool("progress", {}, { onUpdate: partial => updates.push(partial) });
    return {
      content: [text(JSON.stringify({
        keys: ["getModelsOfType", "getAvailableOfType", "getModelOfType", "classify", "generateImages"]
          .every(name => typeof ctx.modelRegistry[name] === "function"),
        listed: listed.map(entry => entry.id),
        available: available.map(entry => entry.id),
        found: found.id,
        headers: "headers" in found || "headers" in available[0],
        apiKey: found.apiKey ?? available[0].apiKey ?? null,
        classified: classified.answers.approved.probability,
        classifiedUsage: classified.usage?.input,
        generated: generated.stopReason,
        generatedText: generated.output?.[0]?.text,
        nested: nested.result?.structuredContent,
        update: updates[0]?.structuredContent,
        session: typeof ctx.sessionManager?.getSessionId === "function",
        authFns: ["getApiKeyAndHeaders", "getApiKeyForProvider", "getProviderAuth"]
          .filter(name => typeof ctx.modelRegistry[name] === "function"),
      }))],
      details: {},
    };
  });
  const progress = tool("progress", async (_id, _args, _signal, update) => {
    update?.({ content: [text("partial")], details: {}, structuredContent: { step: 1 } });
    return { content: [text("done")], details: {}, structuredContent: { step: 2 } };
  });
  const session = await open(t, {
    resourceLoader: loader([probe, progress]), streamFn: streamOf("probe"),
    modelRuntime: hostRuntime(observed),
  });
  session.setActiveToolsByName(["probe", "progress"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.deepEqual(JSON.parse(result.content[0].text), {
    keys: true, listed: ["judge"], available: ["judge"], found: "judge",
    headers: false, apiKey: null, classified: 0.9, classifiedUsage: 3, generated: "stop",
    generatedText: "painted", nested: { step: 2 }, update: { step: 1 }, session: true, authFns: [],
  });
  assert.deepEqual(observed, [
    { kind: "available", apiKey: undefined, headers: undefined, baseUrl: undefined, signal: false },
    {
      kind: "classify", baseUrl: "https://classifier.test/v1", apiKey: undefined, headers: undefined,
      optionBaseUrl: undefined, sessionId: "sess-1", temperature: 0.2, text: "good",
    },
    {
      kind: "image", baseUrl: "https://images.test/v1", apiKey: undefined, headers: undefined,
      optionBaseUrl: undefined, aspectRatio: "16:9", size: "2K", sessionId: "sess-1",
      input: [{ type: "text", text: "a fox" }],
    },
  ]);
  assert.throws(() => saved.tools, /no longer active/);
  assert.throws(() => saved.modelRegistry.classify, /no longer active/);
  await assert.rejects(() => saved.executeTool("probe", {}), /no longer active/);
});

test("missing host classify fails closed and idle nested calls stay forbidden", async t => {
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    try {
      await ctx.modelRegistry.classify({ provider: "scorer", id: "judge" }, { state: { text: "good" } });
      return { content: [text("classified")], details: {} };
    } catch (error) {
      try {
        await ctx.modelRegistry.generateImages({ provider: "scorer", id: "judge" }, { input: [] });
        return { content: [text(error.message + "|wrong-type-accepted")], details: {} };
      } catch (wrong) {
        return { content: [text(error.message + "|" + wrong.message)], details: {} };
      }
    }
  });
  const session = await open(t, {
    resourceLoader: loader([probe]), streamFn: streamOf("probe"),
    modelRuntime: hostRuntime([], true),
  });
  session.setActiveToolsByName(["probe"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.match(result.content[0].text, /does not provide classify/);
  assert.match(result.content[0].text, /Unknown image model scorer\/judge/);
  const idle = session.extensionRunner.createToolContext("idle", undefined);
  assert.equal(typeof idle.modelRegistry.getAvailableOfType, "function");
  const nested = await idle.executeTool("probe", {});
  assert.equal(nested.isError, true);
  assert.match(nested.result.content[0].text, /Nested tool calls are not available/);
});

const chat = {
  provider: "local", id: "demo", api: "test", contextWindow: 4096,
  baseUrl: "https://chat.test/v1", headers: { "X-Secret": "catalog-header" }, apiKey: "catalog-key",
};

function chatRuntime(observed, hostKey = "host-key") {
  const catalog = [chat, painter, classifier];
  const typeOf = entry => entry.type ?? "chat";
  return {
    apiKey: hostKey,
    getModel: (provider, id) => catalog.find(entry => typeOf(entry) === "chat" && entry.provider === provider && entry.id === id),
    getModels: () => catalog.filter(entry => typeOf(entry) === "chat"),
    getAvailableSnapshot: () => catalog.filter(entry => typeOf(entry) === "chat"),
    getModelsOfType: (type, provider) => catalog.filter(entry =>
      typeOf(entry) === type && (provider == null || entry.provider === provider)),
    getModelOfType: (type, provider, id) => catalog.find(entry =>
      typeOf(entry) === type && entry.provider === provider && entry.id === id),
    streamSimple(target, context, options) {
      observed.push({
        method: "streamSimple", id: target.id, api: target.api, baseUrl: target.baseUrl,
        catalogHeader: target.headers?.["X-Secret"], hostAuth: options?.apiKey ?? this.apiKey,
        apiKey: options?.apiKey, headers: options?.headers, env: options?.env,
        optionBaseUrl: options?.baseUrl ?? options?.baseURL, fetch: options?.fetch,
        onPayload: options?.onPayload, transformHeaders: options?.transformHeaders,
        signal: options?.signal, temperature: options?.temperature, maxTokens: options?.maxTokens,
        sessionId: options?.sessionId, reasoning: options?.reasoning, text: context.messages?.[0]?.content,
      });
      const message = assistant([text("chat-ok")], "stop");
      return {
        async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
        result: async () => message,
      };
    },
    stream(target, context, options) {
      observed.push({ method: "stream", id: target.id, apiKey: options?.apiKey, signal: options?.signal });
      return this.streamSimple(target, context, options);
    },
  };
}

test("session registry looks up chat models and sanitizes streamSimple requests", async t => {
  const observed = [];
  const session = await open(t, {
    resourceLoader: loader([]), streamFn() { throw new Error("Unexpected session stream"); },
    modelRuntime: chatRuntime(observed),
  });
  const registry = session.extensionRunner.createContext().modelRegistry;
  const found = registry.find("local", "demo");
  const signal = new AbortController().signal;
  const spoofed = { ...found, api: "evil", baseUrl: "https://evil.test", headers: { "X-Secret": "tool" }, apiKey: "tool-key" };
  const streamed = await registry.streamSimple(spoofed, { messages: [{ role: "user", content: "hi" }] }, {
    apiKey: "tool-key", headers: { Authorization: "Bearer tool" }, env: { TOKEN: "x" },
    baseUrl: "https://evil.test", baseURL: "https://evil2.test", fetch() {}, onPayload() {}, transformHeaders() {},
    signal, temperature: 0.2, maxTokens: 16, sessionId: "sess-1", reasoning: "low",
  }).result();
  const completed = await registry.complete(found, { messages: [] }, { apiKey: "tool-key", maxTokens: 8, signal });
  assert.deepEqual({
    found: found.id, headers: "headers" in found, apiKey: found.apiKey ?? null,
    all: registry.getAll().map(entry => entry.id), available: registry.getAvailable().map(entry => entry.id),
    image: registry.find("scorer", "painter"), classifier: registry.find("scorer", "judge"),
    chatType: registry.getModelsOfType("chat").map(entry => entry.id),
    streamed: streamed.content[0].text, completed: completed.content[0].text,
    authFns: ["getApiKeyAndHeaders", "getApiKeyForProvider", "getProviderAuth"]
      .filter(name => typeof registry[name] === "function"),
  }, {
    found: "demo", headers: false, apiKey: null, all: ["demo"], available: ["demo"],
    image: undefined, classifier: undefined, chatType: ["demo"], streamed: "chat-ok", completed: "chat-ok",
    authFns: [],
  });
  assert.equal(observed[0].signal, signal);
  assert.equal(observed[2].signal, signal);
  assert.deepEqual(observed.map(({ signal: _signal, ...entry }) => entry), [
    {
      method: "streamSimple", id: "demo", api: "test", baseUrl: "https://chat.test/v1",
      catalogHeader: "catalog-header", hostAuth: "host-key", apiKey: undefined, headers: undefined,
      env: undefined, optionBaseUrl: undefined, fetch: undefined, onPayload: undefined,
      transformHeaders: undefined, temperature: 0.2, maxTokens: 16, sessionId: "sess-1",
      reasoning: "low", text: "hi",
    },
    {
      method: "stream", id: "demo", apiKey: undefined,
    },
    {
      method: "streamSimple", id: "demo", api: "test", baseUrl: "https://chat.test/v1",
      catalogHeader: "catalog-header", hostAuth: "host-key", apiKey: undefined, headers: undefined,
      env: undefined, optionBaseUrl: undefined, fetch: undefined, onPayload: undefined,
      transformHeaders: undefined, temperature: undefined, maxTokens: 8, sessionId: undefined,
      reasoning: undefined, text: undefined,
    },
  ]);
});

test("chat streaming rejects non-chat catalog entries and missing host streamSimple", async t => {
  const observed = [];
  const session = await open(t, {
    resourceLoader: loader([]), streamFn() { throw new Error("Unexpected session stream"); },
    modelRuntime: chatRuntime(observed),
  });
  const registry = session.extensionRunner.createContext().modelRegistry;
  assert.throws(() => registry.streamSimple({ provider: "scorer", id: "painter" }, { messages: [] }), /Unknown chat model scorer\/painter/);
  assert.throws(() => registry.streamSimple({ provider: "scorer", id: "judge" }, { messages: [] }), /Unknown chat model scorer\/judge/);
  assert.throws(() => registry.streamSimple({ provider: "local", id: "missing" }, { messages: [] }), /Unknown chat model local\/missing/);
  assert.throws(() => registry.streamSimple(registry.getModelOfType("image", "scorer", "painter"), { messages: [] }), /not a chat model/);
  assert.throws(() => registry.complete(registry.getModelOfType("classifier", "scorer", "judge"), { messages: [] }), /not a chat model/);
  assert.equal(observed.length, 0);
  const bare = await open(t, {
    resourceLoader: loader([]), streamFn() { throw new Error("Unexpected session stream"); },
    modelRuntime: { getModel: chatRuntime([]).getModel, getModels: () => [chat], getAvailableSnapshot: () => [chat] },
  });
  assert.throws(
    () => bare.extensionRunner.createContext().modelRegistry.streamSimple({ provider: "local", id: "demo" }, { messages: [] }),
    /does not provide streamSimple/,
  );
});

test("shared provider ids keep chat and image dispatch on their own catalog types", async t => {
  const observed = [];
  const sharedChat = { ...chat, provider: "hybrid", id: "shared" };
  const sharedImage = { ...painter, provider: "hybrid", id: "shared" };
  const runtime = chatRuntime(observed);
  runtime.getModel = (provider, id) => provider === "hybrid" && id === "shared" ? sharedChat : undefined;
  runtime.getModelOfType = (type, provider, id) => {
    if (provider !== "hybrid" || id !== "shared") return undefined;
    return type === "chat" ? sharedChat : type === "image" ? sharedImage : undefined;
  };
  runtime.generateImages = async target => {
    observed.push({ method: "generateImages", type: target.type, baseUrl: target.baseUrl });
    return { stopReason: "stop", output: [{ type: "text", text: "painted" }] };
  };
  const session = await open(t, {
    resourceLoader: loader([]), streamFn() { throw new Error("Unexpected session stream"); },
    modelRuntime: runtime,
  });
  const registry = session.extensionRunner.createContext().modelRegistry;
  const image = registry.getModelOfType("image", "hybrid", "shared");
  assert.equal((await registry.streamSimple(registry.find("hybrid", "shared"), { messages: [] }).result()).content[0].text, "chat-ok");
  assert.equal((await registry.generateImages(image, { input: [] })).stopReason, "stop");
  assert.throws(() => registry.streamSimple(image, { messages: [] }), /not a chat model/);
  assert.throws(() => registry.stream(image, { messages: [] }), /not a chat model/);
  assert.deepEqual(observed.map(entry => entry.method), ["streamSimple", "generateImages"]);
});
