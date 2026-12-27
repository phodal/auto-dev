import assert from "node:assert/strict";
import { test } from "node:test";
import { JsNestedToolCallRunner } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { loader, open, streamOf, text, tool } from "./session-tool-fixture.mjs";

async function within(promise, ms, label) {
  let timer;
  try {
    return await Promise.race([
      promise,
      new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error(label + " exceeded " + ms + "ms")), ms);
      }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

test("aborting a queued sequential nested sibling stops waiting before the holder releases", { timeout: 8_000 }, async t => {
  const ran = [];
  let nestedStarts = 0;
  const queued = Promise.withResolvers();
  const holderEntered = Promise.withResolvers();
  const holderRelease = Promise.withResolvers();
  const holderAbort = new AbortController();
  const waiterAbort = new AbortController();
  let holderFinished = false;
  let failure;

  const leaf = {
    ...tool("leaf", async (_id, args, signal) => {
      ran.push(args.role);
      if (args.role === "holder") {
        holderEntered.resolve();
        await holderRelease.promise;
        holderFinished = true;
        if (signal?.aborted) return { content: [text("aborted")], details: {} };
      }
      return { content: [text(args.role)], details: {} };
    }),
    executionMode: "sequential",
  };

  const probe = tool("probe", async (_id, _args, _signal, _update, ctx) => {
    const holder = ctx.executeTool("leaf", { role: "holder" }, { signal: holderAbort.signal });
    try {
      await within(holderEntered.promise, 2_000, "holder start");
      const waiter = ctx.executeTool("leaf", { role: "waiter" }, { signal: waiterAbort.signal });
      await within(queued.promise, 2_000, "queued waiter start");
      assert.deepEqual(ran, ["holder"]);
      assert.equal(holderFinished, false);

      waiterAbort.abort();
      const cancelled = await within(waiter, 2_000, "queued nested abort");
      assert.equal(holderFinished, false, "holder released before queued abort settled");
      assert.equal(cancelled.isError, true);
      assert.match(cancelled.result.content[0].text, /abort/i);
      assert.deepEqual(ran, ["holder"]);
      assert.equal(holderAbort.signal.aborted, false);

      holderRelease.resolve();
      const held = await within(holder, 2_000, "holder completion");
      assert.equal(held.isError, false, held.result?.content?.[0]?.text);
      assert.equal(held.result.content[0].text, "holder");
      assert.equal(holderFinished, true);

      const next = await within(ctx.executeTool("leaf", { role: "next" }), 2_000, "next sequential call");
      assert.equal(next.isError, false, next.result?.content?.[0]?.text);
      assert.equal(next.result.content[0].text, "next");
      return {
        content: [text(cancelled.result.content[0].text + "|" + held.result.content[0].text + "|" + next.result.content[0].text)],
        details: {},
      };
    } catch (error) {
      failure = error;
      throw error;
    } finally {
      waiterAbort.abort();
      holderRelease.resolve();
    }
  });

  const session = await open(t, {
    resourceLoader: loader([probe, leaf]),
    streamFn: streamOf("probe"),
  });
  session.subscribe(event => {
    if (event.type === "tool_execution_start" && event.toolName === "leaf" && event.parentToolCallId) {
      if (++nestedStarts === 2) queued.resolve();
    }
  });
  session.setActiveToolsByName(["probe", "leaf"]);
  await session.prompt("go");
  if (failure) throw failure;
  const result = session.messages.find(message => message.role === "toolResult");
  assert.equal(result.isError, false, result.content?.[0]?.text);
  assert.deepEqual(ran, ["holder", "next"]);
  assert.match(result.content[0].text, /abort/i);
});

test("the standalone bridge returns and emits aborted outcomes without invoking the host", async () => {
  const events = [];
  const ran = [];
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const runner = new JsNestedToolCallRunner({
    isSequential: () => true,
    emit: event => { events.push(event); },
    async runToolCall(toolCall) {
      ran.push(toolCall.id);
      entered.resolve();
      await release.promise;
      return { toolCall, result: { content: [text("ok")] }, isError: false };
    },
  });
  const holder = runner.execute("root", "leaf", {});
  try {
    await within(entered.promise, 2_000, "standalone holder");
    const queued = new AbortController();
    const waiter = runner.execute("root", "leaf", {}, { signal: queued.signal });
    await Promise.resolve();
    queued.abort();
    const early = runner.execute("root", "leaf", {}, { signal: AbortSignal.abort() });
    const results = await within(Promise.all([waiter, early]), 2_000, "standalone abort");
    for (const outcome of results) {
      assert.equal(outcome.isError, true);
      assert.equal(outcome.result.content[0].text, "Operation aborted");
      assert.equal(outcome.toolCall.name, "leaf");
    }
    const ends = events.filter(e => e.type === "tool_execution_end");
    assert.deepEqual(ends.map(e => e.toolCallId).sort(), ["root/2", "root/3"]);
    assert.ok(ends.every(e => e.isError && e.result.content[0].text === "Operation aborted"));
    assert.deepEqual(ran, ["root/1"]);
  } finally {
    release.resolve();
    await holder;
  }
  assert.equal((await runner.execute("root", "leaf", {})).isError, false);
  assert.deepEqual(ran, ["root/1", "root/4"]);
});
