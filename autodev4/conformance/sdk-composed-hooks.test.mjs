import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const text = value => ({ type: "text", text: value });
const usage = input => ({
  input, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: input,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
});

function assistant(content, stopReason) {
  return {
    role: "assistant", model: model.id, api: model.api, provider: model.provider,
    content, stopReason, timestamp: 1,
  };
}

function streamOf(args = { text: "raw" }) {
  let turn = 0;
  return () => {
    const message = turn++ === 0
      ? assistant([{ type: "toolCall", id: "call", name: "echo", arguments: args }], "toolUse")
      : assistant([text("done")], "stop");
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function echo(execute) {
  return {
    name: "echo", label: "echo", description: "echo",
    parameters: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
    execute,
  };
}

async function run(t, options) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-composed-hooks-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const resourceLoader = await createExtensionResourceLoader({ cwd, factories: options.factories ?? [] });
  const { session } = await createAgentSession({
    cwd, model, resourceLoader, tools: [options.tool], streamFn: streamOf(options.args),
    beforeToolCall: options.beforeToolCall, afterToolCall: options.afterToolCall,
  });
  t.after(() => session.dispose());
  const ends = [];
  session.subscribe(event => { if (event.type === "tool_execution_end") ends.push(event); });
  await session.bindExtensions({});
  await session.prompt("go");
  return { session, end: ends[0], result: ends[0]?.result };
}

test("extension tool_result chaining drops stale structuredContent and keeps a replacement", async t => {
  const seen = [];
  const { end, result } = await run(t, {
    tool: echo(async (_id, args) => ({
      content: [text(args.text)], details: { initial: true }, structuredContent: { visible: 2 }, usage: usage(1),
    })),
    factories: [
      api => api.on("tool_result", event => ({ content: [...event.content, text("a")] })),
      api => api.on("tool_result", event => {
        seen.push(["second", event.content.map(part => part.text), "structuredContent" in event]);
        return { details: { seen: event.content.map(part => part.text) }, isError: true, usage: usage(3) };
      }),
      api => api.on("tool_result", event => ({
        content: [...event.content, text("c")], structuredContent: { visible: event.details.seen.length },
      })),
    ],
  });
  assert.deepEqual(seen, [["second", ["raw", "a"], false]]);
  assert.deepEqual(result.content, [text("raw"), text("a"), text("c")]);
  assert.deepEqual(result.details, { seen: ["raw", "a"] });
  assert.deepEqual(result.structuredContent, { visible: 2 });
  assert.equal(end.isError, true);
  assert.deepEqual(result.usage, usage(3));
});

test("host afterToolCall alone drops structuredContent only when content is replaced", async t => {
  const echoTool = echo(async () => ({
    content: [text("original")], details: {}, structuredContent: { value: "original" },
  }));
  const cases = [
    [{ content: [text("redacted")] }, false, undefined],
    [{ structuredContent: { value: "replaced" } }, true, { value: "replaced" }],
    [{ content: [text("redacted")], structuredContent: { value: "both" } }, true, { value: "both" }],
    [{ details: { note: "kept" } }, true, { value: "original" }],
  ];
  for (const [patch, present, structured] of cases) {
    const { result } = await run(t, { tool: echoTool, afterToolCall: () => patch });
    assert.equal("structuredContent" in result, present);
    assert.deepEqual(result.structuredContent, structured);
  }
});

test("omits structuredContent on the event when the tool result never had it", async t => {
  const seen = [];
  await run(t, {
    tool: echo(async (_id, args) => ({ content: [text(args.text)], details: {} })),
    afterToolCall: ({ result }) => { seen.push(["host", "structuredContent" in result]); },
    factories: [api => api.on("tool_result", event => {
      seen.push(["ext", "structuredContent" in event, event.structuredContent]);
    })],
  });
  assert.deepEqual(seen, [["ext", false, undefined], ["host", false]]);
});

test("host beforeToolCall sees extension input mutations and keeps the last word", async t => {
  const trace = [];
  const { result } = await run(t, {
    tool: echo(async (_id, args) => {
      trace.push(["execute", args.text]);
      return { content: [text(args.text)], details: {} };
    }),
    beforeToolCall: ({ args }) => {
      trace.push(["host", args.text]);
      args.text += "?";
    },
    factories: [api => api.on("tool_call", event => {
      trace.push(["ext", event.input.text]);
      event.input.text = event.input.text.toUpperCase();
    })],
  });
  assert.deepEqual(trace, [["ext", "raw"], ["host", "RAW"], ["execute", "RAW?"]]);
  assert.equal(result.content[0].text, "RAW?");
});

test("host can still block after extension handlers rewrite arguments", async t => {
  const trace = [];
  const { end } = await run(t, {
    tool: echo(async () => { trace.push("execute"); return { content: [text("ran")], details: {} }; }),
    beforeToolCall: ({ args }) => {
      trace.push(["host", args.text]);
      return { block: true, reason: "host-block" };
    },
    factories: [
      api => api.on("tool_call", event => { trace.push(["ext", event.input.text]); event.input.text = "mut"; }),
      api => api.on("tool_result", () => { trace.push("result"); }),
    ],
  });
  assert.deepEqual(trace, [["ext", "raw"], ["host", "mut"]]);
  assert.equal(end.isError, true);
  assert.equal(end.result.content[0].text, "host-block");
});

test("extension block skips host beforeToolCall and result handlers", async t => {
  const trace = [];
  const { end } = await run(t, {
    tool: echo(async () => { trace.push("execute"); return { content: [text("ran")], details: {} }; }),
    beforeToolCall: () => { trace.push("host"); },
    afterToolCall: () => { trace.push("host-after"); },
    factories: [
      api => api.on("tool_call", () => ({ block: true, reason: "ext-block" })),
      api => api.on("tool_result", () => { trace.push("result"); }),
    ],
  });
  assert.deepEqual(trace, []);
  assert.equal(end.isError, true);
  assert.equal(end.result.content[0].text, "ext-block");
});

test("host afterToolCall sees extension patches and remains the last redactor", async t => {
  const trace = [];
  const { result } = await run(t, {
    tool: echo(async (_id, args) => ({
      content: [text(args.text)], details: { token: "secret" }, structuredContent: { value: args.text },
    })),
    afterToolCall: ({ result }) => {
      trace.push(["host", result.content[0].text, { ...result.details }, "structuredContent" in result]);
      result.content[0].text = "redacted";
      delete result.details.token;
      delete result.structuredContent;
    },
    factories: [api => api.on("tool_result", event => {
      trace.push(["ext", event.content[0].text, "structuredContent" in event]);
      return { content: [text("patched")], structuredContent: { value: "ext" } };
    })],
  });
  assert.deepEqual(trace, [
    ["ext", "raw", true],
    ["host", "patched", { token: "secret" }, true],
  ]);
  assert.equal(result.content[0].text, "redacted");
  assert.deepEqual(result.details, {});
  assert.equal("structuredContent" in result, false);
});

test("host content replacement drops structuredContent after extension field patches", async t => {
  const seen = [];
  const { result } = await run(t, {
    tool: echo(async (_id, args) => ({
      content: [text(args.text)], details: { ran: true }, structuredContent: { value: args.text },
    })),
    afterToolCall: () => ({ content: [text("host")] }),
    factories: [api => api.on("tool_result", event => {
      seen.push(["ext", event.content[0].text, "structuredContent" in event, event.structuredContent ?? null]);
      return { details: { seen: "structuredContent" in event } };
    })],
  });
  assert.deepEqual(seen, [["ext", "raw", true, { value: "raw" }]]);
  assert.equal(result.content[0].text, "host");
  assert.deepEqual(result.details, { seen: true });
  assert.equal("structuredContent" in result, false);
});

test("replacing content and structuredContent together keeps the new structured payload", async t => {
  const { result } = await run(t, {
    tool: echo(async (_id, args) => ({
      content: [text(args.text)], details: {}, structuredContent: { value: args.text },
    })),
    afterToolCall: ({ result }) => ({ details: { hostSaw: result.content[0].text, structured: result.structuredContent } }),
    factories: [api => api.on("tool_result", () => ({
      content: [text("filtered")], structuredContent: { value: "kept" },
    }))],
  });
  assert.equal(result.content[0].text, "filtered");
  assert.deepEqual(result.structuredContent, { value: "kept" });
  assert.deepEqual(result.details, { hostSaw: "filtered", structured: { value: "kept" } });
});
