import assert from "node:assert/strict";
import { test } from "node:test";
import { ExtensionHost } from "../host/js/index.mjs";

const id = "local";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const text = value => ({ type: "text", text: value });
const limit = { timeout: 8_000 };

function stream() {
  return () => {
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: "stop", content: [text("finished")],
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; }, result: async () => message };
  };
}

function open(t) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: stream(),
    pluginGrants: [{ id, observeEvents: true }],
  });
  t.after(() => {
    try { host.close(); } catch { /* The assertion path closes after stop. */ }
  });
  return host;
}

async function hang(start, entered) {
  const pending = start();
  const winner = await Promise.race([
    entered.promise.then(() => "entered"),
    pending.then(() => "done", error => { throw error; }),
  ]);
  assert.equal(winner, "entered", "Host did not suspend");
  return { pending };
}

test("stop releases a hung event observer and keeps cleanup delivery", limit, async t => {
  const host = open(t);
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const pluginEvents = [], renderer = [], disposed = [];
  host.subscribe(event => renderer.push(event.type));
  await host.reload([{ id, version: "1", factory: api => {
    api.on("agent_start", async () => {
      pluginEvents.push("v1:agent_start");
      entered.resolve();
      await release.promise;
    });
    api.on("agent_end", () => pluginEvents.push("v1:agent_end"));
    api.onDispose(() => disposed.push("v1"));
  } }]);
  const { pending } = await hang(() => host.prompt("hang"), entered);
  try {
    await host.reload([{ id, version: "2", factory: api => {
      api.on("agent_start", () => pluginEvents.push("v2:agent_start"));
      api.on("agent_end", () => pluginEvents.push("v2:agent_end"));
      api.onDispose(() => disposed.push("v2"));
    } }]);
    const owner = host.attemptId;
    assert.equal(await host.stop(owner), true);
    const run = await pending;
    assert.equal(run.aborted, true);
    assert.ok(run.messages.length > 0);
    assert.deepEqual(pluginEvents.filter(item => item.startsWith("v1:")), ["v1:agent_start", "v1:agent_end"]);
    assert.ok(renderer.includes("agent_start"));
    assert.ok(renderer.includes("agent_end"));
    assert.deepEqual(disposed, ["v1"]);
    assert.equal(host.plugins[0].version, "2");
    assert.equal(host.attemptId, null);
    assert.equal(host.lastPluginError, null);
    assert.equal(await host.stop(owner), false);
    pluginEvents.length = 0;
    const next = await host.prompt("next");
    assert.equal(next.aborted, false);
    assert.deepEqual(pluginEvents, ["v2:agent_start", "v2:agent_end"]);
    host.close();
  } finally {
    release.resolve();
  }
});

test("stop releases a hung agent_end observer", limit, async t => {
  const host = open(t);
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const renderer = [];
  host.subscribe(event => renderer.push(event.type));
  await host.reload([{ id, version: "1", factory: api => {
    api.on("agent_end", async () => { entered.resolve(); await release.promise; });
  } }]);
  const { pending } = await hang(() => host.prompt("hang"), entered);
  try {
    assert.equal(await host.stop(host.attemptId), true);
    const run = await pending;
    assert.equal(run.aborted, true);
    assert.ok(renderer.includes("agent_end"));
    host.close();
  } finally {
    release.resolve();
  }
});
