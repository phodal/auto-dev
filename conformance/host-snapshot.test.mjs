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

function stream(calls = []) {
  return (_, context) => {
    const last = context.messages.at(-1);
    const done = calls.length === 0 || last.role === "toolResult";
    const prompt = last.content?.[0]?.text ?? "go";
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: done ? "stop" : "toolUse",
      content: done ? [text("finished")] : calls.map((tool, index) => ({
        type: "toolCall", id: "call" + (index + 1), name: tool,
        arguments: { text: calls.length === 2 ? (index === 0 ? "a" : "b") : prompt },
      })),
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; }, result: async () => message };
  };
}

function open(t, options = {}) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model,
    streamFn: stream(options.calls ?? (options.tool ? [name] : [])),
    authorize: () => true,
    pluginGrants: [{
      id, observeEvents: true, tools: { [name]: "read" }, interceptTools: [name], ...options.grant,
    }],
  });
  t.after(() => {
    try { host.close(); } catch { /* Assertion paths close after stop. */ }
  });
  return host;
}

async function reload(host, factory, version = "1") {
  return host.reload([{ id, version, factory }]);
}

test("ordinary events keep a handler cancelled mid-round and skip it next time", limit, async t => {
  const host = open(t);
  const calls = [];
  await reload(host, api => {
    api.on("agent_end", () => { calls.push("A"); stopB(); });
    var stopB = api.on("agent_end", () => { calls.push("B"); });
    api.on("agent_end", () => { calls.push("C"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B", "C"]);
  await host.prompt("two");
  assert.deepEqual(calls, ["A", "B", "C", "A", "C"]);
});

test("self-removal does not skip the neighbour on the same event", limit, async t => {
  const host = open(t);
  const calls = [];
  await reload(host, api => {
    const unsubscribe = api.on("agent_end", () => { calls.push("A"); unsubscribe(); });
    api.on("agent_end", () => { calls.push("B"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B"]);
  await host.prompt("two");
  assert.deepEqual(calls, ["A", "B", "B"]);
});

test("duplicate ordinary-event registrations unsubscribe independently", limit, async t => {
  const host = open(t);
  const calls = [];
  const stops = [];
  await reload(host, api => {
    const shared = () => { calls.push("shared"); };
    stops.push(api.on("agent_end", shared));
    stops.push(api.on("agent_end", () => { calls.push("B"); }));
    stops.push(api.on("agent_end", shared));
  });
  stops[2]();
  stops[2]();
  await host.prompt("one");
  assert.deepEqual(calls, ["shared", "B"]);
  stops[0]();
  calls.length = 0;
  await host.prompt("two");
  assert.deepEqual(calls, ["B"]);
});

test("tool_call keeps a handler cancelled mid-round and skips it next time", limit, async t => {
  const host = open(t, { tool: true });
  const calls = [];
  await reload(host, api => {
    api.registerTool(echo((_id, args) => ({ content: [text(args.text)] })));
    api.on("tool_call", () => { calls.push("A"); stopB(); });
    var stopB = api.on("tool_call", () => { calls.push("B"); });
    api.on("tool_call", () => { calls.push("C"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B", "C"]);
  await host.prompt("two");
  assert.deepEqual(calls, ["A", "B", "C", "A", "C"]);
});

test("tool_result keeps a handler cancelled mid-round and skips it next time", limit, async t => {
  const host = open(t, { tool: true });
  const calls = [];
  await reload(host, api => {
    api.registerTool(echo((_id, args) => ({ content: [text(args.text)] })));
    api.on("tool_result", () => { calls.push("A"); stopB(); });
    var stopB = api.on("tool_result", () => { calls.push("B"); });
    api.on("tool_result", () => { calls.push("C"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B", "C"]);
  await host.prompt("two");
  assert.deepEqual(calls, ["A", "B", "C", "A", "C"]);
});

test("an observer exception still delivers later handlers from the same snapshot", limit, async t => {
  const host = open(t);
  const calls = [];
  await reload(host, api => {
    api.on("agent_end", () => { calls.push("A"); stopB(); throw new Error("observer failed"); });
    var stopB = api.on("agent_end", () => { calls.push("B"); });
    api.on("agent_end", () => { calls.push("C"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B", "C"]);
  assert.match(String(host.lastPluginError), /observer failed/);
  await host.prompt("two");
  assert.deepEqual(calls, ["A", "B", "C", "A", "C"]);
});

test("a tool_result exception still delivers later handlers from the same snapshot", limit, async t => {
  const host = open(t, { tool: true });
  const calls = [];
  await reload(host, api => {
    api.registerTool(echo((_id, args) => ({ content: [text(args.text)] })));
    api.on("tool_result", () => { calls.push("A"); stopB(); throw new Error("result failed"); });
    var stopB = api.on("tool_result", () => { calls.push("B"); });
    api.on("tool_result", () => { calls.push("C"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B", "C"]);
  assert.match(String(host.lastPluginError), /result failed/);
});

test("an async observer can cancel a later peer without dropping the current round", limit, async t => {
  const host = open(t);
  const calls = [];
  await reload(host, api => {
    api.on("agent_end", async () => {
      calls.push("A");
      stopB();
      await Promise.resolve();
    });
    var stopB = api.on("agent_end", () => { calls.push("B"); });
    api.on("agent_end", () => { calls.push("C"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["A", "B", "C"]);
});

test("overlapping tool_result rounds keep independent snapshots", limit, async t => {
  const host = open(t, { calls: [name, name] });
  const calls = [];
  const released = Promise.withResolvers();
  await reload(host, api => {
    api.registerTool(echo(async (callId, args) => {
      if (callId === "call1") await released.promise;
      return { content: [text(args.text)] };
    }));
    api.on("tool_result", event => {
      calls.push("A:" + event.content[0].text);
      if (event.content[0].text === "b") {
        stopB();
        released.resolve();
      }
    });
    var stopB = api.on("tool_result", event => { calls.push("B:" + event.content[0].text); });
  });
  await host.prompt("go");
  assert.equal(calls.includes("A:b"), true);
  assert.equal(calls.includes("B:b"), true);
  assert.equal(calls.includes("A:a"), true);
  assert.equal(calls.includes("B:a"), false);
  calls.length = 0;
  await host.prompt("again");
  assert.deepEqual(calls.filter(item => item.startsWith("B:")), []);
});

test("dispose and hot reload drop cancelled handlers from later generations", limit, async t => {
  const host = open(t);
  const calls = [];
  const first = await reload(host, api => {
    api.on("agent_end", () => { calls.push("v1A"); stopB(); });
    var stopB = api.on("agent_end", () => { calls.push("v1B"); });
  });
  await host.prompt("one");
  assert.deepEqual(calls, ["v1A", "v1B"]);
  await reload(host, api => {
    api.on("agent_end", () => { calls.push("v2"); });
  }, "2");
  await host.prompt("two");
  assert.deepEqual(calls, ["v1A", "v1B", "v2"]);
  assert.equal(await first.dispose(), false);
  const current = await reload(host, api => {
    api.on("agent_end", () => { calls.push("v3"); });
  }, "3");
  assert.equal(await current.dispose(), true);
  await host.prompt("three");
  assert.deepEqual(calls, ["v1A", "v1B", "v2"]);
});

test("stop still releases a hung observer after snapshot dispatch", limit, async t => {
  const host = open(t);
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  await reload(host, api => {
    api.on("agent_start", async () => { entered.resolve(); await release.promise; });
  });
  const pending = host.prompt("hang");
  await entered.promise;
  try {
    assert.equal(await host.stop(host.attemptId), true);
    const run = await pending;
    assert.equal(run.aborted, true);
    host.close();
  } finally {
    release.resolve();
  }
});

test("late api.on after activation stays rejected", limit, async t => {
  const host = open(t);
  let late;
  await reload(host, api => {
    api.on("agent_end", () => {
      try { api.on("agent_end", () => {}); late = "accepted"; }
      catch (error) { late = String(error.message ?? error); }
    });
  });
  await host.prompt("one");
  assert.match(late, /activation has finished/);
});
