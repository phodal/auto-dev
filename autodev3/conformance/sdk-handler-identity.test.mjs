import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { setImmediate } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-handler-identity-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function load(t, factory) {
  const cwd = await fixture(t);
  const loader = await createExtensionResourceLoader({ cwd, factories: [factory] });
  t.after(() => loader.dispose());
  return { cwd, loader, extension: loader.getExtensions().extensions[0] };
}

async function open(t, factory) {
  const loaded = await load(t, factory);
  const { session } = await createAgentSession({
    cwd: loaded.cwd, model, resourceLoader: loaded.loader,
    streamFn() { throw new Error("Unexpected model request"); },
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  return { ...loaded, session, runner: session.extensionRunner };
}

function handlersOf(extension, event) {
  return [...(extension.handlers.get(event) ?? [])];
}

test("pi.on wrappers keep handler arguments and return values", async t => {
  const { extension } = await load(t, pi => {
    pi.on("input", (event, ctx) => ({ text: event.text, cwd: ctx.cwd }));
  });
  const [handler] = handlersOf(extension, "input");
  assert.deepEqual(handler({ text: "ok" }, { cwd: "/tmp" }), { text: "ok", cwd: "/tmp" });
});

test("duplicate pi.on registrations unsubscribe independently and drop the last handler", async t => {
  const calls = [];
  const stops = [];
  const { extension } = await load(t, pi => {
    const shared = () => { calls.push("shared"); };
    stops.push(pi.on("agent_end", shared));
    stops.push(pi.on("agent_end", () => { calls.push("B"); }));
    stops.push(pi.on("agent_end", shared));
  });
  const [stopFirst, stopB, stopSecond] = stops;
  stopSecond();
  stopSecond();
  for (const handler of handlersOf(extension, "agent_end")) handler();
  assert.deepEqual(calls, ["shared", "B"]);
  stopFirst();
  calls.length = 0;
  for (const handler of handlersOf(extension, "agent_end")) handler();
  assert.deepEqual(calls, ["B"]);
  stopB();
  assert.equal(extension.handlers.has("agent_end"), false);
});

test("pi.on dispatch keeps a handler cancelled mid-round and skips it next time", async t => {
  const calls = [];
  const { runner } = await open(t, pi => {
    pi.on("agent_end", () => { calls.push("A"); stopB(); });
    var stopB = pi.on("agent_end", () => { calls.push("B"); });
    pi.on("agent_end", () => { calls.push("C"); });
  });
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "B", "C"]);
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "B", "C", "A", "C"]);
});

test("pi.on self-removal does not skip the neighbour", async t => {
  const calls = [];
  const { runner } = await open(t, pi => {
    const unsubscribe = pi.on("agent_end", () => { calls.push("A"); unsubscribe(); });
    pi.on("agent_end", () => { calls.push("B"); });
  });
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "B"]);
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "B", "B"]);
});

test("pi.on registrations made during dispatch wait until the next round", async t => {
  const calls = [];
  const { runner } = await open(t, pi => {
    pi.on("agent_end", () => {
      calls.push("A");
      pi.on("agent_end", () => { calls.push("C"); });
    });
    pi.on("agent_end", () => { calls.push("B"); });
  });
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "B"]);
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "B", "A", "B", "C"]);
});

test("nested pi.on dispatch uses a fresh handler list", async t => {
  const calls = [];
  const { runner } = await open(t, pi => {
    const stopA = pi.on("agent_end", async () => {
      calls.push("A");
      stopA();
      stopB();
      pi.on("agent_end", () => { calls.push("C"); });
      await runner.emit({ type: "agent_end", messages: [] });
    });
    var stopB = pi.on("agent_end", () => { calls.push("B"); });
  });
  await runner.emit({ type: "agent_end", messages: [] });
  assert.deepEqual(calls, ["A", "C", "B"]);
});

test("duplicate built-in eventBus callbacks unsubscribe independently", async t => {
  const calls = [];
  let api;
  await load(t, pi => {
    api = pi;
    const shared = data => { calls.push(["shared", data]); };
    api.stopFirst = pi.events.on("ping", shared);
    pi.events.on("ping", data => { calls.push(["B", data]); });
    api.stopSecond = pi.events.on("ping", shared);
  });
  api.stopSecond();
  api.stopSecond();
  api.events.emit("ping", 1);
  await setImmediate();
  assert.deepEqual(calls, [["shared", 1], ["B", 1]]);
  api.stopFirst();
  calls.length = 0;
  api.events.emit("ping", 2);
  await setImmediate();
  assert.deepEqual(calls, [["B", 2]]);
});

test("built-in eventBus keeps a callback cancelled mid-emit in the current snapshot", async t => {
  const calls = [];
  let api;
  await load(t, pi => {
    api = pi;
    pi.events.on("race", () => { calls.push("A"); stopB(); });
    var stopB = pi.events.on("race", () => { calls.push("B"); });
    pi.events.on("race", () => { calls.push("C"); });
  });
  api.events.emit("race", undefined);
  await setImmediate();
  assert.deepEqual(calls, ["A", "B", "C"]);
  api.events.emit("race", undefined);
  await setImmediate();
  assert.deepEqual(calls, ["A", "B", "C", "A", "C"]);
});
