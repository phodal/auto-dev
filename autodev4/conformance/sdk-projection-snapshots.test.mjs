import { test } from "node:test";
import assert from "node:assert/strict";
import { createAgentSession, SessionManager } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

test("session projections copy nested data and preserve protocol keys", () => {
  const session = SessionManager.inMemory(process.cwd());
  const metadata = JSON.parse('{"__proto__":{"label":"safe"},"constructor":true,"values":[null,0,-1.25,1e-7,"true","null"]}');
  const message = {
    role: "user", timestamp: 123,
    content: [
      { type: "text", text: "line\nquote\"\\\u0000\uD83D\uDE00" },
      { type: "image", mimeType: "image/png", data: "aB+/".repeat(98304) },
    ],
    metadata,
  };
  session.appendMessage(message);
  const projection = session.buildSessionProjection();
  const snapshot = projection.messages[0];
  assert.deepEqual(snapshot, message);
  assert.equal(Object.getPrototypeOf(snapshot.metadata), Object.prototype);
  assert.equal(Object.hasOwn(snapshot.metadata, "__proto__"), true);
  assert.equal(snapshot.metadata.label, undefined);
  snapshot.content[1].data = "edited";
  snapshot.metadata.__proto__.label = "edited";
  snapshot.metadata.values.splice(0);
  assert.equal(message.metadata.__proto__.label, "safe");
  assert.deepEqual(projection.entries[0].sourceEntry.message, message);
  assert.deepEqual(projection.entries[0].messages[0], message);
  assert.deepEqual(session.buildSessionContext().messages[0], message);
  // Pi exposes live entry views. Snapshots must reflect later edits without sharing containers.
  message.content[0].text = "updated";
  const fresh = session.buildSessionContext().messages[0];
  assert.equal(fresh.content[0].text, "updated");
  assert.notEqual(snapshot.content[0].text, fresh.content[0].text);
});

test("synchronous setter notifications retire with the extension generation", async t => {
  const cwd = process.cwd();
  const entered = Promise.withResolvers();
  const finish = Promise.withResolvers();
  const names = [];
  const loader = await createExtensionResourceLoader({ cwd, factories: [pi => {
    pi.on("session_info_changed", async event => {
      names.push(event.name);
      entered.resolve();
      await finish.promise;
    });
    pi.on("session_info_changed", () => names.push("late"));
  }] });
  t.after(() => loader.dispose());
  const { session } = await createAgentSession({
    cwd, resourceLoader: loader, sessionManager: SessionManager.inMemory(cwd),
    model: { provider: "local", api: "local", id: "test", contextWindow: 4096 },
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  session.setSessionName("first");
  await entered.promise;
  session.dispose();
  finish.resolve();
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(names, ["first"]);
});
