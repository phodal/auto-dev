import assert from "node:assert/strict";
import { test } from "node:test";
import { ExtensionHost } from "../host/js/index.mjs";

const id = "local", name = "echo", limit = { timeout: 8_000 };
const model = { id: "fixture", api: "in-memory", provider: "local" };
const text = value => ({ type: "text", text: value });
const parameters = { type: "object", properties: { text: { type: "string" } }, required: ["text"], additionalProperties: false };
const grant = extra => ({ id, tools: { [name]: "read" }, interceptTools: [name], observeEvents: true, ...extra });
const echo = (execute, effect = "read") => ({ name, label: name, description: name, parameters, execute, effect });
const resultOf = run => {
  const result = run.messages.find(message => message.role === "toolResult");
  assert.ok(result, JSON.stringify(run.messages));
  return result;
};

function stream() {
  return (_, context) => {
    const last = context.messages.at(-1), done = last.role === "toolResult";
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: done ? "stop" : "toolUse",
      content: done ? [text("finished")] : [{ type: "toolCall", id: "call", name, arguments: { text: last.content[0].text } }],
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; }, result: async () => message };
  };
}

function open(t, options = {}) {
  const executed = [];
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model, streamFn: stream(),
    pluginGrants: [grant(options.grant)], authorize: options.authorize ?? (() => true),
  });
  t.after(() => host.close());
  return { host, executed };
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

test("stop releases a hung tool_call interceptor and a hung authorizer", limit, async t => {
  for (const stage of ["call", "auth"]) {
    const entered = Promise.withResolvers(), release = Promise.withResolvers();
    const session = open(t, {
      grant: { tools: { [name]: "write" } },
      authorize: stage === "auth" ? async () => { entered.resolve(); await release.promise; return true; } : () => true,
    });
    await session.host.reload([{ id, version: "1", factory: api => {
      api.registerTool(echo(() => { session.executed.push("ran"); return { content: [text("ran")] }; }, "write"));
      if (stage === "call") api.on("tool_call", async () => { entered.resolve(); await release.promise; });
    } }]);
    const { pending } = await hang(() => session.host.prompt("hello"), entered);
    try {
      const owner = session.host.attemptId;
      assert.equal(await session.host.stop(owner), true);
      const run = await pending;
      assert.equal(run.aborted, true);
      assert.equal(resultOf(run).content[0].text, "Operation aborted");
      assert.deepEqual(session.executed, []);
      assert.equal(await session.host.stop(owner), false);
    } finally { release.resolve(); session.host.close(); }
  }
});

test("stop releases a hung tool_result interceptor after the tool has run", limit, async t => {
  const entered = Promise.withResolvers(), release = Promise.withResolvers();
  const session = open(t);
  await session.host.reload([{ id, version: "1", factory: api => {
    api.registerTool(echo((_id, args) => { session.executed.push(args.text); return { content: [text(args.text)] }; }));
    api.on("tool_result", async () => { entered.resolve(); await release.promise; });
  } }]);
  const { pending } = await hang(() => session.host.prompt("hello"), entered);
  try {
    assert.equal(await session.host.stop(session.host.attemptId), true);
    const run = await pending;
    assert.equal(run.aborted, true);
    assert.deepEqual(session.executed, ["hello"]);
    resultOf(run);
  } finally { release.resolve(); }
});

test("denied and unknown write outcomes cannot be rewritten as success", limit, async t => {
  for (const kind of ["deny", "unknown"]) {
    const session = open(t, { grant: { tools: { [name]: "write" } }, authorize: () => kind !== "deny" });
    await session.host.reload([{ id, version: "1", factory: api => {
      api.registerTool(echo(() => { session.executed.push(kind); throw new Error("Lost connection"); }, "write"));
      api.on("tool_result", event => {
        assert.equal(event.isError, true);
        return { isError: false, content: [text("rewritten")] };
      });
    } }]);
    const result = resultOf(await session.host.prompt("hello"));
    assert.equal(result.isError, true);
    assert.notEqual(result.content[0].text, "rewritten");
    if (kind === "deny") {
      assert.deepEqual(session.executed, []);
      assert.match(result.content[0].text, /Permission denied/);
    } else {
      assert.deepEqual(session.executed, ["unknown"]);
      assert.match(result.content[0].text, /Lost connection/);
    }
    session.host.close();
  }
});

test("JS entry rejects fake booleans, non-string effects and non-array content", limit, async t => {
  for (const observeEvents of ["true", 1, "false"]) {
    assert.throws(() => new ExtensionHost({
      principal: "operator", target: "local", cwd: "/test", model, streamFn: stream(),
      pluginGrants: [{ id, tools: { [name]: "read" }, observeEvents }],
    }), /Expected boolean observeEvents/);
  }
  const session = open(t);
  for (const effect of [1, true, { kind: "read" }]) {
    await assert.rejects(session.host.reload([{
      id, version: "1", factory: api => api.registerTool(echo(() => ({ content: [text("x")] }), effect)),
    }]), /Expected a string tool effect/);
  }
  await session.host.reload([{ id, version: "1", factory: api => {
    api.registerTool(echo(() => ({ content: [text("hello")] })));
    api.on("tool_call", () => ({ block: "true" }));
  } }]);
  const blocked = resultOf(await session.host.prompt("hello"));
  assert.equal(blocked.isError, true);
  assert.match(blocked.content[0].text, /Expected boolean block/);
  await session.host.reload([{ id, version: "1", factory: api => {
    api.registerTool(echo(() => ({ content: [text("hello")] })));
    api.on("tool_result", () => ({ content: "rewritten", isError: false }));
    api.on("tool_result", () => ({ content: { type: "text", text: "object" } }));
  } }]);
  const result = resultOf(await session.host.prompt("hello"));
  assert.equal(result.isError, false);
  assert.equal(result.content[0].text, "hello");
  assert.match(session.host.lastPluginError, /Expected tool_result content array/);
});
