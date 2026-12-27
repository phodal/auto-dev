import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ExtensionRunner, createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import {
  JsModelRuntime, jsSessionInMemory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

const extensionActions = {
  sendMessage() {},
  sendUserMessage() {},
  appendEntry() {},
  appendUsage() {},
  setSessionName() {},
  getSessionName() { return undefined; },
  setLabel() {},
  getActiveTools() { return []; },
  getAllTools() { return []; },
  getSettings() { return {}; },
  setActiveTools() {},
  refreshTools() {},
  getCommands() { return []; },
  async setModel() { return false; },
  getThinkingLevel() { return "off"; },
  setThinkingLevel() {},
};

const extensionContextActions = {
  getModel() { return undefined; },
  isIdle() { return true; },
  isProjectTrusted() { return true; },
  getSignal() { return undefined; },
  abort() {},
  hasPendingMessages() { return false; },
  shutdown() {},
  getContextUsage() { return undefined; },
  compact() {},
  getSystemPrompt() { return ""; },
  getScopedModels() { return []; },
};

const providerModelConfig = {
  baseUrl: "https://provider.test/v1",
  apiKey: "provider-test-key",
  api: "openai-completions",
  models: [{
    id: "instant-model",
    name: "Instant Model",
    reasoning: false,
    input: ["text"],
    cost: {
      input: 1, output: 2, cacheRead: 0.1, cacheWrite: 1.25,
      tiers: [{ inputTokensAbove: 272000, input: 2, output: 3, cacheRead: 0.2, cacheWrite: 2.5 }],
    },
    contextWindow: 128000,
    maxTokens: 4096,
  }],
};

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-runner-context-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function openRunner(t, factories = []) {
  if (typeof ExtensionRunner !== "function") {
    throw new Error("ExtensionRunner must be a thin adapter over compiled Kotlin JsRunnerContext");
  }
  const cwd = await fixture(t);
  const loader = await createExtensionResourceLoader({ cwd, factories });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  const sessionManager = jsSessionInMemory(cwd);
  const modelRegistry = new JsModelRuntime({});
  await modelRegistry.startup();
  const runner = new ExtensionRunner(result.extensions, result.runtime, cwd, sessionManager, modelRegistry);
  t.after(() => runner.release?.() ?? runner.invalidate?.());
  return { cwd, loader, result, sessionManager, modelRegistry, runner };
}

test("scopedModels stay empty before bind and then read the live context action", async t => {
  const { runner } = await openRunner(t);
  const early = runner.createContext();
  assert.deepEqual(early.scopedModels, []);

  const scoped = [{ model: { id: "scoped-test", provider: "local" }, thinkingLevel: "high" }];
  runner.bindCore(extensionActions, { ...extensionContextActions, getScopedModels: () => scoped });
  assert.equal(runner.createContext().scopedModels[0].model.id, "scoped-test");
  assert.equal(runner.createContext().scopedModels[0].thinkingLevel, "high");
  assert.equal(early.scopedModels[0].model.id, "scoped-test");
});

test("createContext exposes signal, default print mode, project trust and bound UI", async t => {
  const { runner } = await openRunner(t);
  const controller = new AbortController();
  runner.bindCore(extensionActions, {
    ...extensionContextActions,
    getSignal: () => controller.signal,
    isProjectTrusted: () => false,
  });

  const ctx = runner.createContext();
  assert.equal(ctx.signal, controller.signal);
  assert.equal(ctx.signal.aborted, false);
  controller.abort();
  assert.equal(ctx.signal.aborted, true);
  assert.equal(ctx.mode, "print");
  assert.equal(ctx.hasUI, false);
  assert.equal(ctx.isProjectTrusted(), false);

  runner.setUIContext({ notify() {} }, "rpc");
  assert.equal(runner.createContext().mode, "rpc");
  assert.equal(runner.createContext().hasUI, true);

  runner.setUIContext({ notify() {} }, "tui");
  assert.equal(runner.createContext().mode, "tui");
  assert.equal(runner.createContext().hasUI, true);
});

test("command context forwards fork options to the bound handler", async t => {
  const { runner } = await openRunner(t);
  const calls = [];
  runner.bindCommandContext({
    waitForIdle: async () => {},
    newSession: async () => ({ cancelled: false }),
    fork: async (entryId, options) => {
      calls.push([entryId, options]);
      return { cancelled: false };
    },
    navigateTree: async () => ({ cancelled: false }),
    switchSession: async () => ({ cancelled: false }),
    reload: async () => {},
  });

  const commandContext = runner.createCommandContext();
  await commandContext.fork("entry-1");
  await commandContext.fork("entry-2", { position: "at" });
  assert.deepEqual(calls, [["entry-1", undefined], ["entry-2", { position: "at" }]]);
  assert.equal(typeof commandContext.getSystemPromptOptions, "function");
  assert.equal(typeof runner.createContext().newSession, "undefined");
});

test("pre-bind unregister removes queued providers and bindCore reports invalid registrations", async t => {
  const { result, modelRegistry, runner } = await openRunner(t);
  const errors = [];
  if (typeof runner.onError !== "function") {
    throw new Error("ExtensionRunner.onError must forward runtime.reportError from JsRunnerContext.bindCore");
  }
  runner.onError(error => errors.push(`${error.extensionPath}: ${error.error}`));

  result.runtime.registerProvider("queued-provider", providerModelConfig);
  result.runtime.registerProvider("queued-provider", {
    ...providerModelConfig,
    models: [{
      id: "instant-model-2", name: "Instant Model 2", reasoning: false, input: ["text"],
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
      contextWindow: 128000, maxTokens: 4096,
    }],
  });
  assert.equal(result.runtime.pendingProviderRegistrations.length, 2);
  result.runtime.unregisterProvider("queued-provider");
  assert.equal(result.runtime.pendingProviderRegistrations.length, 0);

  result.runtime.registerProvider("broken-provider", {
    streamSimple() { throw new Error("should not run"); },
  }, "/tmp/broken-extension.ts");
  runner.bindCore(extensionActions, extensionContextActions);
  assert.deepEqual(errors, [
    '/tmp/broken-extension.ts: Provider broken-provider: "api" is required when registering streamSimple.',
  ]);
  assert.equal(result.runtime.pendingProviderRegistrations.length, 0);
  await modelRegistry.refresh({ allowNetwork: false });
});

test("post-bind provider registration takes effect on the host registry and public context view", async t => {
  const { result, modelRegistry, runner } = await openRunner(t);
  runner.bindCore(extensionActions, extensionContextActions);
  assert.equal(result.runtime.pendingProviderRegistrations.length, 0);

  result.runtime.registerProvider("instant-provider", providerModelConfig);
  assert.equal(result.runtime.pendingProviderRegistrations.length, 0);
  assert.deepEqual(modelRegistry.getModel("instant-provider", "instant-model")?.cost.tiers, [
    { inputTokensAbove: 272000, input: 2, output: 3, cacheRead: 0.2, cacheWrite: 2.5 },
  ]);
  const visible = runner.createContext().modelRegistry.find("instant-provider", "instant-model");
  assert.equal(visible.id, "instant-model");
  assert.equal(visible.apiKey, undefined);
  assert.equal(visible.headers, undefined);

  result.runtime.unregisterProvider("instant-provider");
  assert.equal(modelRegistry.getModel("instant-provider", "instant-model"), undefined);
});

test("binding copies actions, keeps session reads readonly and revokes captured calls", async t => {
  const { cwd, result, runner, sessionManager } = await openRunner(t);
  assert.throws(() => result.runtime.getActiveTools(), /runtime not initialized/);
  const held = runner.createContext();
  runner.bindCore({
    ...extensionActions,
    getActiveTools: () => ["echo"],
    getThinkingLevel: () => "low",
  }, {
    ...extensionContextActions,
    getModel: () => ({
      provider: "local", id: "demo", name: "demo", apiKey: "fictional-host-key",
      headers: { "X-Fictional-Auth": "fictional-catalog-header" },
    }),
    getSystemPrompt: () => "ready",
  });

  assert.deepEqual(result.runtime.getActiveTools(), ["echo"]);
  const ctx = runner.createContext();
  assert.equal(ctx.cwd, cwd);
  assert.equal(ctx.thinkingLevel, "low");
  assert.equal(ctx.getSystemPrompt(), "ready");
  assert.equal(ctx.model.id, "demo");
  assert.equal(ctx.model.apiKey, undefined);
  assert.equal(ctx.sessionManager.appendMessage, undefined);
  assert.equal(ctx.sessionManager.getCwd(), sessionManager.getCwd());
  assert.equal(held.thinkingLevel, "low");
  assert.equal(held.getSystemPrompt(), "ready");

  if (typeof runner.release !== "function" && typeof runner.invalidate !== "function") {
    throw new Error("ExtensionRunner must expose release or invalidate so JsRunnerContext can revoke calls");
  }
  if (typeof runner.release === "function") runner.release();
  else runner.invalidate();
  assert.throws(() => held.isIdle(), /stale/);
  assert.throws(() => held.getSystemPrompt(), /stale/);
  assert.throws(() => result.runtime.getActiveTools(), /stale/);
});
