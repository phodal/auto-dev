import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const png = { type: "image", data: "orig", mimeType: "image/png" };
const jpeg = { type: "image", data: "new", mimeType: "image/jpeg" };

function textOf(message) {
  const content = message?.content;
  if (typeof content === "string") return content;
  return content?.find?.(part => part.type === "text")?.text ?? content?.[0]?.text;
}

function reply(seen) {
  return (_model, context) => {
    const user = [...(context.messages ?? [])].reverse().find(message => message.role === "user");
    seen.push(textOf(user));
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      content: [{ type: "text", text: "ok" }], stopReason: "stop",
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

async function open(t, factories, extra = {}) {
  const cwd = await mkdtemp(join(workspace, "sdk-input-events-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const resourceLoader = await createExtensionResourceLoader({ cwd, factories });
  const { session } = await createAgentSession({
    cwd, model, resourceLoader,
    streamFn: extra.streamFn ?? (() => { throw new Error("Unexpected model request"); }),
  });
  t.after(() => session.dispose());
  await session.bindExtensions(extra.bindings ?? {});
  assert.equal(typeof session.extensionRunner?.emitInput, "function");
  return session;
}

test("returns continue when no handlers, undefined return, or explicit continue", async t => {
  let session = await open(t, []);
  assert.equal((await session.extensionRunner.emitInput("x", undefined, "interactive")).action, "continue");
  session = await open(t, [pi => pi.on("input", async () => {})]);
  assert.equal((await session.extensionRunner.emitInput("x", undefined, "interactive")).action, "continue");
  session = await open(t, [pi => pi.on("input", async () => ({ action: "continue" }))]);
  assert.equal((await session.extensionRunner.emitInput("x", undefined, "interactive")).action, "continue");
});

test("transforms text and preserves images when omitted", async t => {
  const session = await open(t, [
    pi => pi.on("input", async event => ({ action: "transform", text: "T:" + event.text })),
  ]);
  const images = [png];
  assert.deepEqual(await session.extensionRunner.emitInput("hi", images, "interactive"), {
    action: "transform", text: "T:hi", images,
  });
});

test("transforms and replaces images when provided", async t => {
  const session = await open(t, [
    pi => pi.on("input", async () => ({ action: "transform", text: "X", images: [jpeg] })),
  ]);
  assert.deepEqual(await session.extensionRunner.emitInput("hi", [png], "interactive"), {
    action: "transform", text: "X", images: [jpeg],
  });
});

test("chains transforms across multiple handlers", async t => {
  const session = await open(t, [
    pi => pi.on("input", async event => ({ action: "transform", text: event.text + "[1]" })),
    pi => pi.on("input", async event => ({ action: "transform", text: event.text + "[2]" })),
  ]);
  const chained = await session.extensionRunner.emitInput("X", undefined, "interactive");
  assert.equal(chained.action, "transform");
  assert.equal(chained.text, "X[1][2]");
  assert.equal(chained.images, undefined);
});

test("passes continue through the chain and still applies later transforms", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", async event => ({ action: "transform", text: event.text + "[1]" })),
    pi => pi.on("input", async event => { seen.push(event.text); return { action: "continue" }; }),
    pi => pi.on("input", async event => ({ action: "transform", text: event.text + "[2]" })),
  ]);
  const chained = await session.extensionRunner.emitInput("X", undefined, "interactive");
  assert.equal(chained.action, "transform");
  assert.equal(chained.text, "X[1][2]");
  assert.equal(chained.images, undefined);
  assert.deepEqual(seen, ["X[1]"]);
});

test("short-circuits on handled and skips subsequent handlers", async t => {
  let later = false;
  const session = await open(t, [
    pi => pi.on("input", async () => ({ action: "handled" })),
    pi => pi.on("input", async () => { later = true; }),
  ]);
  assert.deepEqual(await session.extensionRunner.emitInput("X", undefined, "interactive"), { action: "handled" });
  assert.equal(later, false);
});

test("handler mutations do not leak into the next handler or the result", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", async event => { event.text = "mutated"; seen.push(event.text); }),
    pi => pi.on("input", async event => { seen.push(event.text); return { action: "continue" }; }),
  ]);
  assert.equal((await session.extensionRunner.emitInput("orig", undefined, "interactive")).action, "continue");
  assert.deepEqual(seen, ["mutated", "orig"]);
});

test("passes source correctly for all source types", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", async event => { seen.push(event.source); return { action: "continue" }; }),
  ]);
  for (const source of ["interactive", "rpc", "extension"]) {
    await session.extensionRunner.emitInput("x", undefined, source);
  }
  assert.deepEqual(seen, ["interactive", "rpc", "extension"]);
});

test("passes streamingBehavior correctly", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", async event => { seen.push(event.streamingBehavior); return { action: "continue" }; }),
  ]);
  await session.extensionRunner.emitInput("x", undefined, "interactive", "steer");
  await session.extensionRunner.emitInput("x", undefined, "interactive", "followUp");
  await session.extensionRunner.emitInput("x", undefined, "interactive");
  assert.deepEqual(seen, ["steer", "followUp", undefined]);
});

test("catches handler errors and continues", async t => {
  const errors = [];
  const session = await open(t, [
    pi => pi.on("input", async () => { throw new Error("boom"); }),
    pi => pi.on("input", async event => ({ action: "transform", text: event.text + "!" })),
  ], { bindings: { onError: event => errors.push(event.error) } });
  const continued = await session.extensionRunner.emitInput("x", undefined, "interactive");
  assert.equal(continued.action, "transform");
  assert.equal(continued.text, "x!");
  assert.equal(continued.images, undefined);
  assert.equal(errors.includes("boom"), true);
});

test("hasHandlers returns correct value", async t => {
  let session = await open(t, []);
  assert.equal(session.extensionRunner.hasHandlers("input"), false);
  session = await open(t, [pi => pi.on("input", async () => {})]);
  assert.equal(session.extensionRunner.hasHandlers("input"), true);
});

test("handled input skips history and a second inference", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", async () => ({ action: "handled" })),
  ], { streamFn: reply(seen) });
  const verdict = [];
  assert.equal(await session.promptWithResult("stop", { preflightResult: result => verdict.push(result) }), "handled");
  assert.deepEqual(verdict, ["handled"]);
  assert.deepEqual(seen, []);
  assert.equal(session.messages.filter(message => message.role === "user").length, 0);
  assert.equal(session.sessionManager.getEntries().filter(entry => entry.type === "message").length, 0);
});

test("transformed input is the prompt that reaches the model once", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", async event => ({ action: "transform", text: "T:" + event.text })),
  ], { streamFn: reply(seen) });
  assert.equal(await session.promptWithResult("hi"), "started");
  assert.deepEqual(seen, ["T:hi"]);
  assert.deepEqual(session.messages.filter(message => message.role === "user").map(textOf), ["T:hi"]);
});

test("handler errors do not block the original prompt", async t => {
  const seen = [];
  const errors = [];
  const session = await open(t, [
    pi => pi.on("input", async () => { throw new Error("boom"); }),
  ], { streamFn: reply(seen), bindings: { onError: event => errors.push(event.error) } });
  assert.equal(await session.promptWithResult("keep"), "started");
  assert.deepEqual(seen, ["keep"]);
  assert.equal(errors.includes("boom"), true);
});

test("idle prompt does not report streamingBehavior to input handlers", async t => {
  const seen = [];
  const session = await open(t, [
    pi => pi.on("input", event => { seen.push(event.streamingBehavior); }),
  ], { streamFn: reply([]) });
  await session.prompt("idle", { streamingBehavior: "followUp" });
  assert.deepEqual(seen, [undefined]);
});
