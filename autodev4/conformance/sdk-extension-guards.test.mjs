import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ExtensionRunner, createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import {
  jsCreateExtensionRunner, jsSessionInMemory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof jsCreateExtensionRunner !== "function") {
  throw new Error("Compiled Kotlin jsCreateExtensionRunner is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const stale = /stale|disposed/;

const actions = {
  sendMessage() {}, sendUserMessage() {}, appendEntry() {}, appendUsage() {},
  setSessionName() {}, getSessionName() { return undefined; }, setLabel() {},
  getActiveTools() { return []; }, getAllTools() { return []; }, getSettings() { return {}; },
  setActiveTools() {}, refreshTools() {}, getCommands() { return []; },
  async setModel() { return false; }, getThinkingLevel() { return "off"; }, setThinkingLevel() {},
};

const contextActions = {
  getModel() { return undefined; }, getScopedModels() { return []; },
  isIdle() { return true; }, isProjectTrusted() { return true; }, getSignal() { return undefined; },
  abort() {}, hasPendingMessages() { return false; }, shutdown() {},
  getContextUsage() { return undefined; }, compact() {}, getSystemPrompt() { return ""; },
};

async function open(t, factories) {
  if (typeof ExtensionRunner !== "function") {
    throw new Error("ExtensionRunner must be a thin adapter over compiled Kotlin");
  }
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-guards-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const loader = await createExtensionResourceLoader({ cwd, factories });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  const runner = new ExtensionRunner(
    result.extensions, result.runtime, cwd, jsSessionInMemory(cwd), {},
  );
  t.after(() => { try { runner.dispose(); } catch { /* already released */ } });
  return { cwd, runner };
}

function pair(event, first, second) {
  return pi => {
    pi.on(event, first);
    pi.on(event, second);
  };
}

const dispatches = [
  ["emit", "agent_end", runner => runner.emit({ type: "agent_end", messages: [] })],
  ["emitToolCall", "tool_call", runner => runner.emitToolCall({
    type: "tool_call", toolCallId: "c1", toolName: "echo", input: {},
  })],
  ["emitToolResult", "tool_result", runner => runner.emitToolResult({
    type: "tool_result", toolCallId: "c1", toolName: "echo", input: {},
    content: [{ type: "text", text: "ok" }], isError: false,
  })],
  ["emitInput", "input", runner => runner.emitInput("hi", undefined, "interactive")],
  ["emitContext", "context", runner => runner.emitContext([{ role: "user", content: "hi", timestamp: 1 }])],
  ["emitUserBash", "user_bash", runner => runner.emitUserBash({
    type: "user_bash", command: "pwd", excludeFromContext: false, cwd: "/",
  })],
  ["emitMessageEnd", "message_end", runner => runner.emitMessageEnd({
    type: "message_end", message: { role: "user", content: "hi", timestamp: 1 },
  })],
];

test("event ctx exposes bound getSystemPromptOptions and fails after dispose", async t => {
  let seen;
  const { cwd, runner } = await open(t, [pi => {
    pi.on("agent_end", (_event, ctx) => { seen = ctx.getSystemPromptOptions(); });
  }]);
  runner.bindCore(actions, {
    ...contextActions,
    getSystemPromptOptions: () => ({ cwd: "bound", selectedTools: ["echo"] }),
  });
  await runner.emit({ type: "agent_end", messages: [] });
  assert.equal(typeof runner.createContext().getSystemPromptOptions, "function");
  assert.equal(seen.cwd, "bound");
  assert.deepEqual(seen.selectedTools, ["echo"]);
  assert.equal(runner.createContext().cwd, cwd);
  const held = runner.createContext();
  runner.dispose();
  assert.throws(() => held.getSystemPromptOptions(), stale);
});

test("hasHandlers is not true after dispose", async t => {
  const { runner } = await open(t, [pi => pi.on("agent_end", () => {})]);
  assert.equal(runner.hasHandlers("agent_end"), true);
  runner.dispose();
  assert.throws(() => runner.hasHandlers("agent_end"), stale);
});

test("dispose after await in the first handler stops the same dispatch", async t => {
  for (const [name, event, dispatch] of dispatches) {
    const calls = [];
    let runner;
    ({ runner } = await open(t, [pair(event, async () => {
      calls.push("first");
      await Promise.resolve();
      runner.dispose();
    }, () => { calls.push("second"); })]));
    await assert.rejects(() => dispatch(runner), stale, name);
    assert.deepEqual(calls, ["first"], name);
  }
});

test("stale ctx use after dispose is not swallowed as a handler error", async t => {
  const calls = [];
  const errors = [];
  let runner;
  ({ runner } = await open(t, [pair("agent_end", async (_event, ctx) => {
    calls.push("first");
    runner.dispose();
    ctx.isIdle();
  }, () => { calls.push("second"); })]));
  runner.onError(error => errors.push(error.error));
  await assert.rejects(() => runner.emit({ type: "agent_end", messages: [] }), stale);
  assert.deepEqual(calls, ["first"]);
  assert.equal(errors.some(message => stale.test(message)), false);
});

test("a live handler error is still reported and later handlers still run", async t => {
  const calls = [];
  const errors = [];
  const { runner } = await open(t, [pair("agent_end", () => {
    calls.push("first");
    throw new Error("boom");
  }, () => { calls.push("second"); })]);
  runner.onError(error => errors.push(error.error));
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["first", "second"]);
  assert.equal(errors.includes("boom"), true);
});
