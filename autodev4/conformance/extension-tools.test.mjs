import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const text = value => ({ type: "text", text: value });
const parameters = { type: "object", properties: { text: { type: "string" } } };

function assistant(content, stopReason) {
  return {
    role: "assistant", model: model.id, api: model.api, provider: model.provider,
    content, stopReason, timestamp: 1,
  };
}

function streamOf(toolName, args = {}) {
  let turn = 0;
  return () => {
    const message = turn++ === 0
      ? assistant([{ type: "toolCall", id: "call", name: toolName, arguments: args }], "toolUse")
      : assistant([text("done")], "stop");
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function loader(definitions, handlers = {}) {
  const runtime = {};
  const tools = new Map();
  function register(definition) {
    tools.set(definition.name, { definition, sourceInfo: { source: "extension", path: "local" } });
    runtime.refreshTools?.();
  }
  definitions.forEach(register);
  return {
    getExtensions: () => ({
      runtime,
      extensions: [{
        tools,
        handlers: new Map(Object.entries(handlers).map(([type, handler]) => [type, [handler]])),
      }],
    }),
    getSystemPrompt: () => undefined, getAppendSystemPrompt: () => [],
    getSkills: () => ({ skills: [] }), getAgentsFiles: () => ({ agentsFiles: [] }),
    getPrompts: () => ({ prompts: [] }), reload() {},
    register,
  };
}

async function open(t, options = {}) {
  await mkdir(join(workspace, "build"), { recursive: true });
  const cwd = await mkdtemp(join(workspace, "build", "extension-tools-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd),
    noTools: "builtin", model, ...options,
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  return session;
}

function tool(name, execute, extra = {}) {
  return {
    name, label: name, description: name, parameters, execute, ...extra,
  };
}

test("result handlers compose replacements, drop stale structured data and keep the original event", async t => {
  const snapshots = [];
  const resourceLoader = await createExtensionResourceLoader({ factories: [
    pi => pi.on("tool_result", () => ({ content: [text("filtered")] })),
    pi => pi.on("tool_result", event => {
      snapshots.push([event.content[0].text, "structuredContent" in event]);
      return { structuredContent: { visible: 0 } };
    }),
    pi => pi.on("tool_result", event => ({ details: { count: event.structuredContent.visible } })),
  ] });
  const session = await open(t, { resourceLoader });
  const original = {
    type: "tool_result", toolCallId: "call", toolName: "list", input: {}, isError: false,
    content: [text("raw")], structuredContent: { visible: 2 },
  };
  const result = await session.extensionRunner.emitToolResult(original);
  assert.deepEqual(snapshots, [["filtered", false]]);
  assert.deepEqual(result.content, [text("filtered")]);
  assert.deepEqual(result.structuredContent, { visible: 0 });
  assert.deepEqual(result.details, { count: 0 });
  assert.equal(result.isError, false);
  assert.equal(original.content[0].text, "raw");
  assert.equal(original.structuredContent.visible, 2);
});

test("tool context exposes callable tools as a live array and nested calls keep parent ids", async t => {
  const seen = [];
  const hooks = [];
  const echo = tool("echo", async (_id, args) => ({ content: [text("echo:" + args.text)], details: {} }));
  const hidden = tool("secret", async () => ({ content: [text("secret")], details: {} }), { exposure: "codemode" });
  const local = tool("local_only", async () => ({ content: [text("local")], details: {} }), { exposure: "model-only" });
  const probe = tool("probe", async (id, _args, signal, _update, ctx) => {
    try {
      seen.push({
        id,
        names: ctx.tools.filter(item => item.name).map(item => item.name).sort(),
        callable: [...session.getCallableToolNames()].sort(),
        signal: Boolean(signal) && ctx.signal === signal,
        execute: typeof ctx.executeTool,
      });
      const nested = await ctx.executeTool("echo", { text: "hi" });
      const missing = await ctx.executeTool("missing", {});
      const blocked = await ctx.executeTool("secret", {});
      return {
        content: [text([
          nested.result.content[0].text,
          missing.isError ? missing.result.content[0].text : "missing-ok",
          blocked.isError ? "blocked" : blocked.result.content[0].text,
          nested.toolCall.id,
        ].join("|"))],
        details: {},
      };
    } catch (error) {
      seen.push({ error: error.message });
      throw error;
    }
  });
  const resourceLoader = loader([echo, hidden, local, probe], {
    tool_call: event => {
      hooks.push([event.toolName, event.toolCallId, event.parentToolCallId ?? "top"]);
      if (event.toolName === "secret") return { block: true, reason: "no secret" };
    },
  });
  const session = await open(t, { resourceLoader, streamFn: streamOf("probe") });
  const started = [];
  session.subscribe(event => {
    if (event.type === "message_start" && event.message.role === "toolResult") {
      started.push(structuredClone(event.message.nestedCalls));
    }
  });
  session.setActiveToolsByName(["echo", "local_only", "probe"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.deepEqual(seen, [{
    id: "call",
    names: ["echo", "probe", "secret"],
    callable: ["echo", "probe", "secret"],
    signal: true,
    execute: "function",
  }]);
  assert.equal(result.content[0].text, "echo:hi|Tool missing not found|blocked|call/1");
  assert.deepEqual(hooks, [
    ["probe", "call", "top"],
    ["echo", "call/1", "call"],
    ["secret", "call/3", "call"],
  ]);
  assert.deepEqual(started, [result.nestedCalls]);
  assert.deepEqual(result.nestedCalls.calls.map(call => [call.id, call.name, call.status]), [
    ["call/1", "echo", "ok"],
    ["call/2", "missing", "error"],
    ["call/3", "secret", "error"],
  ]);
  assert.equal(session.messages.filter(message => message.role === "toolResult").length, 1);
});

test("ctx.tools sees tools registered while the parent call is running", async t => {
  const names = [];
  const resourceLoader = loader([]);
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    names.push(Array.isArray(ctx.tools) ? ctx.tools.map(item => item.name).sort() : ["missing-tools"]);
    resourceLoader.register(tool("late", async () => ({ content: [text("late")], details: {} }), { exposure: "codemode" }));
    names.push(Array.isArray(ctx.tools) ? ctx.tools.map(item => item.name).sort() : ["missing-tools"]);
    const late = await ctx.executeTool("late", {});
    return { content: [text(late.result.content[0].text)], details: {} };
  });
  resourceLoader.register(probe);
  const session = await open(t, { resourceLoader, streamFn: streamOf("probe") });
  session.setActiveToolsByName(["probe"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.deepEqual(names, [["probe"], ["late", "probe"]]);
  assert.equal(result.content[0].text, "late");
});

test("createToolContext lists the same callable tools without granting eval or shell", async t => {
  const echo = tool("echo", async (_id, args) => ({ content: [text(args.text)], details: {} }));
  const session = await open(t, { resourceLoader: loader([]), customTools: [echo] });
  session.setActiveToolsByName(["echo"]);
  const ctx = session.extensionRunner.createToolContext("call", undefined);
  assert.deepEqual(ctx.tools.map(item => item.name), ["echo"]);
  assert.equal(ctx.tools.filter(item => item.name === "echo").length, 1);
  assert.equal(typeof ctx.executeTool, "function");
  assert.equal(ctx.eval, undefined);
  assert.equal(ctx.shell, undefined);
  const idle = await ctx.executeTool("echo", { text: "x" });
  assert.equal(idle.isError, true);
  assert.match(idle.result.content[0].text, /Nested tool calls are not available/);
});
