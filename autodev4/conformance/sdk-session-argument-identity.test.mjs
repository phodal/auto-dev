import assert from "node:assert/strict";
import { test } from "node:test";
import { loader, open, streamOf, text, tool } from "./session-tool-fixture.mjs";

function liveValues(args) {
  return {
    extraPresent: Object.prototype.hasOwnProperty.call(args, "extra"),
    extra: args.extra,
    nan: Number.isNaN(args.nan),
    negZero: Object.is(args.z, -0),
    big: typeof args.big === "bigint" && args.big === 1n,
  };
}

test("session tool_call, execute and tool_result share one live argument object", async t => {
  const raw = { n: 1, extra: undefined, nested: { x: 2 }, nan: NaN, z: -0, big: 1n };
  const seen = {};
  const echo = tool("echo", async (_id, args) => {
    seen.execute = args;
    args.written = "execute";
    return { content: [text("ran")], details: {} };
  });
  const handlers = new Map([
    ["tool_call", [event => {
      seen.call = event.input;
      event.input.fromCall = true;
    }]],
    ["tool_result", [event => { seen.result = event.input; }]],
  ]);
  const session = await open(t, {
    resourceLoader: loader([echo], handlers),
    streamFn: streamOf("echo", raw),
  });
  session.setActiveToolsByName(["echo"]);
  await session.prompt("go");
  assert.equal(seen.call, seen.execute);
  assert.equal(seen.execute, seen.result);
  assert.notEqual(seen.call, raw);
  assert.equal(seen.execute.fromCall, true);
  assert.equal(seen.result.written, "execute");
  assert.deepEqual(liveValues(seen.result), {
    extraPresent: true, extra: undefined, nan: true, negZero: true, big: true,
  });
  assert.equal(raw.written, undefined);
  assert.equal(raw.fromCall, undefined);
  const recorded = session.messages.find(message => message.role === "assistant")
    ?.content.find(block => block.type === "toolCall")?.arguments;
  assert.equal(recorded.written, undefined);
  assert.equal(recorded.fromCall, undefined);
});

test("nested session hooks share the child argument object and keep a JSON snapshot", async t => {
  const nestedArgs = { n: 1, extra: undefined, nested: { x: 2 }, nan: NaN, z: -0, big: 1n };
  const seen = {};
  const child = tool("child", async (_id, args) => {
    seen.execute = args;
    args.written = "execute";
    return { content: [text("child")], details: {} };
  });
  const probe = tool("probe", async (_id, args, _signal, _update, ctx) => {
    seen.parentExecute = args;
    await ctx.executeTool("child", nestedArgs);
    nestedArgs.mutated = true;
    return { content: [text("probe")], details: {} };
  });
  const handlers = new Map([
    ["tool_call", [event => {
      if (event.parentToolCallId) {
        seen.call = event.input;
        event.input.fromCall = true;
      } else seen.parentCall = event.input;
    }]],
    ["tool_result", [event => {
      if (event.parentToolCallId) seen.result = event.input;
      else seen.parentResult = event.input;
    }]],
  ]);
  const session = await open(t, {
    resourceLoader: loader([probe, child], handlers),
    streamFn: streamOf("probe", { n: 0 }),
  });
  session.setActiveToolsByName(["probe", "child"]);
  await session.prompt("go");
  assert.equal(seen.call, seen.execute);
  assert.equal(seen.execute, seen.result);
  assert.notEqual(seen.call, nestedArgs);
  assert.equal(seen.result.written, "execute");
  assert.equal(seen.execute.fromCall, true);
  assert.equal(seen.parentCall, seen.parentExecute);
  assert.equal(seen.parentExecute, seen.parentResult);
  assert.deepEqual(liveValues(seen.result), {
    extraPresent: true, extra: undefined, nan: true, negZero: true, big: true,
  });
  const recorded = session.messages.find(message => message.role === "toolResult")?.nestedCalls;
  assert.equal(recorded.calls[0].arguments.written, undefined);
  assert.equal(recorded.calls[0].arguments.fromCall, undefined);
  assert.equal("mutated" in recorded.calls[0].arguments, false);
});

test("later calls and separate sessions keep distinct live argument objects", async t => {
  const objects = [];
  const echo = tool("echo", async (id, args) => {
    args.owner = id;
    objects.push(args);
    return { content: [text(id)], details: {} };
  });
  const handlers = new Map([
    ["tool_result", [event => { objects.push(event.input); }]],
  ]);
  const first = await open(t, {
    resourceLoader: loader([echo], handlers),
    streamFn: streamOf("echo", { n: 1 }),
  });
  first.setActiveToolsByName(["echo"]);
  await first.prompt("go");
  await first.prompt("again");
  const second = await open(t, {
    resourceLoader: loader([echo], handlers),
    streamFn: streamOf("echo", { n: 1 }, "two"),
  });
  second.setActiveToolsByName(["echo"]);
  await second.prompt("go");
  assert.equal(objects.length, 6);
  assert.equal(objects[0], objects[1]);
  assert.equal(objects[2], objects[3]);
  assert.equal(objects[4], objects[5]);
  assert.notEqual(objects[0], objects[2]);
  assert.notEqual(objects[0], objects[4]);
  assert.notEqual(objects[2], objects[4]);
});

test("session and host hooks see the same validated argument object", async t => {
  const seen = {};
  const echo = tool("echo", async (_id, args) => {
    seen.execute = args;
    args.written = "execute";
    return { content: [text("ran")], details: {} };
  });
  const handlers = new Map([
    ["tool_call", [event => { event.input.fromCall = true; seen.call = event.input; }]],
    ["tool_result", [event => { seen.result = event.input; }]],
  ]);
  const session = await open(t, {
    resourceLoader: loader([echo], handlers),
    streamFn: streamOf("echo", { n: 1 }),
    async beforeToolCall(input) {
      seen.host = input.args;
      input.args.fromHost = true;
    },
    async afterToolCall(input) {
      seen.hostAfter = input.args;
    },
  });
  session.setActiveToolsByName(["echo"]);
  await session.prompt("go");
  assert.equal(seen.host, seen.call);
  assert.equal(seen.execute, seen.host);
  assert.equal(seen.result, seen.execute);
  assert.equal(seen.execute.fromCall, true);
  assert.equal(seen.result.fromHost, true);
  assert.equal(seen.result.written, "execute");
  assert.equal(seen.hostAfter, seen.execute);
});

test("a host can reject arguments changed by a session extension before execution", async t => {
  let executed = false, approvedInput;
  const echo = tool("echo", async () => {
    executed = true;
    return { content: [text("ran")], details: {} };
  });
  const handlers = new Map([["tool_call", [event => { event.input.n = 42; }]]]);
  const session = await open(t, {
    resourceLoader: loader([echo], handlers),
    streamFn: streamOf("echo", { n: 1 }),
    async beforeToolCall(input) {
      approvedInput = input.args.n;
      return { block: true, reason: "denied" };
    },
  });
  session.setActiveToolsByName(["echo"]);
  await session.prompt("go");
  assert.equal(approvedInput, 42);
  assert.equal(executed, false);
  const result = session.messages.find(message => message.role === "toolResult");
  assert.equal(result.isError, true);
  assert.match(result.content[0].text, /denied/);
});

test("invalid arguments never reach session tool_call handlers", async t => {
  let hooked = false;
  const echo = tool("echo", async () => ({ content: [text("ran")], details: {} }), {
    type: "object", properties: { n: { type: "integer" } }, required: ["n"],
  });
  const handlers = new Map([["tool_call", [() => { hooked = true; }]]]);
  const session = await open(t, {
    resourceLoader: loader([echo], handlers),
    streamFn: streamOf("echo", { n: "nope" }),
  });
  session.setActiveToolsByName(["echo"]);
  await session.prompt("go");
  const result = session.messages.find(message => message.role === "toolResult");
  assert.equal(hooked, false);
  assert.equal(result.isError, true);
});
