import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const apiKeys = [
  "appendEntry", "appendUsage", "events", "getActiveTools", "getAllTools", "getCommands", "getFlag",
  "getMcpServers", "getPendingNamespaces", "getSessionName", "getSettings", "getThinkingLevel", "on", "onDispose", "registerCommand", "registerEntryRenderer",
  "registerFlag", "registerMarkdownTransformer", "registerMcpServer", "registerMessageRenderer", "registerPendingNamespace", "registerProvider", "registerShortcut",
  "registerTool", "registerToolRenderer", "registerVirtualModel", "sendMessage", "sendUserMessage", "setActiveTools", "setFlag",
  "setLabel", "setModel", "setSessionName", "setThinkingLevel", "unregisterMcpServer", "unregisterProvider", "unregisterVirtualModel",
];
const contextKeys = [
  "abort", "cwd", "getContextUsage", "getSystemPrompt", "getSystemPromptOptions", "hasPendingMessages",
  "isIdle", "model", "modelRegistry", "navigateTree", "reload", "scopedModels", "sessionManager", "thinkingLevel", "waitForIdle",
];

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-runtime-shape-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function streamOf(text) {
  const message = { role: "assistant", content: [{ type: "text", text }], stopReason: "stop" };
  return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; }, result: async () => message };
}

test("inline factories expose the declared API, loader snapshot and bound session context", async t => {
  const cwd = await fixture(t);
  const seen = [];
  let api;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      api = pi;
      assert.deepEqual(Object.keys(pi).sort(), apiKeys);
      assert.deepEqual(Object.keys(pi.events).sort(), ["emit", "on"]);
      assert.equal(typeof pi.events.on("shape", () => {}), "function");
      assert.throws(() => pi.getActiveTools(), /runtime not initialized/);
      pi.registerProvider("local", { api: "test", streamSimple: () => streamOf("ok"), models: [{ id: "demo", name: "demo" }] });
      pi.registerTool({
        name: "echo", label: "echo", description: "echo",
        parameters: { type: "object", properties: { text: { type: "string" } } },
        async execute(_id, args, _signal, _update, ctx) {
          assert.equal(typeof ctx.sessionManager.getSessionId, "function");
          assert.equal(ctx.sessionManager.appendMessage, undefined);
          assert.equal(ctx.sessionManager.appendEntry, undefined);
          seen.push(["tool", ctx.cwd, ctx.model?.id, ctx.thinkingLevel, ctx.tools.map(item => item.name)]);
          return { content: [{ type: "text", text: args.text }] };
        },
      });
      pi.on("session_start", (event, ctx) => {
        seen.push(["start", event.reason, Object.keys(ctx).sort(), ctx.ui, ctx.hasUI, ctx.mode]);
        seen.push(["prompt", ctx.getSystemPromptOptions().cwd, ctx.sessionManager.getHeader().type, ctx.getContextUsage()?.contextWindow]);
      });
      pi.on("input", event => ({ action: "transform", text: event.text.trim() }));
      pi.registerCommand("note", { handler: (_args, ctx) => seen.push(["command", typeof ctx.newSession, ctx.mode]) });
    }],
  });

  const snapshot = loader.getExtensions();
  assert.deepEqual(Object.keys(snapshot).sort(), ["errors", "extensions", "runtime", "warnings"]);
  assert.deepEqual(snapshot.warnings, []);
  assert.deepEqual(snapshot.errors, []);
  assert.equal(snapshot.extensions[0].path, "<inline:1>");
  assert.equal(snapshot.extensions[0].tools instanceof Map, true);
  assert.equal(snapshot.runtime.pendingProviderRegistrations[0].name, "local");
  assert.deepEqual(loader.getSkills(), { skills: [], diagnostics: [] });
  assert.deepEqual(loader.getPrompts(), { prompts: [], diagnostics: [] });
  assert.deepEqual(loader.getAgentsFiles(), { agentsFiles: [] });
  assert.equal(loader.getSystemPrompt(), undefined);
  assert.deepEqual(loader.getAppendSystemPrompt(), []);

  const { session } = await createAgentSession({
    cwd, model, resourceLoader: loader, streamFn() { throw new Error("Unexpected model request"); },
  });
  t.after(() => session.dispose());
  assert.deepEqual(Object.keys(session.extensionRunner.createContext()).sort(), contextKeys);
  await session.bindExtensions({});
  const ctx = session.extensionRunner.createContext();
  assert.deepEqual(Object.keys(ctx).sort(), [...contextKeys, "hasUI", "mode", "ui"].sort());
  assert.equal(ctx.ui, undefined);
  assert.equal(ctx.hasUI, false);
  assert.equal(ctx.mode, "print");
  assert.equal(ctx.model.id, "demo");
  assert.equal(ctx.thinkingLevel, "off");
  assert.deepEqual(ctx.scopedModels, []);
  assert.equal(typeof ctx.abort()?.then, "undefined");
  const stream = ctx.modelRegistry.streamSimple(ctx.modelRegistry.find("local", "demo"), { messages: [] });
  assert.equal(typeof stream[Symbol.asyncIterator], "function");
  assert.equal(typeof stream.result, "function");
  assert.equal((await ctx.modelRegistry.complete(ctx.modelRegistry.find("local", "demo"), { messages: [] })).content[0].text, "ok");
  assert.deepEqual(api.getActiveTools(), ["echo"]);
  assert.equal(api.getAllTools()[0].exposure, "direct");
  assert.throws(() => api.getCommands(), /runtime not initialized/);
  assert.equal((await session.extensionRunner.emitInput("  hi  ", undefined, "interactive", undefined)).text, "hi");
  assert.equal((await session.agent.state.tools.find(item => item.name === "echo").execute("call", { text: "ok" })).content[0].text, "ok");

  await session.bindExtensions({
    mode: "rpc",
    uiContext: { notify() {}, extra: true },
    commandContextActions: { newSession: async () => ({ cancelled: false }) },
  });
  assert.equal(await session.promptWithResult("/note"), "handled");
  assert.deepEqual(seen[0], ["start", "startup", [...contextKeys, "hasUI", "mode", "ui"].sort(), undefined, false, "print"]);
  assert.deepEqual(seen.find(item => item[0] === "tool"), ["tool", cwd, "demo", "off", ["echo"]]);
  assert.deepEqual(seen.find(item => item[0] === "command"), ["command", "function", "rpc"]);
  assert.equal(session.extensionRunner.createContext().ui.extra, true);
  assert.equal(session.extensionRunner.createContext().hasUI, true);

  const closing = loader.dispose();
  assert.equal(typeof closing.then, "function");
  assert.equal(await closing, undefined);
  await assert.rejects(loader.reload(), /disposed/);
});

test("loader rejects invalid registrations and keeps factory cleanup on onDispose", async t => {
  const cwd = await fixture(t);
  const life = [];
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [
      pi => pi.registerTool({ name: "noop", execute: async () => ({ content: [] }) }),
      pi => pi.registerCommand("x", { description: "missing" }),
      pi => pi.registerFlag("safe", { type: "boolean", default: "false" }),
      pi => pi.onDispose(async () => {}),
      pi => { pi.onDispose(() => life.push("dispose")); return () => life.push("factory-return"); },
    ],
  });
  assert.deepEqual(loader.getExtensions().errors.map(item => item.error), [
    'Tool "noop" registered by extension "<inline:1>" must define an object parameter schema.',
    'Command "/x" registered by extension "<inline:2>" must define handler().',
    'Invalid default for flag "safe": expected boolean, got string',
    "Extension disposers must be synchronous",
  ]);
  assert.deepEqual(loader.getExtensions().extensions.map(item => item.path), ["<inline:5>"]);
  assert.deepEqual(life, []);
  assert.equal(await loader.reload(), undefined);
  assert.deepEqual(life, ["dispose"]);
  await loader.dispose();
  assert.deepEqual(life, ["dispose", "dispose"]);
});
