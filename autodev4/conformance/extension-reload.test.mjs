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

function delayedLoader(state) {
  return async () => {
    if (state.hold) {
      state.entered.resolve();
      await state.release.promise;
    }
    const id = state.hold ? "a" : "b";
    state.hold = false;
    state.runtime = {
      id,
      invalidate() { state.log.push("invalidate:" + id); },
    };
  };
}

test("exclusive reload rejects a concurrent reload and keeps one shutdown", async t => {
  const state = {
    hold: true, log: [], runtime: { id: "old", invalidate() { state.log.push("invalidate:old"); } },
    entered: Promise.withResolvers(), release: Promise.withResolvers(),
  };
  const handlers = {
    session_shutdown: () => state.log.push("shutdown:" + state.runtime.id),
    session_start: () => state.log.push("start:" + state.runtime.id),
  };
  const session = await open(t, () => ({
    runtime: state.runtime, extensions: [extension("worker", handlers)],
  }), delayedLoader(state));
  await session.bindExtensions({ onError() {} });
  const first = session.reload();
  await state.entered.promise;
  assert.equal(session.isIdle, false);
  let idle = false;
  const waiting = session.waitForIdle().then(() => { idle = true; });
  await setImmediate();
  assert.equal(idle, false);
  await assert.rejects(session.reload(), /reload/);
  await assert.rejects(session.prompt("hello"), /reload/);
  await assert.rejects(session.bindExtensions({}), /reload/);
  state.release.resolve();
  await first;
  await waiting;
  assert.equal(session.isIdle, true);
  assert.equal(state.log.filter(item => item.startsWith("shutdown:")).length, 1);
  assert.deepEqual(state.log.filter(item => item !== "start:old"), [
    "shutdown:old", "invalidate:old", "start:a",
  ]);
  const current = session.extensionRunner.createContext();
  current.isIdle();
  await session.reload();
  assert.throws(() => current.isIdle(), /stale/);
  assert.equal(state.runtime.id, "b");
});

test("reload failure releases the pending runtime and allows a later reload", async t => {
  const log = [];
  let fail = true;
  let runtime = { id: "old", invalidate() { log.push("old"); } };
  const session = await open(t, () => ({ runtime, extensions: [] }), async () => {
    if (fail) {
      fail = false;
      runtime = { id: "pending", invalidate() { log.push("pending"); } };
      throw new Error("loader failed");
    }
    runtime = { id: "next", invalidate() { log.push("next"); } };
  });
  await session.bindExtensions({});
  await assert.rejects(session.reload(), /loader failed/);
  assert.equal(session.isIdle, true);
  assert.throws(() => session.extensionRunner.createContext().isIdle(), /stale/);
  assert.deepEqual(log, ["old", "pending"]);
  await session.reload();
  assert.equal(runtime.id, "next");
  session.extensionRunner.createContext().isIdle();
});

test("disposing during reload releases the pending runtime and does not revive the session", async t => {
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const events = [];
  let runtime = { invalidate: () => events.push("old") };
  const session = await open(t, () => ({ runtime, extensions: [] }), async () => {
    entered.resolve();
    await release.promise;
    runtime = { invalidate: () => events.push("pending") };
  });
  await session.bindExtensions({});
  const reload = session.reload();
  await entered.promise;
  session.dispose();
  release.resolve();
  await assert.rejects(reload, /disposed/);
  assert.deepEqual(events, ["old", "pending"]);
  await assert.rejects(session.reload(), /disposed/);
  await assert.rejects(session.prompt("hello"), /disposed/);
});
