import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const handled = { output: "handled", exitCode: 0, cancelled: false, truncated: false };

function extension(path, handler) {
  return { path, handlers: new Map([["user_bash", [handler]]]) };
}

async function open(t, handler) {
  const cwd = await mkdtemp(join(workspace, "build", "extension-bash-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, model, streamFn() { throw new Error("Unexpected model request"); },
    resourceLoader: {
      getExtensions: () => ({ runtime: {}, extensions: handler ? [extension("bash-ext", handler)] : [] }),
    },
  });
  t.after(() => session.dispose());
  return session;
}

function event(session, command = "status") {
  return { type: "user_bash", command, excludeFromContext: false, cwd: session.cwd };
}

test("user_bash rejects a malformed event before handlers run", async t => {
  let called = 0;
  const session = await open(t, () => { called++; });
  await assert.rejects(
    () => session.extensionRunner.emitUserBash({ type: "user_bash", command: "status" }),
    /Invalid user_bash event/,
  );
  assert.equal(called, 0);
});

test("undefined user_bash results stay unhandled and do not invent a replacement", async t => {
  const session = await open(t, async () => undefined);
  assert.equal(await session.extensionRunner.emitUserBash(event(session)), undefined);
});

test("thrown user_bash handlers fail closed and report the original error", async t => {
  const errors = [];
  const session = await open(t, async () => { throw new Error("Routing failed"); });
  session.extensionRunner.onError(error => errors.push(error));
  let executed = 0;
  session.executeBash = async () => { executed++; };
  await assert.rejects(() => session.extensionRunner.emitUserBash(event(session)), /Routing failed/);
  assert.equal(executed, 0);
  assert.deepEqual(errors.map(error => error.event), ["user_bash"]);
  assert.match(errors[0].error, /Routing failed/);
});

test("illegal user_bash results block execution and skip later handlers", async t => {
  const errors = [];
  let later = 0;
  const cwd = await mkdtemp(join(workspace, "build", "extension-bash-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, model, streamFn() { throw new Error("Unexpected model request"); },
    resourceLoader: {
      getExtensions: () => ({
        runtime: {},
        extensions: [
          extension("first", async () => ({})),
          extension("second", async () => { later++; return { result: handled }; }),
        ],
      }),
    },
  });
  t.after(() => session.dispose());
  session.extensionRunner.onError(error => errors.push(error));
  let executed = 0;
  session.executeBash = async () => { executed++; };
  await assert.rejects(
    () => session.extensionRunner.emitUserBash(event(session)),
    /Invalid user_bash handler result/,
  );
  assert.equal(executed, 0);
  assert.equal(later, 0);
  assert.match(errors[0].error, /Invalid user_bash handler result/);
});

test("valid user_bash operations and result overrides are returned as-is", async t => {
  const operations = { exec: async () => ({ exitCode: 0 }) };
  const session = await open(t, async current => current.command === "remote"
    ? { operations }
    : { result: handled });
  assert.equal((await session.extensionRunner.emitUserBash(event(session, "remote"))).operations, operations);
  assert.deepEqual(await session.extensionRunner.emitUserBash(event(session)), { result: handled });
});
