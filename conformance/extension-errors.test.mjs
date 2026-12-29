import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { test } from "node:test";
import { createAgentSession } from "../coding-agent/js/index.mjs";

function extension(path, handlers) {
  return { path, handlers: new Map(Object.entries(handlers).map(([type, handler]) => [type, [handler]])) };
}

async function open(t, getExtensions, reload) {
  const { session } = await createAgentSession({
    model: { provider: "local", id: "demo", api: "test", contextWindow: 4096 },
    streamFn() { throw new Error("Unexpected model request"); },
    resourceLoader: { getExtensions, reload },
  });
  t.after(() => session.dispose());
  return session;
}

const failure = { extensionPath: "<example>", event: "events:work", error: "failed", stack: "host stack" };

test("runtime forwards the exact error, replacing only the session-owned listener on rebind", async t => {
  const runtime = { reportError() {} };
  const session = await open(t, () => ({ runtime, extensions: [] }));
  const previous = [], current = [], independent = [];
  const unsubscribe = session.extensionRunner.onError(event => independent.push(event));
  await session.bindExtensions({ onError: event => previous.push(event) });
  runtime.reportError(failure);
  await session.bindExtensions({ onError: event => current.push(event) });
  await session.bindExtensions({ mode: "rpc", onError: undefined });
  runtime.reportError(failure);
  unsubscribe();
  session.extensionRunner.emitError(failure);
  session.dispose();
  runtime.reportError(failure);
  assert.deepEqual(previous, [failure]);
  assert.deepEqual(current, [failure, failure]);
  assert.equal(current[0], failure);
  assert.deepEqual(independent, [failure, failure]);
});

test("reload retires the old context before awaiting the loader and rebinds before startup", async t => {
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const errors = [], order = [];
  const old = { invalidate() { order.push("invalidate"); } }, fresh = {};
  let runtime = old;
  const handlers = {
    session_shutdown: () => order.push("shutdown"),
    session_start: (event, ctx) => ctx.ui.notify(ctx.mode + "-" + event.reason),
  };
  const session = await open(t, () => ({ runtime, extensions: [extension("worker", handlers)] }), async () => {
    entered.resolve();
    await release.promise;
    runtime = fresh;
  });
  await session.bindExtensions({
    uiContext: { notify: value => order.push(value) }, mode: "rpc", onError: event => errors.push(event),
  });
  const context = session.extensionRunner.createContext();
  const reload = session.reload({ beforeSessionStart: async () => { await setImmediate(); order.push("render"); } });
  await entered.promise;
  assert.throws(() => context.isIdle(), /stale/);
  assert.throws(() => old.setSessionName("stale"), /stale/);
  old.reportError(failure);
  release.resolve();
  await reload;
  old.reportError(failure);
  fresh.reportError(failure);
  assert.deepEqual(order, ["rpc-startup", "shutdown", "invalidate", "render", "rpc-reload"]);
  assert.deepEqual(errors, [failure]);
});

test("reload without a host binding must not run startup handlers or the render callback", async t => {
  const events = [];
  const session = await open(t, () => ({
    runtime: {}, extensions: [extension("worker", { session_start: event => events.push(event.reason) })],
  }));
  await session.reload({ beforeSessionStart: () => events.push("render") });
  assert.deepEqual(events, []);
  await session.bindExtensions({});
  assert.deepEqual(events, ["startup"]);
});

test("disposing during a reload releases the pending runtime without reviving the session", async t => {
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const events = [];
  let runtime = { invalidate: () => events.push("old") };
  const session = await open(t, () => ({ runtime, extensions: [] }), async () => {
    entered.resolve();
    await release.promise;
    runtime = { invalidate: () => events.push("pending") };
  });
  await session.bindExtensions({});
  const reload = session.reload({ beforeSessionStart: () => events.push("render") });
  await entered.promise;
  session.dispose();
  release.resolve();
  await assert.rejects(reload, /disposed/);
  assert.deepEqual(events, ["old", "pending"]);
});

test("ordinary handler failures retain provenance and allow other extensions to run, tool checks fail closed", async t => {
  const errors = [], called = [];
  const broken = extension("broken", {
    session_start() { throw new Error("startup failed"); },
    tool_call() { throw new Error("check failed"); },
    message_end() { return { message: { role: "user" } }; },
  });
  const asyncFailure = new Error("async failure");
  const rejected = extension("rejected", { session_start: async () => { throw asyncFailure; } });
  const later = extension("later", {
    session_start: () => called.push("start"),
    tool_call: () => called.push("tool"),
    message_end: event => ({ message: { ...event.message, text: "edited" } }),
  });
  const session = await open(t, () => ({ runtime: {}, extensions: [broken, rejected, later] }));
  await session.bindExtensions({ onError: event => errors.push(event) });
  assert.match(errors[0].stack, /startup failed/);
  assert.equal(errors[1].stack, asyncFailure.stack);
  const runner = session.extensionRunner;
  const message = await runner.emitMessageEnd({ type: "message_end", message: { role: "assistant" } });
  assert.deepEqual(message, { role: "assistant", text: "edited" });
  await assert.rejects(runner.emitToolCall({ type: "tool_call" }), /check failed/);
  assert.deepEqual(called, ["start"]);
  assert.deepEqual(errors.map(e => [e.extensionPath, e.event, e.error]), [
    ["broken", "session_start", "startup failed"],
    ["rejected", "session_start", "async failure"],
    ["broken", "message_end", "message_end handlers must return a message with the same role"],
  ]);
});

test("idle extension messages publish only after append and rejected sends use the runtime error channel", async t => {
  const runtime = {}, errors = [], events = [];
  const session = await open(t, () => ({ runtime, extensions: [] }));
  session.subscribe(event => events.push([event.type, event.message.content, session.messages.length]));
  await session.bindExtensions({ onError: event => errors.push(event) });
  runtime.sendMessage({ customType: "note", content: "one", display: true });
  runtime.sendMessage({ content: "missing custom type" });
  await setImmediate();
  assert.deepEqual(events, [["message_start", "one", 1], ["message_end", "one", 1]]);
  assert.deepEqual(errors.map(e => [e.extensionPath, e.event]), [["<runtime>", "send_message"]]);
});

test("a command can stream a local registration through either API without sharing it with another session", async t => {
  const requests = [], replies = [], errors = [];
  const config = {
    api: "in-memory", apiKey: "fixture-only", models: [{ id: "echo" }],
    streamSimple(model, context, options) {
      const text = context.messages.at(-1).content;
      requests.push([model.provider, model.id, options.apiKey, text]);
      return {
        async *[Symbol.asyncIterator]() { yield { type: "text_delta", delta: text }; },
        async result() { return { stopReason: "stop", content: [{ type: "text", text }] }; },
      };
    },
  };
  const runtime = { pendingProviderRegistrations: [{ name: "local-echo", config, extensionPath: "provider" }] };
  const command = extension("command", {});
  command.commands = new Map([["ask", { async handler(args, ctx) {
    const model = ctx.modelRegistry.find("local-echo", "echo");
    const stream = ctx.modelRegistry[args](model, { messages: [{ role: "user", content: args }] });
    let text = "";
    for await (const event of stream) text += event.delta;
    replies.push([text, (await stream.result()).content[0].text]);
  } }]]);
  const session = await open(t, () => ({ runtime, extensions: [command] }));
  const other = await open(t, () => ({ runtime: {}, extensions: [] }));
  await session.bindExtensions({ onError: event => errors.push(event) });
  await session.prompt("/ask stream");
  runtime.registerProvider("local-echo", { apiKey: "replacement" });
  await session.prompt("/ask streamSimple");
  assert.deepEqual(errors, []);
  assert.deepEqual(requests, [
    ["local-echo", "echo", "fixture-only", "stream"],
    ["local-echo", "echo", "replacement", "streamSimple"],
  ]);
  assert.deepEqual(replies, [["stream", "stream"], ["streamSimple", "streamSimple"]]);
  const registry = session.extensionRunner.createContext().modelRegistry;
  const find = registry.find;
  assert.equal(find("local-echo", "echo").apiKey, undefined);
  assert.equal(other.extensionRunner.createContext().modelRegistry.find("local-echo", "echo"), undefined);
  runtime.unregisterProvider("local-echo");
  assert.equal(find("local-echo", "echo"), undefined);
  await session.reload();
  assert.throws(() => find("local-echo", "echo"), /stale/);
});

test("a command failure belongs to the invocation's runner, including across reload", async t => {
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const errors = [];
  const command = extension("worker", {});
  command.commands = new Map([["fail", { async handler(args) {
    if (args === "delay") {
      entered.resolve();
      await release.promise;
    }
    throw new Error(args);
  } }]]);
  const session = await open(t, () => ({ runtime: {}, extensions: [command] }));
  await session.bindExtensions({ onError: event => errors.push(event) });
  await session.prompt("/fail now");
  const pending = session.prompt("/fail delay");
  await entered.promise;
  await session.reload();
  release.resolve();
  await pending;
  assert.deepEqual(errors, [{ extensionPath: "command:fail", event: "command", error: "now" }]);
});
