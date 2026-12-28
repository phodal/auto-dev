import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const text = text => ({ type: "text", text });
const output = (id, value) => ({ content: [text(id + "=" + value)], details: { id, value } });

// Snapshot at delivery time. Generated clocks vary, but their presence and type matter.
const snapshot = value => JSON.parse(JSON.stringify(value, function (key, field) {
  if (key === "timestamp" && (this.role === "system" || this.role === "toolResult")) return typeof field;
  return key === "durationMs" ? typeof field : field;
}));

async function run(core, { batch, abort, toolExecution }) {
  const controller = new AbortController();
  const trace = [];
  const record = (...entry) => trace.push(snapshot(entry));
  const calls = Object.entries(batch).map(([id, step], i) => ({
    type: "toolCall", name: step.tool ?? "work", id, arguments: { id, n: i + 1 },
  }));
  const ended = new Map(calls.map(call => [call.id, Promise.withResolvers()]));

  function tool(name, executionMode) {
    return {
      name, label: name, description: name, executionMode,
      parameters: {
        type: "object", properties: { id: { type: "string" }, n: { type: "integer" } }, required: ["id", "n"],
      },
      prepareArguments(raw) {
        record("prepare", name, raw);
        if (batch[raw.id].failPrepare) throw new Error("Cannot prepare " + raw.id);
        return { ...raw, n: raw.n * 2 };
      },
      async execute(id, args, signal, update) {
        record("execute", name, id, args, signal.aborted);
        const step = batch[id];
        update(output(id, 0));
        if (step.waitFor) await ended.get(step.waitFor).promise;
        update(output(id, args.n));
        if (step.abortDuringExecute) controller.abort();
        if (step.failExecute) throw new Error("Execution failed for " + id);
        const result = { ...output(id, args.n ** 2), structuredContent: { square: args.n ** 2 }, ...step.result };
        record("return", id, result);
        return result;
      },
    };
  }

  const config = {
    model: { id: "batch", api: "local", provider: "test" }, toolExecution,
    convertToLlm: messages => messages,
    missingToolError(call) {
      record("missing", call);
      return "Unavailable: " + call.name;
    },
    async beforeToolCall({ toolCall, args, context }, signal) {
      record("before", toolCall, args, context.messages, signal.aborted);
      const step = batch[toolCall.id];
      if (step.abortBefore) controller.abort();
      return step.before;
    },
    async afterToolCall({ toolCall, args, result, isError, context }, signal) {
      record("after", toolCall, args, result, isError, context.messages, signal.aborted);
      return batch[toolCall.id].after;
    },
    async finishTurn({ message, toolResults, context, newMessages }, signal) {
      record("finish", message, toolResults, context.messages, newMessages, signal.aborted);
    },
  };
  let requests = 0;
  function provider(model, input, options) {
    record("request", input.messages, options.signal.aborted);
    if (++requests > 2) throw new Error("Unexpected request after final answer");
    // Return buffered responses even on abort so we can observe where the loop checks the signal.
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: requests,
      content: requests === 1 ? calls : [text("done")], stopReason: requests === 1 ? "toolUse" : "stop",
    };
    return {
      async *[Symbol.asyncIterator]() {
        yield { type: "done", reason: message.stopReason, message };
      },
      result: async () => message,
    };
  }
  async function emit(event) {
    record("event", event);
    if (abort === "before-batch" && event.type === "message_end" && event.message.stopReason === "toolUse") {
      controller.abort();
    }
    if (event.type === "tool_execution_end") ended.get(event.toolCallId).resolve();
    if (event.type === "tool_execution_update") {
      // Hold delivery independently of execute(). Its after hook must wait for all accepted updates.
      const peer = batch[event.toolCallId].holdUpdatesUntil;
      if (peer) {
        await ended.get(peer).promise;
        record("delivered", event.toolCallId, event.partialResult);
      }
    }
  }

  if (abort === "before-loop") controller.abort();
  const context = { messages: [], tools: [tool("work", "parallel"), tool("exclusive", "sequential")] };
  const prompt = [{ role: "user", content: "run batch", timestamp: 1 }];
  const messages = await core.runAgentLoop(prompt, context, config, emit, controller.signal, provider);
  record("messages", messages);
  return trace;
}

function compare(name, plan) {
  it("matches Pi batch order for " + name, async () => {
    const expected = await run(pi, structuredClone(plan));
    const actual = await run(kotlin, structuredClone(plan));
    expect(actual).toEqual(expected);
  });
}

compare("parallel completion in reverse order with interleaved updates", {
  batch: { first: { waitFor: "second" }, second: { waitFor: "third" }, third: {} },
});
compare("pending updates that outlive execution while a peer finishes", {
  batch: { slowSink: { holdUpdatesUntil: "peer" }, peer: {} },
});
compare("one exclusive tool in the middle of a parallel request", {
  toolExecution: "parallel", batch: { first: {}, middle: { tool: "exclusive" }, last: {} },
});
compare("parallel failures surrounded by successful calls", {
  batch: {
    first: { waitFor: "broken" }, absent: { tool: "missing" }, invalid: { failPrepare: true },
    broken: { failExecute: true, waitFor: "last" }, last: {},
  },
});
compare("sequential failures surrounded by successful calls", {
  toolExecution: "sequential",
  batch: { first: {}, broken: { failExecute: true }, absent: { tool: "missing" }, invalid: { failPrepare: true }, last: {} },
});
for (const terminate of [true, false]) {
  compare("a terminating block and a peer overridden to terminate=" + terminate, {
    batch: {
      denied: { before: { block: true, reason: "Denied", terminate: true } },
      peer: {
        result: { isError: true, terminate: !terminate },
        after: { content: [text("recovered")], details: { recovered: true }, isError: false, terminate },
      },
    },
  });
}
for (const abort of ["before-loop", "before-batch"]) {
  compare("cancellation " + abort, { abort, batch: { first: {}, absent: { tool: "missing" }, last: {} } });
}
compare("cancellation during approval after a peer was prepared", {
  batch: { ready: {}, pending: { abortBefore: true }, last: {} },
});
compare("cancellation as the first parallel execution starts with prepared peers", {
  batch: { first: { abortDuringExecute: true }, middle: {}, last: {} },
});
compare("cancellation during the first sequential execution", {
  batch: { first: { abortDuringExecute: true, failExecute: true }, middle: { tool: "exclusive" }, last: {} },
});
