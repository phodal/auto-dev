import assert from "node:assert/strict";
import { test } from "node:test";
import { setImmediate } from "node:timers/promises";
import { ExtensionHost } from "../host/js/index.mjs";
import { JsExtensionHost } from "../host/build/dist/js/developmentLibrary/autodev3-host.mjs";

if (typeof JsExtensionHost !== "function") {
  throw new Error("Compiled Kotlin JsExtensionHost is required");
}

const id = "local";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const limit = { timeout: 8_000 };

function stream() {
  return () => {
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: "stop", content: [{ type: "text", text: "ok" }],
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; }, result: async () => message };
  };
}

function open(t, grant = {}) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: stream(),
    authorize: () => true, pluginGrants: [{ id, ...grant }],
  });
  t.after(() => {
    try { host.close(); } catch { /* Assertion paths close after dispose. */ }
  });
  return host;
}

async function settle() {
  await Promise.resolve();
  await setImmediate();
  await setImmediate();
}

function watchUnhandled(t) {
  const leaked = [];
  const onUnhandled = reason => leaked.push(reason);
  process.on("unhandledRejection", onUnhandled);
  t.after(() => process.off("unhandledRejection", onUnhandled));
  return leaked;
}

test("sync disposers still run and leave lastPluginError empty", limit, async t => {
  const host = open(t);
  const life = [];
  const handle = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => life.push("dispose"));
  } }]);
  assert.equal(await handle.dispose(), true);
  await settle();
  assert.deepEqual(life, ["dispose"]);
  assert.equal(host.lastPluginError, null);
});

test("async function disposers are rejected at registration", limit, async t => {
  const host = open(t);
  await assert.rejects(host.reload([{ id, version: "1", factory(api) {
    api.onDispose(async () => {});
  } }]), /synchronous/);
  assert.deepEqual(host.plugins, []);
});

test("a rejected thenable disposer stays handled and lastPluginError keeps the reason", limit, async t => {
  const leaked = watchUnhandled(t);
  const host = open(t);
  const handle = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => Promise.reject(new Error("async dispose")));
  } }]);
  assert.equal(await handle.dispose(), true);
  await settle();
  assert.match(String(host.lastPluginError), /synchronous/);
  assert.match(String(host.lastPluginError), /async dispose/);
  assert.deepEqual(leaked, []);
});

test("a string rejection reason is kept on lastPluginError", limit, async t => {
  const leaked = watchUnhandled(t);
  const host = open(t);
  const handle = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => Promise.reject("async dispose"));
  } }]);
  await handle.dispose();
  await settle();
  assert.match(String(host.lastPluginError), /async dispose/);
  assert.deepEqual(leaked, []);
});

test("a synchronous rejecting thenable records its reason", limit, async t => {
  const leaked = watchUnhandled(t);
  const host = open(t);
  let calls = 0;
  const handle = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => ({ then(_resolve, reject) { calls++; reject(new Error("sync thenable")); } }));
  } }]);
  await handle.dispose();
  await settle();
  assert.match(String(host.lastPluginError), /synchronous/);
  assert.match(String(host.lastPluginError), /sync thenable/);
  assert.equal(calls, 1);
  assert.deepEqual(leaked, []);
});

test("a fulfilled thenable is still rejected as asynchronous", limit, async t => {
  const host = open(t);
  const handle = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => Promise.resolve());
  } }]);
  await handle.dispose();
  await settle();
  assert.match(String(host.lastPluginError), /synchronous/);
});

test("a throwing sync disposer records the thrown reason", limit, async t => {
  const host = open(t);
  const handle = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => { throw new Error("cleanup failed"); });
  } }]);
  await handle.dispose();
  assert.match(String(host.lastPluginError), /cleanup failed/);
});

test("a late rejection from a retired plugin does not overwrite a newer lastPluginError", limit, async t => {
  const leaked = watchUnhandled(t);
  const host = open(t, { observeEvents: true });
  let rejectLate;
  const pending = new Promise((_, reject) => { rejectLate = reject; });
  const first = await host.reload([{ id, version: "1", factory(api) {
    api.onDispose(() => pending);
  } }]);
  await first.dispose();
  await host.reload([{ id, version: "2", factory(api) {
    api.on("agent_end", () => { throw new Error("observer failed"); });
  } }]);
  await host.prompt("after");
  assert.match(String(host.lastPluginError), /observer failed/);
  rejectLate(new Error("late old dispose"));
  await settle();
  assert.match(String(host.lastPluginError), /observer failed/);
  assert.equal(String(host.lastPluginError).includes("late old dispose"), false);
  assert.deepEqual(host.plugins.map(plugin => plugin.version), ["2"]);
  assert.deepEqual(leaked, []);
});
