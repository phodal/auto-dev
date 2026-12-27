import assert from "node:assert/strict";
import { test } from "node:test";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { JsAgentSession } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof JsAgentSession !== "function") {
  throw new Error("Compiled Kotlin AgentSession is required");
}

function extension(path, handlers) {
  return { path, handlers: new Map(Object.entries(handlers).map(([type, handler]) => [type, [handler]])) };
}

async function open(t, resourceLoader, extra = {}) {
  const { session } = await createAgentSession({
    model: { provider: "local", id: "demo", api: "test", contextWindow: 4096 },
    streamFn() { throw new Error("Unexpected model request"); },
    resourceLoader,
    ...extra,
  });
  t.after(() => session.dispose());
  return session;
}

test("a later reload after loader failure does not revive retired callbacks", async t => {
  const log = [];
  let fail = true;
  let runtime = { id: "old", invalidate() { log.push("invalidate:old"); } };
  const handlers = {
    session_shutdown: () => log.push("shutdown:" + runtime.id),
    session_start: () => log.push("start:" + runtime.id),
  };
  const session = await open(t, {
    getExtensions: () => ({ runtime, extensions: [extension("worker", handlers)] }),
    reload: async () => {
      if (fail) {
        fail = false;
        runtime = { id: "pending", invalidate() { log.push("invalidate:pending"); } };
        throw new Error("loader failed");
      }
      runtime = { id: "next", invalidate() { log.push("invalidate:next"); } };
    },
  });
  await session.bindExtensions({});
  const stale = session.extensionRunner.createContext();
  await assert.rejects(session.reload(), /loader failed/);
  assert.deepEqual(log.filter(item => item !== "start:old"), [
    "shutdown:old", "invalidate:old", "invalidate:pending",
  ]);
  await session.reload();
  assert.equal(runtime.id, "next");
  assert.throws(() => stale.isIdle(), /stale/);
  assert.deepEqual(log.filter(item => item !== "start:old"), [
    "shutdown:old", "invalidate:old", "invalidate:pending", "start:next",
  ]);
  session.extensionRunner.createContext().isIdle();
});

test("settings reload failure after retirement still allows a later reload", async t => {
  const log = [];
  let failSettings = true;
  let runtime = { id: "old", invalidate() { log.push("old"); } };
  const session = await open(t, {
    getExtensions: () => ({ runtime, extensions: [] }),
    reload: async () => {
      runtime = { id: "next", invalidate() { log.push("next"); } };
    },
  }, {
    settingsManager: {
      getRetrySettings: () => null,
      getSettings: () => ({}),
      reload: async () => {
        if (failSettings) {
          failSettings = false;
          throw new Error("settings failed");
        }
      },
    },
  });
  await session.bindExtensions({});
  await assert.rejects(session.reload(), /settings failed/);
  assert.equal(session.isIdle, true);
  assert.throws(() => session.extensionRunner.createContext().isIdle(), /stale/);
  assert.deepEqual(log, ["old"]);
  await session.reload();
  assert.equal(runtime.id, "next");
  session.extensionRunner.createContext().isIdle();
});
