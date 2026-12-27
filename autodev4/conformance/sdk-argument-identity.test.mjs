import assert from "node:assert/strict";
import { test } from "node:test";
import { Agent, runAgentLoop, runToolCall } from "../agent/js/index.mjs";

const text = value => ({ type: "text", text: value });
const result = value => ({ content: [text(value)], details: {} });
const model = { id: "fixture", api: "local", provider: "test" };
const call = (id, args = { n: 1 }) => ({ type: "toolCall", id, name: "echo", arguments: args });
const assistant = (...blocks) => ({
  role: "assistant", content: blocks.length ? blocks : [text("done")],
  stopReason: blocks.length ? "toolUse" : "stop", timestamp: 1,
  api: model.api, provider: model.provider, model: model.id,
});

function stream(...messages) {
  return () => {
    const message = messages.shift();
    assert.ok(message, "unexpected model turn");
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function echo(execute) {
  return {
    name: "echo", label: "Echo", description: "Echo", execute,
    parameters: {
      type: "object", required: ["n"],
      properties: { n: { type: "number" }, nested: { type: "object", properties: { x: { type: "integer" } } } },
    },
  };
}

for (const before of [false, true]) {
  test(`validated args share mutations across execute and after (before hook: ${before})`, async () => {
    const raw = { n: "1", nested: { x: "2" } };
    const block = call("t", raw);
    let validated, executed, after;
    const outcome = await runToolCall(block, {
      context: { messages: [] }, assistantMessage: assistant(block),
      beforeToolCall: before ? async input => { validated = input.args; validated.n++; } : undefined,
      tools: [echo(async (_id, args) => {
        executed = args;
        args.n++;
        args.nested.x++;
        args.extra = true;
        return result("ran");
      })],
      afterToolCall: async input => { after = input.args; },
    });
    assert.equal(outcome.isError, false);
    if (before) assert.equal(validated, executed);
    assert.equal(executed, after);
    assert.notEqual(after, raw);
    assert.deepEqual(after, { n: before ? 3 : 2, nested: { x: 3 }, extra: true });
    assert.deepEqual(raw, { n: "1", nested: { x: "2" } });
  });
}

test("execute writes stay visible to afterToolCall for NaN and -0", async () => {
  const block = call("t", { n: "-0" });
  let executed, after;
  const outcome = await runToolCall(block, {
    context: { messages: [] }, assistantMessage: assistant(block),
    tools: [echo(async (_id, args) => {
      executed = args;
      args.flag = args.n;
      args.n = NaN;
      return result("ran");
    })],
    afterToolCall: async input => { after = input.args; },
  });
  assert.equal(outcome.isError, false);
  assert.equal(executed, after);
  assert.ok(Number.isNaN(after.n));
  assert.ok(Object.is(after.flag, -0));
  assert.equal(block.arguments.n, "-0");
});

test("overlapping calls keep distinct objects even for equal inputs", async () => {
  const blocks = [call("a"), call("b")];
  const executed = {}, after = {};
  const gate = Promise.withResolvers();
  await runAgentLoop([{ role: "user", content: "go", timestamp: 1 }], {
    messages: [],
    tools: [echo(async (id, args) => {
      executed[id] = args;
      args.owner = id;
      if (id === "a") await gate.promise;
      else gate.resolve();
      return result(id);
    })],
  }, {
    model, convertToLlm: messages => messages,
    async afterToolCall({ toolCall, args }) { after[toolCall.id] = args; },
    async finishTurn() { return { action: "end" }; },
  }, () => {}, undefined, stream(assistant(...blocks), assistant()));
  assert.notEqual(executed.a, executed.b);
  for (const block of blocks) {
    assert.equal(after[block.id], executed[block.id]);
    assert.equal(after[block.id].owner, block.id);
    assert.equal(block.arguments.owner, undefined);
  }
});

test("a later prompt on the same agent gets new argument objects", async () => {
  const executed = [], after = [];
  const agent = new Agent({
    initialState: { tools: [echo(async (id, args) => {
      args.tag = id;
      executed.push(args);
      return result(id);
    })], messages: [] },
    convertToLlm: messages => messages,
    streamFn: stream(assistant(call("c1")), assistant(), assistant(call("c2")), assistant()),
    async afterToolCall({ args }) { after.push(args); },
  });
  await agent.prompt("one");
  await agent.prompt("two");
  assert.notEqual(executed[0], executed[1]);
  assert.deepEqual(after.map(args => args.tag), ["c1", "c2"]);
  after.forEach((args, i) => assert.equal(args, executed[i]));
});
