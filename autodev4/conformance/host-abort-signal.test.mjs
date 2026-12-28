import assert from "node:assert/strict";
import { test } from "node:test";
import { ExtensionHost } from "../host/js/index.mjs";

const id = "local";
const name = "echo";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const parameters = { type: "object", properties: { text: { type: "string" } }, required: ["text"] };
const text = value => ({ type: "text", text: value });
const limit = { timeout: 8_000 };
const echo = execute => ({ name, label: name, description: name, parameters, execute, effect: "read" });

function stream(tool = false) {
  return (_, context) => {
    const last = context.messages.at(-1);
    const done = !tool || last.role === "toolResult";
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: done ? "stop" : "toolUse",
      content: done ? [text("finished")] : [{
        type: "toolCall", id: "call", name, arguments: { text: last.content[0].text },
      }],
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; }, result: async () => message };
  };
}

function open(t, tool = false) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: stream(tool),
    authorize: () => true,
    pluginGrants: [{ id, observeEvents: true, tools: { [name]: "read" }, interceptTools: [name] }],
  });
  t.after(() => {
    try { host.close(); } catch { /* Assertion paths close after stop. */ }
  });
  return host;
}

function view(context, host) {
  assert.equal(Object.isFrozen(context), true);
  assert.equal(context.principal, "operator");
  assert.equal(context.sessionId, host.sessionId);
  assert.equal(context.target, "local");
  assert.equal(context.cwd, "/test");
  assert.ok(context.signal instanceof AbortSignal);
  assert.equal(context.signal.aborted, false);
  assert.throws(() => { context.cwd = "/evil"; });
  return context.signal;
}

function waitAbort(signal) {
  assert.ok(signal instanceof AbortSignal, "Missing attempt AbortSignal");
  if (signal.aborted) return Promise.resolve();
  return new Promise(resolve => signal.addEventListener("abort", resolve, { once: true }));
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

test("ordinary observers receive this attempt signal and keep a frozen read view", limit, async t => {
  const host = open(t);
  const seen = [];
  await host.reload([{ id, version: "1", factory: api => {
    api.on("agent_start", (_event, context) => { seen.push(["start", view(context, host), context]); });
    api.on("agent_end", (_event, context) => { seen.push(["end", view(context, host), context]); });
  } }]);
  const first = await host.prompt("one");
  assert.equal(first.aborted, false);
  assert.equal(host.lastPluginError, null);
  assert.equal(seen.length, 2);
  assert.equal(seen[0][1], seen[1][1]);
  assert.notEqual(seen[0][2], seen[1][2]);
  const previous = seen[0][1];
  seen.length = 0;
  const second = await host.prompt("two");
  assert.equal(second.aborted, false);
  assert.equal(host.lastPluginError, null);
  assert.equal(seen.length, 2);
  assert.equal(previous.aborted, false);
  assert.notEqual(seen[0][1], previous);
  assert.equal(seen[0][1], seen[1][1]);
});

test("tool_call and tool_result share the tool execute signal for this attempt", limit, async t => {
  const host = open(t, true);
  let executeSignal, callSignal, resultSignal, binding;
  await host.reload([{ id, version: "1", factory: api => {
    binding = api.binding;
    api.registerTool(echo((_id, args, signal, _update, ctx) => {
      executeSignal = signal;
      assert.equal(ctx, api.binding);
      assert.equal(Object.isFrozen(ctx), true);
      return { content: [text(args.text)] };
    }));
    api.on("tool_call", (_event, context) => { callSignal = view(context, host); });
    api.on("tool_result", (_event, context) => { resultSignal = view(context, host); });
  } }]);
  const run = await host.prompt("hello");
  assert.equal(run.aborted, false);
  assert.equal(host.lastPluginError, null);
  assert.ok(executeSignal instanceof AbortSignal);
  assert.ok(callSignal instanceof AbortSignal);
  assert.ok(resultSignal instanceof AbortSignal);
  assert.equal(callSignal, executeSignal);
  assert.equal(resultSignal, executeSignal);
  assert.equal("signal" in binding, false);
});

test("stop aborting the attempt signal lets cooperative observers and interceptors finish", limit, async t => {
  for (const stage of ["agent_start", "tool_call", "tool_result"]) {
    const host = open(t, stage !== "agent_start");
    const entered = Promise.withResolvers();
    const observed = Promise.withResolvers();
    const late = [];
    const ended = [];
    let captured;
    await host.reload([{ id, version: "1", factory: api => {
      if (stage !== "agent_start") {
        api.registerTool(echo((_id, args) => ({ content: [text(args.text)] })));
      }
      api.on(stage, async (_event, context) => {
        captured = context.signal;
        entered.resolve();
        await waitAbort(context.signal);
        late.push(context.signal.aborted);
        observed.resolve();
      });
      if (stage === "agent_start") api.on("agent_end", (_event, context) => {
        ended.push([context.signal === captured, context.signal.aborted]);
      });
    } }]);
    const { pending } = await hang(() => host.prompt("hang"), entered);
    assert.ok(captured instanceof AbortSignal);
    const owner = host.attemptId;
    assert.equal(await host.stop("stale"), false);
    assert.equal(captured.aborted, false);
    assert.equal(await host.stop(owner), true);
    const run = await pending;
    assert.equal(run.aborted, true);
    assert.equal(captured.aborted, true);
    await observed.promise;
    assert.deepEqual(late, [true]);
    if (stage === "agent_start") assert.deepEqual(ended, [[true, true]]);
    const nextEntered = Promise.withResolvers();
    let nextSignal;
    await host.reload([{ id, version: "2", factory: api => {
      if (stage !== "agent_start") {
        api.registerTool(echo((_id, args) => ({ content: [text(args.text)] })));
      }
      api.on(stage, (_event, context) => {
        nextSignal = context.signal;
        nextEntered.resolve();
      });
    } }]);
    const next = host.prompt("next");
    await nextEntered.promise;
    const finished = await next;
    assert.equal(finished.aborted, false);
    assert.equal(captured.aborted, true);
    assert.notEqual(nextSignal, captured);
    assert.equal(nextSignal.aborted, false);
    host.close();
  }
});

test("an uncooperative observer Promise is not claimed as cancelled after stop", limit, async t => {
  const host = open(t);
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const late = [];
  const finished = Promise.withResolvers();
  let captured;
  await host.reload([{ id, version: "1", factory: api => {
    api.on("agent_start", async (_event, context) => {
      captured = context.signal;
      entered.resolve();
      await release.promise;
      late.push(["after-release", context.signal.aborted, context.signal === captured]);
      finished.resolve();
    });
  } }]);
  const { pending } = await hang(() => host.prompt("hang"), entered);
  try {
    assert.ok(captured instanceof AbortSignal);
    assert.equal(await host.stop(host.attemptId), true);
    const run = await pending;
    assert.equal(run.aborted, true);
    assert.equal(captured.aborted, true);
    assert.deepEqual(late, []);
    host.close();
    release.resolve();
    await finished.promise;
    assert.deepEqual(late, [["after-release", true, true]]);
  } finally {
    release.resolve();
  }
});

test("snapshot dispatch still delivers later handlers that share this attempt signal", limit, async t => {
  const host = open(t);
  const calls = [];
  await host.reload([{ id, version: "1", factory: api => {
    api.on("agent_end", (_event, context) => {
      calls.push(["A", context.signal instanceof AbortSignal, Object.isFrozen(context)]);
      stopB();
    });
    var stopB = api.on("agent_end", (_event, context) => {
      calls.push(["B", context.signal instanceof AbortSignal, Object.isFrozen(context)]);
    });
    api.on("agent_end", (_event, context) => {
      calls.push(["C", context.signal instanceof AbortSignal, Object.isFrozen(context)]);
    });
  } }]);
  await host.prompt("one");
  assert.equal(host.lastPluginError, null);
  assert.deepEqual(calls, [["A", true, true], ["B", true, true], ["C", true, true]]);
  await host.prompt("two");
  assert.equal(host.lastPluginError, null);
  assert.deepEqual(calls, [
    ["A", true, true], ["B", true, true], ["C", true, true],
    ["A", true, true], ["C", true, true],
  ]);
});
