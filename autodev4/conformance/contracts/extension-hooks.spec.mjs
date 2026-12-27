import { runAgentLoop } from "autodev-agent-oracle";
import { createEventBus } from "../../../build/pi-reference/packages/coding-agent/src/core/event-bus.ts";
import {
  createExtensionRuntime, loadExtensionFromFactory,
} from "../../../build/pi-reference/packages/coding-agent/src/core/extensions/loader.ts";
import { ExtensionRunner } from "../../../build/pi-reference/packages/coding-agent/src/core/extensions/runner.ts";
import { ExtensionHost } from "../../host/js/index.mjs";

const cwd = "/test";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const grant = { id: "example", tools: { echo: "read" }, interceptTools: ["echo"], observeEvents: true };
const text = text => ({ type: "text", text });
const usage = input => ({
  input, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: input,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
});

function echo(record, name = "echo") {
  return {
    name, label: name, description: "Echo text", effect: "read",
    parameters: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
    async execute(id, args) {
      record("execute", id, args);
      return {
        content: [text(args.text)], details: { original: args.text },
        structuredContent: { value: args.text }, usage: usage(args.text.length),
      };
    },
  };
}

function stream(record, name = "echo") {
  return (_, context) => {
    const last = context.messages.at(-1);
    const done = last.role === "toolResult";
    if (!done && last.role !== "user") throw new Error("Unexpected request after " + last.role);
    record("request", last.role);
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: done ? "stop" : "toolUse",
      content: done ? [text("finished")] : [{
        type: "toolCall", id: "call", name, arguments: { text: last.content[0].text },
      }],
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

// Snapshot at delivery time. Later handlers may mutate the same input or result.
function probe(install) {
  const trace = [];
  const record = (...entry) => { trace.push(structuredClone(entry)); };
  const factory = api => {
    api.registerTool(echo(record));
    install(api, record);
  };
  const observe = event => {
    if (event.type === "tool_execution_end") {
      const { durationMs, ...end } = event;
      record("end", end, typeof durationMs);
    }
  };
  function finish(messages) {
    const results = messages.filter(m => m.role === "toolResult")
      .map(({ timestamp, durationMs, ...message }) => message);
    expect(results).toHaveLength(1);
    return { trace: trace.splice(0), result: results[0] };
  }
  return { record, factory, observe, finish };
}

// Pi owns validation, short-circuiting, execution and merging. Only bind the two runner events.
async function reference(p, signal) {
  const runtime = createExtensionRuntime();
  const extension = await loadExtensionFromFactory(p.factory, cwd, createEventBus(), runtime);
  const runner = new ExtensionRunner([extension], runtime, cwd);
  const errors = [];
  runner.onError(({ event, error }) => errors.push([event, error]));
  const tools = runner.getAllRegisteredTools().map(tool => tool.definition);
  const call = ({ toolCall, args }) => ({ toolName: toolCall.name, toolCallId: toolCall.id, input: args });
  const messages = await runAgentLoop([{ role: "user", content: [text("hello")], timestamp: 1 }], {
    messages: [], tools,
  }, {
    model, convertToLlm: messages => messages,
    beforeToolCall: input => runner.emitToolCall({ type: "tool_call", ...call(input) }),
    afterToolCall: input => runner.emitToolResult({
      type: "tool_result", ...call(input), ...input.result, isError: input.isError,
    }),
    finishTurn: () => signal?.aborted ? { action: "end" } : undefined,
  }, p.observe, signal, stream(p.record));
  return { expected: p.finish(messages), errors };
}

async function withHost(p, run, policy = grant, name = "echo") {
  const authorized = [];
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd, model, streamFn: stream(p.record, name),
    pluginGrants: [policy],
    authorize(request) { authorized.push(request.arguments); return true; },
  });
  host.subscribe(p.observe);
  try {
    await host.reload([{ id: grant.id, version: "1", factory: p.factory }]);
    await run(host, authorized);
  } finally {
    host.close();
  }
}

async function compare(p, check) {
  const { expected, errors } = await reference(p);
  await withHost(p, async (host, authorized) => {
    const run = await host.prompt("hello");
    expect(run.aborted).toBe(false);
    const actual = p.finish(run.messages);
    expect(actual).toEqual(expected);
    check(actual, authorized, host.lastPluginError, errors);
  });
}

for (const replace of [false, true]) {
  it("chains input and partial result patches, replace structured content=" + replace, async () => {
    const p = probe((api, record) => {
      api.on("tool_call", async (event, ctx) => {
        record("first", event, ctx.cwd);
        await Promise.resolve();
        event.input.text = event.input.text.toUpperCase();
      });
      api.on("tool_call", event => {
        record("second", event);
        event.input.text += "!";
        return { block: false };
      });
      api.on("tool_result", async (event, ctx) => {
        record("original", event, ctx.cwd);
        await Promise.resolve();
        return {
          content: [...event.content, text("extra")], details: { patched: true }, usage: usage(9),
          ...(replace ? { structuredContent: { value: "new" } } : {}),
        };
      });
      api.on("tool_result", event => {
        record("patched", event);
        return { isError: true, terminate: true, toolCallId: "ignored" };
      });
    });
    await compare(p, ({ trace, result }, authorized, error) => {
      expect(error).toBeNull();
      expect(authorized).toEqual([{ text: "HELLO!" }]);
      expect(trace.map(entry => entry[0])).toEqual([
        "request", "first", "second", "execute", "original", "patched", "end", "request",
      ]);
      const end = trace.find(([kind]) => kind === "end")[1];
      if (replace) expect(end.result.structuredContent).toEqual({ value: "new" });
      else expect(end.result).not.toHaveProperty("structuredContent");
      expect(result).toMatchObject({
        content: [text("HELLO!"), text("extra")], details: { patched: true }, usage: usage(9), isError: true,
      });
    });
  });
}

for (const terminate of [false, true]) {
  it("stops at the first blocking handler, terminate=" + terminate, async () => {
    const p = probe((api, record) => {
      api.on("tool_call", () => ({ block: false }));
      api.on("tool_call", async event => ({ block: true, reason: "blocked " + event.input.text, terminate }));
      api.on("tool_call", () => record("late call"));
      api.on("tool_result", () => record("late result"));
    });
    await compare(p, ({ trace, result }, authorized) => {
      expect(authorized).toEqual([]);
      expect(trace.map(entry => entry[0])).toEqual(terminate ? ["request", "end"] : ["request", "end", "request"]);
      expect(result).toMatchObject({ isError: true, content: [text("blocked hello")] });
    });
  });
}

it("fails closed and reports a rejected tool_call", async () => {
  const p = probe((api, record) => {
    api.on("tool_call", async () => { throw new Error("preflight failed"); });
    api.on("tool_call", () => record("late call"));
    api.on("tool_result", () => record("late result"));
  });
  await compare(p, ({ trace, result }, authorized, error) => {
    expect(authorized).toEqual([]);
    expect(trace.map(entry => entry[0])).toEqual(["request", "end", "request"]);
    expect(result).toMatchObject({ isError: true, content: [text("preflight failed")] });
    expect(error).toContain("preflight failed");
  });
});

it("reports a rejected tool_result and lets later handlers extend the prior patch", async () => {
  const p = probe((api, record) => {
    api.on("tool_result", () => ({ details: { audited: true }, isError: true }));
    api.on("tool_result", async () => { throw new Error("presentation failed"); });
    api.on("tool_result", async event => {
      record("recovery", event);
      return { isError: false, content: [...event.content, text("recovered")] };
    });
  });
  await compare(p, ({ result }, authorized, error, errors) => {
    expect(errors).toEqual([["tool_result", "presentation failed"]]);
    expect(error).toContain(errors[0][1]);
    expect(authorized).toEqual([{ text: "hello" }]);
    expect(result).toMatchObject({
      details: { audited: true }, isError: false, content: [text("hello"), text("recovered")],
    });
  });
});

it("settles cancellation during async preflight and rejects a stale stop in the next attempt", async () => {
  let entered, release;
  const p = probe((api, record) => {
    api.on("tool_call", async event => {
      record("waiting", event.input);
      entered.resolve();
      await release.promise;
      event.input.text += "!";
    });
    api.on("tool_result", event => { record("result", event.input); });
  });
  async function suspend(start, stop) {
    entered = Promise.withResolvers();
    release = Promise.withResolvers();
    const pending = start();
    try {
      await Promise.race([entered.promise, pending.then(() => { throw new Error("Missing preflight"); })]);
      await stop();
    } finally {
      release.resolve();
    }
    return pending;
  }

  const controller = new AbortController();
  const { expected } = await suspend(() => reference(p, controller.signal), () => controller.abort());
  expect(expected.result).toMatchObject({ isError: true, content: [text("Operation aborted")] });
  expect(expected.trace.map(entry => entry[0])).toEqual(["request", "waiting", "end"]);
  await withHost(p, async (host, authorized) => {
    const aborted = await suspend(() => host.prompt("hello"), async () => {
      expect(await host.stop(host.attemptId)).toBe(true);
    });
    expect(aborted.aborted).toBe(true);
    expect(p.finish(aborted.messages)).toEqual(expected);
    expect(authorized).toEqual([]);
    const next = await suspend(() => host.prompt("again"), async () => {
      expect(host.attemptId).not.toBe(aborted.attemptId);
      expect(await host.stop(aborted.attemptId)).toBe(false);
    });
    expect(next.aborted).toBe(false);
    expect(p.finish(next.messages).result).toMatchObject({ isError: false, content: [text("again!")] });
    expect(authorized).toEqual([{ text: "again!" }]);
  });
});

// Grants and post-hook schema checks are host policy, outside Pi's runner contract.
it("revalidates mutated input before authorization and execution", async () => {
  const p = probe((api, record) => {
    api.on("tool_call", event => { delete event.input.text; });
    api.on("tool_result", () => { record("unexpected result"); });
  });
  await withHost(p, async (host, authorized) => {
    const { trace, result } = p.finish((await host.prompt("hello")).messages);
    expect(authorized).toEqual([]);
    expect(trace.map(entry => entry[0])).toEqual(["request", "end", "request"]);
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toMatch(/Validation failed for tool "echo"[\s\S]*text/);
  });
});

it("does not intercept a registered tool outside the interception grant", async () => {
  const p = probe((api, record) => {
    api.registerTool(echo(record, "other"));
    api.on("tool_call", event => { record("call", event); return { block: true }; });
    api.on("tool_result", event => { record("result", event); return { isError: true }; });
  });
  await withHost(p, async (host, authorized) => {
    const { trace, result } = p.finish((await host.prompt("hello")).messages);
    expect(trace.map(entry => entry[0])).toEqual(["request", "execute", "end", "request"]);
    expect(authorized).toEqual([{ text: "hello" }]);
    expect(result).toMatchObject({ toolName: "other", isError: false, content: [text("hello")] });
  }, { ...grant, tools: { ...grant.tools, other: "read" } }, "other");
});

for (const event of ["tool_call", "tool_result"]) {
  it("does not grant " + event + " interception to an observer", async () => {
    const p = probe(api => api.on(event, () => {}));
    await expect(withHost(p, () => {}, { ...grant, interceptTools: [] })).rejects.toThrow(/interception not granted/);
  });
}
