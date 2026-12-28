import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsAgentSession } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

if (typeof JsAgentSession !== "function") {
  throw new Error("Compiled Kotlin session is required");
}

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const text = value => ({ type: "text", text: value });
const parameters = { type: "object", properties: {} };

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

async function open(t, options = {}) {
  await mkdir(join(workspace, "build"), { recursive: true });
  const cwd = await mkdtemp(join(workspace, "build", "sdk-nested-signal-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd),
    noTools: "builtin", model, ...options,
  });
  t.after(async () => {
    await session.abort();
    session.dispose();
  });
  await session.bindExtensions({});
  return session;
}

function tool(name, execute) {
  return { name, label: name, description: name, parameters, execute };
}

function hold(signal) {
  if (!signal || signal.aborted) return Promise.resolve("aborted");
  return new Promise(resolve => {
    const timer = setTimeout(() => resolve("held"), 1_500);
    signal.addEventListener("abort", () => {
      clearTimeout(timer);
      resolve("aborted");
    }, { once: true });
  });
}

async function within(promise, ms, label) {
  let timer;
  try {
    return await Promise.race([
      promise,
      new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error(label + " exceeded " + ms + "ms")), ms);
      }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

test("custom nested signal cancels a running wait without stopping a sibling", async t => {
  const started = [];
  const first = new AbortController();
  const second = new AbortController();
  let release;
  const both = new Promise(resolve => { release = resolve; });
  const wait = tool("wait", async (_id, _args, signal) => {
    started.push(signal);
    if (started.length === 2) release();
    const status = await hold(signal);
    return { content: [text(status)], details: {} };
  });
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    const left = ctx.executeTool("wait", {}, { signal: first.signal });
    const right = ctx.executeTool("wait", {}, { signal: second.signal });
    try {
      await both;
      first.abort();
      const cancelled = await within(left, 800, "custom nested abort");
      assert.match(cancelled.result.content[0].text, /abort/i);
      assert.equal(started.filter(signal => signal.aborted).length, 1);
      second.abort();
      const other = await within(right, 800, "sibling nested abort");
      return { content: [text(cancelled.result.content[0].text + "|" + other.result.content[0].text)], details: {} };
    } finally {
      first.abort();
      second.abort();
    }
  });
  const session = await open(t, { resourceLoader: loader([probe, wait]), streamFn: streamOf("probe") });
  session.setActiveToolsByName(["probe", "wait"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.equal(started.length, 2);
  assert.notEqual(started[0], started[1]);
  assert.match(result.content[0].text, /abort/i);
});

test("a pre-aborted nested signal does not start the inner tool", async t => {
  let ran = 0;
  const controller = new AbortController();
  controller.abort();
  const wait = tool("wait", async (_id, _args, signal) => {
    ran += 1;
    await hold(signal);
    return { content: [text("ran")], details: {} };
  });
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    const nested = await within(
      ctx.executeTool("wait", {}, { signal: controller.signal }), 800, "pre-aborted nested call",
    );
    return {
      content: [text((nested.isError ? "error:" : "ok:") + nested.result.content[0].text)],
      details: {},
    };
  });
  const session = await open(t, { resourceLoader: loader([probe, wait]), streamFn: streamOf("probe") });
  session.setActiveToolsByName(["probe", "wait"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.equal(ran, 0);
  assert.match(result.content[0].text, /error:.*abort/i);
});

test("parent run abort still stops a nested wait that used a custom signal", async t => {
  const entered = Promise.withResolvers();
  const custom = new AbortController();
  const wait = tool("wait", async (_id, _args, signal) => {
    entered.resolve(signal);
    const status = await hold(signal);
    return { content: [text(status)], details: {} };
  });
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    const nested = await ctx.executeTool("wait", {}, { signal: custom.signal });
    return { content: [text(nested.result.content[0].text)], details: {} };
  });
  const session = await open(t, { resourceLoader: loader([probe, wait]), streamFn: streamOf("probe") });
  session.setActiveToolsByName(["probe", "wait"]);
  const run = session.prompt("go");
  const received = await within(entered.promise, 800, "nested wait start");
  assert.equal(custom.signal.aborted, false);
  await session.abort();
  await within(run, 800, "parent abort");
  assert.equal(received.aborted, true);
  assert.equal(custom.signal.aborted, false);
});

test("default nested calls still follow the parent signal and leftover abort does not leak", async t => {
  const leftover = new AbortController();
  const entered = Promise.withResolvers();
  let phase = "custom";
  const wait = tool("wait", async (_id, _args, signal) => {
    if (phase === "default") entered.resolve(signal);
    const status = await hold(signal);
    return { content: [text(status)], details: {} };
  });
  const echo = tool("echo", async () => ({ content: [text("pong")], details: {} }));
  const probe = tool("probe", async (_id, _args, signal, _update, ctx) => {
    const nested = await ctx.executeTool("echo", {}, { signal: leftover.signal });
    leftover.abort();
    phase = "default";
    const pending = ctx.executeTool("wait", {});
    const received = await entered.promise;
    assert.equal(received.aborted, false);
    assert.equal(signal.aborted, false);
    const waited = await pending;
    return { content: [text(nested.result.content[0].text + "|" + waited.result.content[0].text)], details: {} };
  });
  const session = await open(t, {
    resourceLoader: loader([probe, wait, echo]), streamFn: streamOf("probe"),
  });
  session.setActiveToolsByName(["probe", "wait", "echo"]);
  const run = session.prompt("go");
  const received = await within(entered.promise, 800, "default nested wait");
  assert.equal(received.aborted, false);
  await session.abort();
  await within(run, 800, "default nested parent abort");
  assert.equal(received.aborted, true);
});
