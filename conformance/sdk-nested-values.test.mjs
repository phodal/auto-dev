import assert from "node:assert/strict";
import { test } from "node:test";
import { loader, open, streamOf, text, tool } from "./session-tool-fixture.mjs";

function persistable(value) {
  const encoded = JSON.stringify(value);
  assert.equal(typeof encoded, "string");
  return JSON.parse(encoded);
}

async function runProbe(t, nestedArgs, child, handlers) {
  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    const nested = await ctx.executeTool("child", nestedArgs);
    nestedArgs.mutated = true;
    return {
      content: [text((nested.isError ? "error:" : "ok:") + (nested.result?.content?.[0]?.text ?? ""))],
      details: { nestedError: nested.isError === true },
    };
  });
  const session = await open(t, {
    resourceLoader: loader([probe, child], handlers),
    streamFn: streamOf("probe"),
  });
  session.setActiveToolsByName(["probe", "child"]);
  try {
    await session.prompt("go");
  } catch (error) {
    assert.fail(error?.message ?? String(error));
  }
  return session.messages.find(message => message.role === "toolResult");
}

test("nested executeTool keeps undefined extra fields until the child runs", async t => {
  const seen = [];
  const hooked = [];
  const child = tool("child", async (_id, args) => {
    seen.push({
      extraPresent: Object.prototype.hasOwnProperty.call(args, "extra"),
      extra: args.extra,
      n: args.n,
    });
    return { content: [text("ran")], details: {} };
  });
  const handlers = new Map([["tool_call", [event => {
    if (event.parentToolCallId) hooked.push({
      extraPresent: Object.prototype.hasOwnProperty.call(event.input, "extra"),
      extra: event.input.extra,
    });
  }]]]);
  const args = { n: 1, extra: undefined };
  const result = await runProbe(t, args, child, handlers);
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.equal(result.content[0].text, "ok:ran");
  assert.deepEqual(seen, [{ extraPresent: true, extra: undefined, n: 1 }]);
  assert.deepEqual(hooked, [{ extraPresent: true, extra: undefined }]);
  const recorded = persistable(result.nestedCalls);
  assert.equal(recorded.complete, true);
  assert.deepEqual(recorded.calls[0].arguments, { n: 1 });
  assert.equal("mutated" in recorded.calls[0].arguments, false);
  assert.equal(args.extra, undefined);
});

test("nested executeTool keeps NaN until validation and records JSON null", async t => {
  const seen = [];
  const child = tool("child", async (_id, args) => {
    seen.push(args.n);
    return { content: [text("ran")], details: {} };
  }, { type: "object", required: ["n"], properties: { n: { type: "integer" } } });
  const result = await runProbe(t, { n: NaN }, child);
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.match(result.content[0].text, /^error:/);
  assert.deepEqual(seen, []);
  const recorded = persistable(result.nestedCalls);
  assert.equal(recorded.calls[0].arguments.n, null);
  assert.equal(recorded.calls[0].status, "error");
});

test("nested executeTool keeps bigint until the child and records JSON", async t => {
  const seen = [];
  const child = tool("child", async (_id, args) => {
    seen.push({ type: typeof args.n, value: args.n });
    return { content: [text(String(args.n))], details: {} };
  });
  const result = await runProbe(t, { n: 1n }, child);
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.equal(result.content[0].text, "ok:1");
  assert.equal(seen.length, 1);
  assert.equal(seen[0].type, "bigint");
  assert.equal(seen[0].value, 1n);
  const recorded = persistable(result.nestedCalls);
  assert.equal(recorded.calls[0].arguments.n, 1);
  assert.equal(recorded.calls[0].status, "ok");
});
