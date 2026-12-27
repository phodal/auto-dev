import assert from "node:assert/strict";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { ExtensionHost } from "../host/js/index.mjs";

const id = "local";
const name = "echo_tool";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const parameters = { type: "object", properties: { input: { type: "string" } }, required: ["input"] };
const text = text => ({ type: "text", text });
const tool = (execute, effect = "read") => ({ name, label: "Echo", description: name, parameters, execute, effect });
const plugin = (factory, version = "1") => ({ id, version, factory });

function provider() {
  let calls = 0;
  return (model, context, options) => {
    assert.ok(options.signal instanceof AbortSignal);
    const done = context.messages.at(-1).role === "toolResult";
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: Date.now(),
      content: done ? [text("finished")] : [{
        type: "toolCall", name, id: "call" + ++calls, arguments: { input: context.messages.at(-1).content[0].text },
      }], stopReason: done ? "stop" : "toolUse",
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function open(t, options = {}) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: provider(),
    pluginGrants: [{ id, tools: { [name]: "read" }, observeEvents: true }], ...options,
  });
  t.after(() => host.close());
  return host;
}

async function invoke(host, input) {
  const run = await host.prompt(input);
  assert.equal(run.aborted, false);
  const result = run.messages.find(m => m.role === "toolResult");
  assert.ok(result, JSON.stringify(run.messages));
  return result;
}

test("a running attempt pins its module, grant and subscriptions until agent_end", async t => {
  const entered = Promise.withResolvers();
  const proceed = Promise.withResolvers();
  const events = [];
  const host = open(t, {
    async authorize(request) {
      events.push(["permission", request.version, request.arguments.input]);
      if (request.version === "local@1") {
        entered.resolve(request);
        await proceed.promise;
      }
      return true;
    },
  });
  const source = version => plugin(async api => {
    const event = (kind, context) => events.push([kind, version, context.sessionId]);
    await Promise.resolve();
    api.on("agent_start", (e, context) => event(e.type, context));
    api.on("agent_end", (e, context) => event(e.type, context));
    api.registerTool(tool(async (id, args, signal, update, ctx) => {
      assert.ok(Object.isFrozen(ctx));
      assert.equal(ctx, api.binding);
      return { content: [text(version + " " + args.input)] };
    }));
    api.onDispose(() => event("dispose", api.binding));
    return () => event("factory", api.binding);
  }, version);
  const first = await host.reload([source("1")]);
  const pending = invoke(host, "first");
  const operation = await Promise.race([entered.promise, pending.then(() => assert.fail("Missing permission check"))]);
  assert.equal(operation.attemptId, host.attemptId);
  assert.deepEqual(operation.binding, {
    sessionId: host.sessionId, cwd: "/test", principal: "operator", target: "local",
  });
  try {
    assert.equal(await host.stop("stale"), false);
    assert.equal(await host.steer("stale", "ignore"), false);
    const superseded = await host.reload([source("2")]);
    await host.reload([source("3")]);
    assert.equal(await first.dispose(), false);
    assert.equal(await superseded.dispose(), false);
    assert.equal(host.plugins[0].version, "1");
    assert.deepEqual(events.slice(-2), [["factory", "2", host.sessionId], ["dispose", "2", host.sessionId]]);
  } finally {
    proceed.resolve();
  }
  assert.equal((await pending).content[0].text, "1 first");
  assert.equal(host.plugins[0].version, "3");
  assert.equal((await invoke(host, "second")).content[0].text, "3 second");
  host.close();
  assert.deepEqual(events.map(e => e.slice(0, 2)), [
    ["agent_start", "1"], ["permission", "local@1"], ["factory", "2"], ["dispose", "2"],
    ["agent_end", "1"], ["factory", "1"], ["dispose", "1"],
    ["agent_start", "3"], ["permission", "local@3"], ["agent_end", "3"], ["factory", "3"], ["dispose", "3"],
  ]);
});

test("ungranted plans do not import code, and a rejected candidate releases only its own resources", async t => {
  const events = [];
  const modules = new Map([
    ["builtin", { default(api) {
      api.onDispose(() => events.push("released"));
      api.registerTool(tool(() => ({ content: [text("previous")] })));
    } }],
    ["failure", { default: async api => {
      api.onDispose(() => events.push("cleanup"));
      await Promise.resolve();
      throw new Error("factory failed");
    } }],
  ]);
  const host = open(t, { importer: async key => { events.push(key); return modules.get(key); } });
  const allowed = { id, version: "1", path: "builtin" };
  await assert.rejects(host.reload([allowed, { ...allowed, id: "untrusted" }]), /not granted/);
  await assert.rejects(host.reload([allowed, allowed]), /Duplicate plugin/);
  assert.deepEqual(events, []);
  await host.reload([allowed]);
  await assert.rejects(host.reload([{ ...allowed, path: "failure" }]), /factory failed/);
  assert.deepEqual(events, ["builtin", "failure", "cleanup"]);
  let api;
  await assert.rejects(host.reload([plugin(stage => {
    api = stage;
    stage.onDispose(() => events.push("denied"));
    stage.registerTool(tool(() => {}, "write"));
  })]), /not granted/);
  assert.throws(() => api.registerTool(tool(() => {})), /finished/);
  assert.equal((await invoke(host, "test")).content[0].text, "previous");
  await host.reload([]);
  assert.deepEqual(events, ["builtin", "failure", "cleanup", "denied", "released"]);
});

test("a fresh entry is imported from the same path and a syntax error leaves the last generation active", async t => {
  const root = await mkdtemp(join(tmpdir(), "autodev3-esm-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const path = join(root, "plugin.mjs");
  const host = open(t);
  for (const version of ["1", "2"]) {
    await writeFile(path, 'export default api => api.registerTool({name:"echo_tool",description:"test",parameters:' +
      JSON.stringify(parameters) + ',execute:() => ({content:[{ type:"text", text:"' + version + '" }]})});');
    await host.reload([{ id, version, path }]);
    assert.equal((await invoke(host, version)).content[0].text, version);
  }
  await writeFile(path, "export default (");
  await assert.rejects(host.reload([{ id, version: "3", path }]), /Failed to import/);
  assert.equal((await invoke(host, "after")).content[0].text, "2");
});

test("write effects require a per-call authorization, and event observers cannot mutate another delivery", async t => {
  const options = { pluginGrants: [{ id, tools: { [name]: "write" }, observeEvents: true }] };
  const host = open(t, options);
  let executed = false;
  let observed = 0;
  const handle = await host.reload([plugin(api => {
    api.on("agent_start", event => { event.type = "different"; throw new Error("observer failed"); });
    api.on("agent_start", () => { observed++; });
    api.registerTool(tool(() => { executed = true; return { content: [] }; }, "write"));
  })]);
  const result = await invoke(host, "test");
  assert.equal(observed, 1);
  assert.equal(result.isError, true);
  assert.match(host.lastPluginError, /observer failed/);
  assert.match(result.content[0].text, /Permission denied/);
  assert.equal(executed, false);
  assert.equal(await handle.dispose(), true);
});

test("stop signals a pending JavaScript tool, and an expired attempt cannot stop a later run", async t => {
  const host = open(t);
  const entered = Promise.withResolvers();
  let aborted = false;
  await host.reload([plugin(api => api.registerTool(tool((id, args, signal) => new Promise((resolve, reject) => {
    signal.addEventListener("abort", () => { aborted = true; reject(new Error("stopped")); }, { once: true });
    entered.resolve();
  }))))]);
  const pending = host.prompt("stop");
  await Promise.race([entered.promise, pending.then(() => assert.fail("Tool never started"))]);
  const owner = host.attemptId;
  assert.equal(await host.stop(owner), true);
  assert.equal((await pending).aborted, true);
  assert.equal(aborted, true);
  assert.equal(await host.stop(owner), false);
});
