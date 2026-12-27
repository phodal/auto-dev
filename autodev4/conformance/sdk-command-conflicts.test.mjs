import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ExtensionHost } from "../host/js/index.mjs";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

function reply(seen) {
  return (_model, context) => {
    const user = [...(context.messages ?? [])].reverse().find(message => message.role === "user");
    const text = user?.content?.[0]?.text ?? user?.content ?? "";
    seen.push(text);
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
  const cwd = await mkdtemp(join(workspace, "sdk-command-conflicts-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const resourceLoader = await createExtensionResourceLoader({ cwd, factories });
  const { session } = await createAgentSession({
    cwd, model, resourceLoader,
    streamFn: extra.streamFn ?? (() => { throw new Error("Unexpected model request"); }),
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  const runner = session.extensionRunner;
  if (typeof runner?.getCommand !== "function" || typeof runner.getRegisteredCommands !== "function") {
    throw new Error("Production Kotlin session.extensionRunner is missing command query methods");
  }
  return { session, runner, loader: resourceLoader };
}

function listed(runner) {
  return runner.getRegisteredCommands().map(command => ({
    name: command.name,
    invocationName: command.invocationName,
    description: command.description,
    path: command.sourceInfo?.path,
  }));
}

test("unique commands keep their names and execute through prompt", async t => {
  const seen = [];
  const { session, runner } = await open(t, [
    pi => pi.registerCommand("cmd-a", { description: "A", handler: args => seen.push("a:" + args) }),
    pi => pi.registerCommand("cmd-b", { description: "B", handler: args => seen.push("b:" + args) }),
  ]);
  assert.deepEqual(listed(runner).map(item => item.invocationName).sort(), ["cmd-a", "cmd-b"]);
  assert.equal(runner.getCommand("cmd-a").invocationName, "cmd-a");
  assert.equal(runner.getCommand("missing"), undefined);
  assert.deepEqual(runner.getCommandDiagnostics(), []);
  assert.equal(await session.promptWithResult("/cmd-a hello"), "handled");
  assert.deepEqual(seen, ["a:hello"]);
  await assert.rejects(session.steer("/cmd-a queued"), /cannot be queued/);
});

test("duplicate commands are suffixed in insertion order and looked up by invocation name", async t => {
  const calls = [];
  const seen = [];
  const { session, runner } = await open(t, [
    pi => pi.registerCommand("shared-cmd", {
      description: "First command", handler: args => calls.push("first:" + args),
    }),
    pi => pi.registerCommand("shared-cmd", {
      description: "Second command", handler: args => calls.push("second:" + args),
    }),
  ], { streamFn: reply(seen) });
  assert.deepEqual(listed(runner), [
    { name: "shared-cmd", invocationName: "shared-cmd:1", description: "First command", path: "<inline:1>" },
    { name: "shared-cmd", invocationName: "shared-cmd:2", description: "Second command", path: "<inline:2>" },
  ]);
  assert.deepEqual(runner.getCommandDiagnostics(), []);
  assert.equal(runner.getCommand("shared-cmd"), undefined);
  assert.equal(runner.getCommand("shared-cmd:1").description, "First command");
  assert.equal(runner.getCommand("shared-cmd:2").description, "Second command");
  await runner.getCommand("shared-cmd:1").handler("one", runner.createCommandContext());
  await runner.getCommand("shared-cmd:2").handler("two", runner.createCommandContext());
  assert.equal(await session.promptWithResult("/shared-cmd:2 from-prompt"), "handled");
  assert.equal(await session.promptWithResult("/shared-cmd bare"), "started");
  assert.deepEqual(calls, ["first:one", "second:two", "second:from-prompt"]);
  assert.deepEqual(seen, ["/shared-cmd bare"]);
  await assert.rejects(session.followUp("/shared-cmd:1 queued"), /cannot be queued/);
});

test("a generated suffix yields to an already reserved invocation name", async t => {
  const { runner } = await open(t, [
    pi => pi.registerCommand("shared", { description: "first shared", handler() {} }),
    pi => pi.registerCommand("shared:1", { description: "literal suffix", handler() {} }),
    pi => pi.registerCommand("shared", { description: "second shared", handler() {} }),
  ]);
  assert.deepEqual(listed(runner).map(item => [item.name, item.invocationName, item.description]), [
    ["shared", "shared:1", "first shared"],
    ["shared:1", "shared:1:2", "literal suffix"],
    ["shared", "shared:2", "second shared"],
  ]);
  assert.equal(runner.getCommand("shared:1").description, "first shared");
  assert.equal(runner.getCommand("shared:1:2").description, "literal suffix");
  assert.equal(runner.getCommand("shared"), undefined);
});

test("a unique extension command keeps a reserved builtin slash name", async t => {
  const seen = [];
  const { session, runner } = await open(t, [
    pi => pi.registerCommand("model", { description: "extension model", handler: args => seen.push(args) }),
  ]);
  assert.equal(runner.getCommand("model").invocationName, "model");
  assert.equal(await session.promptWithResult("/model gpt"), "handled");
  assert.deepEqual(seen, ["gpt"]);
});

test("stale runners cannot query or keep serving commands after reload or dispose", async t => {
  const { session, runner, loader } = await open(t, [
    pi => pi.registerCommand("note", { handler() {} }),
  ]);
  const previous = runner;
  await session.reload();
  assert.throws(() => previous.getCommand("note"), /stale/);
  assert.throws(() => previous.getRegisteredCommands(), /stale/);
  assert.throws(() => previous.getCommandDiagnostics(), /stale/);
  assert.equal(session.extensionRunner.getCommand("note").name, "note");
  const current = session.extensionRunner;
  session.dispose();
  assert.throws(() => current.getCommand("note"), /stale/);
  await loader.dispose();
});

test("ExecutionHost still rejects duplicate command names", async t => {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model,
    streamFn: reply([]),
    pluginGrants: [{ id: "a", commands: ["shared"] }, { id: "b", commands: ["shared"] }],
  });
  t.after(() => host.close());
  await assert.rejects(host.reload([
    { id: "a", version: "1", factory: api => api.registerCommand("shared", { handler: () => "a" }) },
    { id: "b", version: "1", factory: api => api.registerCommand("shared", { handler: () => "b" }) },
  ]), /Duplicate/);
});
