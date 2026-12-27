import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const secretHeader = "fictional-catalog-header";
const secretKey = "fictional-host-key";
const chat = {
  provider: "local", id: "demo", name: "demo", api: "test", contextWindow: 4096,
  headers: { "X-Fictional-Auth": secretHeader }, apiKey: secretKey,
  cost: { input: 1, output: 1, cacheRead: 0, cacheWrite: 0 },
};
const classifier = {
  type: "classifier", id: "judge", name: "Judge", api: "test-classifier", provider: "scorer",
  baseUrl: "https://classifier.test/v1",
  headers: { "X-Fictional-Auth": secretHeader }, apiKey: secretKey,
  cost: { input: 1, output: 1, cacheRead: 0, cacheWrite: 0 },
};
const text = value => ({ type: "text", text: value });
const parameters = { type: "object", properties: {} };

function assistant(content, stopReason) {
  return {
    role: "assistant", model: chat.id, api: chat.api, provider: chat.provider,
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

function hostRuntime(catalog) {
  return {
    getModel: (provider, id) => catalog.find(entry => entry.provider === provider && entry.id === id && entry.type !== "classifier"),
    getModels: () => catalog.filter(entry => entry.type !== "classifier"),
    getAvailableSnapshot: () => catalog.filter(entry => entry.type !== "classifier"),
    getModelsOfType: (type, provider) => catalog.filter(entry =>
      (entry.type ?? "chat") === type && (provider == null || entry.provider === provider)),
    getModelOfType: (type, provider, id) => catalog.find(entry =>
      (entry.type ?? "chat") === type && entry.provider === provider && entry.id === id),
    async getAvailableOfType(type, provider) { return this.getModelsOfType(type, provider); },
    classify: async () => ({ stopReason: "stop", answers: { approved: { probability: 1 } } }),
    streamSimple() { throw new Error("Unexpected chat stream"); },
  };
}

function secrets(model) {
  return { headers: model?.headers?.["X-Fictional-Auth"] ?? null, apiKey: model?.apiKey ?? null };
}

test("extension callbacks see isolated models, catalog copies and readonly session snapshots", async t => {
  const cwd = await mkdtemp(join(workspace, "build", "sdk-readonly-context-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const catalog = [chat, classifier];
  const observed = {};
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      pi.registerCommand("probe", {
        description: "probe command context",
        handler(_args, ctx) {
          const options = ctx.getSystemPromptOptions();
          observed.command = {
            appendMessage: typeof ctx.sessionManager.appendMessage,
            promptModel: secrets(options.model),
            promptKeys: Object.keys(options.model ?? {}).sort(),
            promptModelSame: options.model === chat,
            ctxModel: ctx.model === undefined ? "absent" : secrets(ctx.model),
            registryFind: secrets(ctx.modelRegistry.find("local", "demo")),
          };
          if (options.model) options.model.id = "mutated-by-command";
        },
      });
      pi.on("session_start", (_event, ctx) => {
        const options = ctx.getSystemPromptOptions();
        observed.start = {
          promptModel: secrets(options.model),
          promptKeys: Object.keys(options.model ?? {}).sort(),
          registryFind: secrets(ctx.modelRegistry.find("local", "demo")),
        };
      });
      pi.on("before_agent_start", event => {
        observed.beforeStart = {
          ...secrets(event.systemPromptOptions?.model),
          keys: Object.keys(event.systemPromptOptions?.model ?? {}).sort(),
        };
      });
      pi.registerTool({
        name: "probe", label: "probe", description: "probe", parameters,
        async execute(_id, _args, _signal, _update, ctx) {
          const listed = ctx.modelRegistry.getModelOfType("classifier", "scorer", "judge");
          const options = ctx.getSystemPromptOptions?.();
          const leaf = ctx.sessionManager.getLeafEntry();
          if (leaf?.message) leaf.message.tampered = "from-tool";
          if (listed?.cost) listed.cost.input = 99;
          if (ctx.model) ctx.model.contextWindow = 1;
          observed.tool = {
            appendMessage: typeof ctx.sessionManager.appendMessage,
            ctxModel: secrets(ctx.model),
            ctxModelSame: ctx.model === chat,
            ctxWindow: ctx.model?.contextWindow,
            promptModel: secrets(options?.model),
            registryChat: secrets(ctx.modelRegistry.find("local", "demo")),
            registryClassifier: secrets(listed),
            catalogCostAfter: classifier.cost.input,
            leafTampered: leaf?.message?.tampered ?? null,
          };
          return { content: [text("ok")], details: {} };
        },
      });
    }],
  });

  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd),
    noTools: "builtin", model: chat, resourceLoader: loader,
    streamFn: streamOf("probe"), modelRuntime: hostRuntime(catalog),
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  assert.equal(session.model.id, "demo");
  assert.equal(session.model.apiKey, secretKey);
  await session.promptWithResult("/probe");
  assert.equal(session.model.id, "demo");
  assert.equal(session.model.contextWindow, 4096);
  chat.id = "demo";
  session.agent.state.model = chat;
  await session.prompt("go");

  assert.deepEqual(observed.start, {
    promptModel: { headers: null, apiKey: null },
    promptKeys: ["id", "name", "provider"],
    registryFind: { headers: null, apiKey: null },
  });
  assert.deepEqual(observed.command, {
    appendMessage: "undefined",
    promptModel: { headers: null, apiKey: null },
    promptKeys: ["id", "name", "provider"],
    promptModelSame: false,
    ctxModel: { headers: null, apiKey: null },
    registryFind: { headers: null, apiKey: null },
  });
  assert.deepEqual(observed.beforeStart, {
    headers: null, apiKey: null, keys: ["id", "name", "provider"],
  });
  assert.deepEqual(observed.tool, {
    appendMessage: "undefined",
    ctxModel: { headers: null, apiKey: null },
    ctxModelSame: false,
    ctxWindow: 4096,
    promptModel: { headers: null, apiKey: null },
    registryChat: { headers: null, apiKey: null },
    registryClassifier: { headers: null, apiKey: null },
    catalogCostAfter: 1,
    leafTampered: "from-tool",
  });
  assert.equal(session.model.id, "demo");
  assert.equal(session.model.contextWindow, 4096);
  assert.equal(session.model.apiKey, secretKey);
  assert.equal(String(session.systemPrompt).includes(secretHeader) || String(session.systemPrompt).includes(secretKey), false);
  assert.equal(session.sessionManager.getEntries().some(entry => entry.message?.tampered === "from-tool"), false);
  assert.equal(session.sessionManager.buildSessionProjection().messages.some(message => message.tampered === "from-tool"), false);
  assert.equal(session.messages.some(message => message.tampered === "from-tool"), false);
  assert.equal(classifier.cost.input, 1);

  const held = session.extensionRunner.createContext().modelRegistry.getModelOfType("classifier", "scorer", "judge");
  held.cost.input = 77;
  catalog[1] = { ...classifier, cost: { input: 2, output: 1, cacheRead: 0, cacheWrite: 0 } };
  assert.equal(held.cost.input, 77);
  assert.equal(session.extensionRunner.createContext().modelRegistry.getModelOfType("classifier", "scorer", "judge").cost.input, 2);
  catalog.pop();
  assert.throws(
    () => session.extensionRunner.createContext().modelRegistry.classify({ provider: "scorer", id: "judge" }, { state: { text: "good" } }),
    /Unknown classifier model scorer\/judge/,
  );
});
