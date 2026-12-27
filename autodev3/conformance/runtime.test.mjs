import assert from "node:assert/strict";
import { mkdtemp, mkdir, readdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { SessionManager } from "../coding-agent/js/session.mjs";
import {
  createAgentSessionFromServices, createAgentSessionRuntime, createAgentSessionServices,
  MissingSessionCwdError, SessionImportFileNotFoundError,
} from "../coding-agent/js/runtime.mjs";

const model = { provider: "local", id: "demo", api: "test", reasoning: false, contextWindow: 4096 };

async function setup(t, persisted = false, configure = () => ({})) {
  const cwd = await mkdtemp(join(tmpdir(), "autodev3-runtime-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const directory = join(cwd, "sessions");
  const sessionManager = persisted ? SessionManager.create(cwd, directory) : SessionManager.inMemory(cwd);
  const open = async target => {
    const options = configure(target);
    const services = await createAgentSessionServices({ ...target, ...options });
    const result = await createAgentSessionFromServices({ services, ...target, model, ...options });
    return { ...result, services, diagnostics: services.diagnostics };
  };
  const runtime = await createAgentSessionRuntime(open, { cwd, agentDir: cwd, sessionManager });
  t.after(() => runtime.dispose());
  return { runtime, cwd, directory };
}

test("standalone runtime binds setup before callbacks and revokes captured capabilities", async t => {
  const { runtime } = await setup(t);
  assert.deepEqual(runtime.session.getActiveToolNames(), []);
  const original = runtime.session;
  const events = [];
  runtime.setBeforeSessionInvalidate(() => events.push("invalidate"));
  runtime.setRebindSession(session => {
    assert.equal(runtime.session, session);
    events.push("rebind");
  });
  let context, sessionView, send;
  await runtime.newSession({
    setup(manager) {
      manager.appendMessage({ role: "user", content: "draft", timestamp: 1 });
      events.push("setup");
    },
    withSession(replacement) {
      context = replacement;
      sessionView = replacement.sessionManager;
      send = replacement.sendMessage;
      assert.equal(sessionView.getSessionId(), runtime.session.sessionId);
      assert.equal(sessionView.appendMessage, undefined);
      assert.equal(runtime.session.messages.at(-1).content, "draft");
      events.push("callback");
    },
  });
  assert.deepEqual(events, ["invalidate", "setup", "rebind", "callback"]);
  assert.throws(() => original.createReplacedSessionContext(), /disposed/);
  const user = runtime.session.getUserMessagesForForking()[0];
  const before = runtime.session.sessionManager;
  const result = await runtime.fork(user.entryId);
  assert.deepEqual(result, { cancelled: false, selectedText: "draft" });
  assert.equal(runtime.session.messages.length, 0);
  assert.equal(before.buildSessionContext().messages.length, 1);
  assert.throws(() => context.cwd, /disposed/);
  assert.throws(() => sessionView.getSessionId(), /disposed/);
  assert.throws(() => send({ content: "late" }), /disposed/);
});

test("import validates cwd, rolls back its copy, and passes the destination cwd to the host", async t => {
  const { runtime, cwd, directory } = await setup(t, true);
  const original = runtime.session;
  const source = join(cwd, "source.jsonl");
  await assert.rejects(runtime.importFromJsonl(source), SessionImportFileNotFoundError);
  await writeFile(source, JSON.stringify({
    type: "session", version: 3, id: "source", cwd: join(cwd, "missing"), timestamp: new Date().toISOString(),
  }) + "\n");
  await assert.rejects(runtime.importFromJsonl(source), MissingSessionCwdError);
  assert.equal(runtime.session, original);
  assert.deepEqual(await readdir(directory), []);
  const other = join(cwd, "other");
  await mkdir(other);
  await runtime.importFromJsonl(source, other);
  assert.equal(runtime.cwd, other);
  assert.deepEqual(await readdir(directory), ["source.jsonl"]);
  await runtime.importFromJsonl(source, other);
  assert.deepEqual((await readdir(directory)).sort(), ["source-1.jsonl", "source.jsonl"]);
});

test("failed creation leaves the current binding active and disposal is idempotent", async t => {
  let reject = true;
  const { runtime } = await setup(t, false, target => {
    if (target.sessionStartEvent && reject) throw new Error("loader failed");
    return {};
  });
  const initial = runtime.session;
  await assert.rejects(runtime.newSession(), /loader failed/);
  assert.equal(runtime.session, initial);
  assert.equal(initial.createReplacedSessionContext().sessionManager.getSessionId(), initial.sessionId);
  reject = false;
  await runtime.newSession();
  assert.notEqual(runtime.session, initial);
  await Promise.all([runtime.dispose(), runtime.dispose()]);
  await assert.rejects(runtime.newSession(), /disposed/);
});

test("saved extension actions cannot replace another session after invalidation", async t => {
  const { runtime } = await setup(t, false, () => {
    const loaded = { extensions: [], runtime: {} };
    return { resourceLoader: { getExtensions: () => loaded } };
  });
  const session = runtime.session;
  await session.bindExtensions({ commandContextActions: { newSession: () => runtime.newSession() } });
  const context = session.extensionRunner.createContext();
  const change = context.newSession;
  const read = context.sessionManager.getBranch;
  await change();
  const replacement = runtime.session;
  assert.throws(change, /stale/);
  assert.throws(read, /stale/);
  assert.equal(runtime.session, replacement);
});

test("restores the branch model and clamps the recorded reasoning level", async t => {
  const selected = { ...model, id: "alternate", reasoning: true };
  const { runtime } = await setup(t, false, ({ sessionManager }) => {
    sessionManager.appendModelChange(model.provider, selected.id);
    sessionManager.appendThinkingLevelChange("max");
    sessionManager.appendMessage({ role: "user", content: "resume", timestamp: 1 });
    const modelRuntime = {
      hasConfiguredAuth: key => key === model.provider,
      getAvailableSnapshot: () => [model, selected],
      getModel: (key, id) => key === model.provider && id === selected.id ? selected : undefined,
    };
    return { model: undefined, modelRuntime };
  });
  assert.equal(runtime.session.model.id, selected.id);
  assert.equal(runtime.session.thinkingLevel, "high");
  assert.equal(runtime.session.sessionManager.getEntryCount(), 3);
});

test("exit drains retired writes even if another credential write fails", async t => {
  const retired = Promise.withResolvers();
  const { runtime } = await setup(t, false, target => ({
    modelRuntime: target.sessionStartEvent
      ? { settleCredentialWrites: async () => { throw new Error("write failed"); } }
      : { dispose: () => retired.promise },
  }));
  await runtime.newSession();
  let finished = false;
  const closing = assert.rejects(runtime.dispose(), /write failed/).finally(() => { finished = true; });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(finished, false);
  retired.resolve();
  await closing;
});
