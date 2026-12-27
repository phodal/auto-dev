import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const text = text => ({ type: "text", text });
const result = textValue => ({ content: [text(textValue)], details: {} });
const call = (args, id = "one") => ({ type: "toolCall", name: "work", id, arguments: args });
const model = { id: "fixture", api: "local", provider: "test" };
const assistant = (...content) => ({
  role: "assistant", model: model.id, api: model.api, provider: model.provider, content, stopReason: "toolUse", timestamp: 1,
});
const tool = execute => ({
  name: "work", label: "Work", description: "Work", execute,
  parameters: { type: "object", properties: { n: { type: "integer" } }, required: ["n"] },
});

async function invoke(core, block, definition, hooks = {}) {
  const outcome = await core.runToolCall(block, {
    context: { messages: [] }, assistantMessage: assistant(block), tools: [definition], ...hooks,
  });
  return {
    sameCall: outcome.toolCall === block, isError: outcome.isError, result: outcome.result,
    executed: typeof outcome.durationMs === "number",
  };
}

for (const recover of [false, true]) {
  it("propagates a synchronous update failure at the call site, recover=" + recover, async () => {
    async function run(core) {
      const trace = [], partial = result("partial");
      const work = tool(async (_id, _args, _signal, update) => {
        try {
          update(partial);
          trace.push("unexpected side effect");
        } catch (error) {
          trace.push(error.message);
          if (!recover) throw error;
        }
        return result("recovered");
      });
      const outcome = await invoke(core, call({ n: 1 }), work, {
        onUpdate(value) { trace.push(value === partial); throw new Error("observer failed"); },
        async afterToolCall({ isError }) { trace.push(isError); },
      });
      return { trace, outcome };
    }
    const expected = await run(pi);
    expect(expected.trace).toEqual([true, "observer failed", !recover]);
    expect(await run(kotlin)).toEqual(expected);
  });
}

for (const reject of [false, true]) {
  it("settles accepted asynchronous updates and ignores late callbacks, reject=" + reject, async () => {
    async function run(core) {
      const returned = Promise.withResolvers(), trace = [];
      let late;
      const work = tool(async (_id, _args, _signal, update) => {
        late = update;
        update(result("partial"));
        trace.push("execute");
        returned.resolve();
        throw new Error("tool failed");
      });
      try {
        await invoke(core, call({ n: 1 }), work, {
          async onUpdate(value) {
            trace.push(value.content[0].text);
            await returned.promise;
            trace.push("settled");
            if (reject) throw new Error("update failed");
          },
          async afterToolCall(input) { trace.push(input.result.content[0].text); },
        });
      } catch (error) {
        trace.push(error.message);
      }
      late(result("late"));
      return trace;
    }
    const expected = await run(pi);
    expect(expected).toEqual(["partial", "execute", "settled", reject ? "update failed" : "tool failed"]);
    expect(await run(kotlin)).toEqual(expected);
  });
}

for (const raw of ["42", null]) {
  it("runs prepareArguments before requiring an object for " + JSON.stringify(raw), async () => {
    const run = core => invoke(core, call(raw), {
      ...tool(async (_id, args) => result(typeof args.n + ":" + args.n)),
      prepareArguments(value) { return { n: value ?? "7" }; },
    });
    const expected = await run(pi);
    expect(expected.isError).toBe(false);
    expect(await run(kotlin)).toEqual(expected);
  });
}

it("preserves argument and result references through hooks without replacing the validated args", async () => {
  async function run(core) {
    const trace = [], block = call({ n: "1" }), context = { messages: [] };
    const output = { ...result("private"), structuredContent: { private: true }, details: { token: "private" } };
    let validated;
    const work = tool(async (_id, args) => {
      trace.push(args === validated, args.n);
      args.n++;
      return output;
    });
    work.prepareArguments = raw => {
      trace.push(raw === block.arguments);
      raw.n = "5";
      return raw;
    };
    const outcome = await invoke(core, block, work, {
      context,
      async beforeToolCall(input) {
        trace.push(input.toolCall === block, input.context === context, input.args !== block.arguments);
        validated = input.args;
        input.args.n++;
        input.args = { n: 99 };
      },
      async afterToolCall(input) {
        trace.push(input.args === validated, input.args.n, input.result === output, input.toolCall === block);
        input.result.content[0].text = "redacted";
        delete input.result.structuredContent;
        delete input.result.details.token;
      },
    });
    return { trace, outcome, raw: block.arguments, sameResult: outcome.result === output };
  }
  const expected = await run(pi);
  expect(expected.outcome.result).toEqual(result("redacted"));
  expect(expected.trace).toEqual([true, true, true, true, true, 6, true, 7, true, true]);
  expect(await run(kotlin)).toEqual(expected);
});

it("isolates overlapping calls, snapshots redactions into the transcript and then merges returned overrides", async () => {
  async function run(core) {
    const blocks = [call({ n: 1 }, "a"), call({ n: 1 }, "b")];
    const pending = new Map(), trace = [];
    const gate = Promise.withResolvers();
    const work = tool(async (id, args) => {
      args.owner = id;
      if (id === "a") await gate.promise;
      else gate.resolve();
      return { ...result("private"), structuredContent: { private: id }, details: { private: id } };
    });
    const provider = () => {
      const message = assistant(...blocks);
      return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "toolUse", message }; },
        result: async () => message };
    };
    const messages = await core.runAgentLoop([{ role: "user", content: "go", timestamp: 1 }], { messages: [], tools: [work] }, {
      model, convertToLlm: messages => messages,
      async beforeToolCall(input) {
        pending.set(input.toolCall.id, input);
      },
      async afterToolCall({ toolCall, args, result, context }) {
        const before = pending.get(toolCall.id);
        result.content[0].text = "public " + args.owner;
        delete result.details.private;
        trace.push([toolCall.id, args === before.args, context === before.context, toolCall === before.toolCall,
          blocks.includes(toolCall), args.owner]);
        if (args.owner === "b") return { content: [text("override")], terminate: true };
        delete result.structuredContent;
      },
      async finishTurn() { return { action: "end" }; },
    }, () => {}, undefined, provider);
    return { trace: trace.sort(), results: messages.filter(m => m.role === "toolResult")
      .map(m => [m.toolCallId, m.content, m.details]) };
  }
  const expected = await run(pi);
  expect(expected.results).toEqual([["a", [text("public a")], {}], ["b", [text("override")], {}]]);
  expect(await run(kotlin)).toEqual(expected);
});
