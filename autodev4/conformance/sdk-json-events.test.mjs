import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { toJsonEvent } from "../coding-agent/js/json-events.mjs";
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const usage = {
  input: 4, output: 6, cacheRead: 0, cacheWrite: 0, totalTokens: 10,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
};

function assistant(content, extras = {}) {
  return {
    role: "assistant", api: model.api, provider: model.provider, model: model.id,
    content, usage, stopReason: extras.stopReason ?? "stop", timestamp: 1,
  };
}

function textStream(text) {
  const message = assistant([{ type: "text", text }]);
  return {
    async *[Symbol.asyncIterator]() {
      let built = "";
      let partial = assistant([{ type: "text", text: "" }], { stopReason: "pending" });
      yield { type: "start", partial };
      yield { type: "text_start", contentIndex: 0, partial };
      for (const delta of text) {
        built += delta;
        partial = assistant([{ type: "text", text: built }], { stopReason: "pending" });
        yield { type: "text_delta", contentIndex: 0, delta, partial };
      }
      yield { type: "text_end", contentIndex: 0, content: text, partial };
      yield { type: "done", reason: "stop", message };
    },
    result: async () => message,
  };
}

function toolStream() {
  const call = {
    type: "toolCall", id: "call_7925", name: "write",
    arguments: { path: "output.txt", content: "x".repeat(100) },
  };
  const pending = assistant([{ ...call, arguments: {} }], { stopReason: "pending" });
  const message = assistant([call], { stopReason: "toolUse" });
  return {
    async *[Symbol.asyncIterator]() {
      yield { type: "start", partial: assistant([], { stopReason: "pending" }) };
      yield { type: "toolcall_start", contentIndex: 0, partial: pending };
      yield { type: "toolcall_delta", contentIndex: 0, delta: JSON.stringify(call.arguments), partial: message };
      yield { type: "toolcall_end", contentIndex: 0, toolCall: call, partial: message };
      yield { type: "done", reason: "toolUse", message };
    },
    result: async () => message,
  };
}

async function open(t, streamFn, tools = []) {
  const cwd = await mkdtemp(join(workspace, "sdk-json-events-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({ cwd, model, streamFn, tools });
  t.after(() => session.dispose());
  return session;
}

test("non-update events pass through unchanged", () => {
  const event = { type: "agent_start" };
  assert.equal(toJsonEvent(event), event);
});

test("regression #7290: JSON event streams stay linear", async t => {
  async function measure(text) {
    const session = await open(t, () => textStream(text));
    const updates = [];
    session.subscribe(event => { if (event.type === "message_update") updates.push(event); });
    await session.prompt("respond");
    assert.ok(updates.length > 0);
    for (const update of updates) {
      assert.equal(Object.hasOwn(update, "message"), true);
      assert.equal(Object.hasOwn(update.assistantMessageEvent, "partial"), true);
    }
    const wire = updates.map(event => toJsonEvent(event));
    for (const update of wire) {
      assert.equal(Object.hasOwn(update, "message"), false);
      assert.equal(Object.hasOwn(update.assistantMessageEvent, "partial"), false);
    }
    return wire.reduce((bytes, event) => bytes + Buffer.byteLength(JSON.stringify(event)), 0);
  }

  const smallBytes = await measure("x".repeat(2_000));
  const largeBytes = await measure("x".repeat(4_000));
  assert.ok(largeBytes > smallBytes);
  assert.ok(largeBytes / smallBytes < 2.2);
});

test("regression #7911: JSON message updates retain usage", async t => {
  const session = await open(t, () => textStream("hello"));
  const updates = [];
  session.subscribe(event => { if (event.type === "message_update") updates.push(event); });
  await session.prompt("respond");
  const update = updates.find(event => event.message?.role === "assistant" && event.message.usage?.totalTokens > 0);
  assert.ok(update, "Expected an assistant update with populated usage");
  const wire = toJsonEvent(update);
  assert.deepEqual(wire.usage, update.message.usage);
  assert.equal(Object.hasOwn(wire, "message"), false);
  assert.equal(Object.hasOwn(wire.assistantMessageEvent, "partial"), false);
});

test("regression #7925: tool-call metadata is available when streaming starts", async t => {
  const replies = [toolStream(), textStream("done")];
  const session = await open(t, () => replies.shift(), [{
    name: "write",
    description: "write",
    parameters: { type: "object", properties: { path: { type: "string" }, content: { type: "string" } } },
    execute: async () => ({ content: [{ type: "text", text: "ok" }] }),
  }]);
  const updates = [];
  session.subscribe(event => { if (event.type === "message_update") updates.push(event); });
  await session.prompt("write a file");
  const update = updates.find(event => event.assistantMessageEvent?.type === "toolcall_start");
  assert.ok(update, "Expected toolcall_start assistant update");
  assert.deepEqual(toJsonEvent(update), {
    type: "message_update",
    usage: update.message.usage,
    assistantMessageEvent: {
      type: "toolcall_start",
      contentIndex: 0,
      id: "call_7925",
      toolName: "write",
    },
  });
});

test("rejects non-assistant updates and broken tool-call starts", () => {
  assert.throws(
    () => toJsonEvent({
      type: "message_update",
      message: { role: "user", content: "hello" },
      assistantMessageEvent: { type: "text_delta", contentIndex: 0, delta: "x", partial: { role: "assistant" } },
    }),
    /message_update message is not an assistant message/,
  );
  assert.throws(
    () => toJsonEvent({
      type: "message_update",
      message: assistant([{ type: "text", text: "hello" }]),
      assistantMessageEvent: {
        type: "toolcall_start", contentIndex: 0,
        partial: assistant([{ type: "text", text: "hello" }]),
      },
    }),
    /toolcall_start content at index 0 is not a tool call/,
  );
});
