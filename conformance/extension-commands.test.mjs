import assert from "node:assert/strict";
import { test } from "node:test";
import { ExtensionHost } from "../host/js/index.mjs";

const id = "local";
const command = "echo";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const plugin = (factory, version = "1") => ({ id, version, factory });
const text = value => ({ type: "text", text: value });

function idleProvider(seen = []) {
  return (model, context, options) => {
    assert.ok(options.signal instanceof AbortSignal);
    const last = context.messages.at(-1);
    seen.push(last?.content?.[0]?.text ?? last?.content ?? "");
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: Date.now(),
      content: [text("finished")], stopReason: "stop",
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function open(t, options = {}) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: idleProvider(options.seen),
    pluginGrants: [{ id, commands: [command] }], ...options,
  });
  t.after(() => host.close());
  return host;
}

test("registerCommand is grant-checked and invokeCommand is the only dispatcher", async t => {
  const seen = [];
  const host = open(t, { seen });
  const calls = [];
  await host.reload([plugin(api => {
    api.registerCommand(command, {
      description: "Echo args",
      handler(args, ctx) {
        assert.equal(Object.isFrozen(ctx), true);
        assert.equal(ctx.principal, "operator");
        assert.equal(ctx.sessionId, host.sessionId);
        assert.equal(ctx.target, "local");
        assert.equal(ctx.cwd, "/test");
        assert.equal(typeof ctx.attemptId, "string");
        assert.ok(ctx.attemptId);
        assert.equal(ctx.attemptId, host.attemptId);
        assert.ok(ctx.signal instanceof AbortSignal);
        calls.push(args);
        return "got:" + args;
      },
    });
  })]);
  assert.equal(Object.isFrozen(host.commands), true);
  assert.deepEqual(host.commands, [{
    name: command, description: "Echo args", pluginId: id, version: "1",
  }]);
  assert.equal(Object.isFrozen(host.commands[0]), true);
  assert.throws(() => host.commands.push({ name: "injected" }));
  assert.deepEqual(host.tools, []);
  assert.equal(await host.invokeCommand(command, "hello world"), "got:hello world");
  assert.equal(await host.invokeCommand(command), "got:");
  assert.equal(host.attemptId, null);
  const run = await host.prompt("/echo from-prompt");
  assert.equal(run.aborted, false);
  assert.deepEqual(calls, ["hello world", ""]);
  assert.deepEqual(seen, ["/echo from-prompt"]);
});

test("a missing return value becomes an empty string and unknown commands fail", async t => {
  const host = open(t);
  await host.reload([plugin(api => {
    api.registerCommand(command, { handler() {} });
  })]);
  assert.equal(await host.invokeCommand(command, "ignored"), "");
  await assert.rejects(host.invokeCommand("missing"), /command|unknown|not/i);
});

test("ungranted or invalid command registration leaves the previous generation active", async t => {
  const host = open(t);
  await host.reload([plugin(api => {
    api.registerCommand(command, { handler: () => "first" });
  })]);
  await assert.rejects(host.reload([plugin(api => {
    api.registerCommand("secret", { handler: () => "nope" });
  })]), /not granted|Command not granted/);
  await assert.rejects(host.reload([plugin(api => {
    api.registerCommand("", { handler() {} });
  })]), /non-empty string name/);
  await assert.rejects(host.reload([plugin(api => {
    api.registerCommand(command, { description: "no handler" });
  })]), /handler/);
  let api;
  await assert.rejects(host.reload([plugin(stage => {
    api = stage;
    stage.registerCommand(command, { handler: () => "denied" });
    throw new Error("factory failed");
  })]), /factory failed/);
  assert.throws(() => api.registerCommand(command, { handler() {} }), /finished/);
  assert.equal(await host.invokeCommand(command), "first");
  assert.equal(host.commands[0].version, "1");
});

test("duplicate command names are rejected instead of Pi suffix rewriting", async t => {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: idleProvider(),
    pluginGrants: [{ id: "a", commands: ["shared"] }, { id: "b", commands: ["shared"] }],
  });
  t.after(() => host.close());
  await assert.rejects(host.reload([
    { id: "a", version: "1", factory: api => api.registerCommand("shared", { handler: () => "a" }) },
    { id: "b", version: "1", factory: api => api.registerCommand("shared", { handler: () => "b" }) },
  ]), /Duplicate/);
  await host.reload([
    { id: "a", version: "1", factory: api => api.registerCommand("shared", { handler: () => "a" }) },
  ]);
  assert.equal(await host.invokeCommand("shared"), "a");
});

test("a running command pins its generation and rejects reentry until the replacement is published", async t => {
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const host = open(t);
  const first = await host.reload([plugin(api => {
    api.registerCommand(command, {
      async handler(args, ctx) {
        entered.resolve({ args, attemptId: ctx.attemptId, frozen: Object.isFrozen(ctx) });
        await Promise.race([
          release.promise,
          new Promise((_, reject) => {
            ctx.signal.addEventListener("abort", () => reject(new Error("stopped")), { once: true });
          }),
        ]);
        return "done:" + args;
      },
    });
  }, "1")]);
  const pending = host.invokeCommand(command, "hold");
  const started = await Promise.race([entered.promise, pending.then(() => assert.fail("Command never started"))]);
  assert.equal(started.attemptId, host.attemptId);
  assert.equal(started.frozen, true);
  try {
    await assert.rejects(host.invokeCommand(command, "again"), /already active/);
    await assert.rejects(host.prompt("during command"), /already active/);
    assert.equal(await host.stop("stale"), false);
    await host.reload([plugin(api => {
      api.registerCommand(command, { handler: () => "second" });
    }, "2")]);
    assert.equal(host.commands[0].version, "1");
    assert.equal(await first.dispose(), false);
  } finally {
    release.resolve();
  }
  assert.equal(await pending, "done:hold");
  assert.equal(host.commands[0].version, "2");
  assert.equal(await host.invokeCommand(command), "second");
});

test("stop signals a pending command and an expired attempt cannot stop a later call", async t => {
  const host = open(t);
  const entered = Promise.withResolvers();
  let aborted = false;
  await host.reload([plugin(api => api.registerCommand(command, {
    handler(args, ctx) {
      return new Promise((resolve, reject) => {
        ctx.signal.addEventListener("abort", () => { aborted = true; reject(new Error("stopped")); }, { once: true });
        entered.resolve();
      });
    },
  }))]);
  const pending = host.invokeCommand(command, "stop-me");
  await Promise.race([entered.promise, pending.then(() => assert.fail("Command never started"))]);
  const owner = host.attemptId;
  assert.equal(typeof owner, "string");
  assert.equal(await host.stop(owner), true);
  await assert.rejects(pending, /stopped|abort/i);
  assert.equal(aborted, true);
  assert.equal(await host.stop(owner), false);
  assert.equal(host.attemptId, null);
});

test("prompt cannot start a command and a command cannot start while a prompt is active", async t => {
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  let invoked = 0;
  const host = open(t, {
    streamFn: (model, context, options) => {
      entered.resolve();
      const message = {
        role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: Date.now(),
        content: [text("finished")], stopReason: "stop",
      };
      return {
        async *[Symbol.asyncIterator]() {
          await release.promise;
          yield { type: "done", reason: "stop", message };
        },
        result: async () => { await release.promise; return message; },
      };
    },
  });
  await host.reload([plugin(api => {
    api.registerCommand(command, { handler() { invoked++; return "ran"; } });
  })]);
  const pending = host.prompt("/echo during-stream");
  await Promise.race([entered.promise, pending.then(() => assert.fail("Prompt never started"))]);
  try {
    await assert.rejects(host.invokeCommand(command), /already active/);
    assert.equal(invoked, 0);
  } finally {
    release.resolve();
  }
  assert.equal((await pending).aborted, false);
  assert.equal(invoked, 0);
});
