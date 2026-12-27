import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

// Exercise both real loops with fresh objects. Discard only clock readings from the compared trace.
const record = value => JSON.parse(JSON.stringify(value, (key, field) =>
  key === "timestamp" || key === "durationMs" ? typeof field : field));
const user = text => ({ role: "user", content: text, timestamp: 1 });
const text = text => ({ type: "text", text });
const toolCall = (name, id, args) => ({ type: "toolCall", name, id, arguments: args });
const model = { id: "one", api: "local-test", provider: "p1", contextWindow: 8000 };
const model2 = { ...model, id: "two", provider: "p2" };

async function trace(core, plan = {}) {
  const trace = [];
  const observe = (...args) => trace.push(record(args));
  const controller = new AbortController();
  let closed = 0, requests = 0, steeringReads = 0, followUpReads = 0;
  const tools = plan.tool ? [{
    name: "sum", description: "sum", label: "Sum",
    parameters: { type: "object", properties: { n: { type: "integer" } }, required: ["n"] },
    execute: async (id, args, signal, update) => {
      observe("tool", id, args, signal?.aborted);
      update({ content: [text("working")], details: { id } });
      return { content: [text(String(args.n + 1))], details: args, terminate: plan.terminate ?? false };
    },
  }] : [];
  const context = { messages: [user("history")], tools };
  const config = {
    model, reasoning: "low", sessionId: "test", apiKey: "fallback",
    async transformContext(messages, signal) {
      observe("transform", messages, signal?.aborted);
      return messages;
    },
    async convertToLlm(messages) {
      observe("convert", messages);
      return messages.filter(m => m.role !== "note");
    },
    async getApiKey(provider) {
      observe("credentials", provider);
      return provider === "p1" ? undefined : "other";
    },
    getSteeringMessages: async () => {
      observe("steering", ++steeringReads);
      return plan.steer === steeringReads ? [user("steer")] : [];
    },
    getFollowUpMessages: async () => {
      observe("follow-up", ++followUpReads);
      return plan.follow && followUpReads === 1 ? [user("follow-up")] : [];
    },
    prepareNextTurn: async turn => {
      observe("prepare-next", turn.newMessages, turn.toolResults);
      return { model: model2, thinkingLevel: "off", messages: [user("prepared")] };
    },
    prepareRequest: async (turn, signal) => {
      observe("prepare-request", turn.context.messages, turn.model.id, turn.thinkingLevel, signal?.aborted);
      if (plan.change && !requests) return { model: model2, thinkingLevel: "high" };
    },
    finishTurn: async (turn, signal) => {
      observe("finish", turn.context.messages, turn.newMessages, turn.toolResults, signal?.aborted);
      if (requests === 1 && plan.action) return { action: plan.action };
    },
    beforeToolCall: async event => {
      observe("before", event.toolCall, event.args);
      if (plan.block) return { block: true, reason: "blocked" };
    },
    afterToolCall: async event => {
      observe("after", event.toolCall, event.result, event.isError);
    },
  };
  const provider = (selected, input, options) => {
    requests++;
    if (requests > 6) throw new Error("Non-terminating loop");
    observe("request", selected.id, input.messages, options.apiKey, options.reasoning,
      options.sessionId, options.signal?.aborted, options.identity);
    const withCall = requests === 1 && plan.tool;
    const content = withCall ? [toolCall("sum", "c1", { n: 41 })] : [text("answer")];
    if (withCall && plan.batch) content.push(toolCall("sum", "c2", { n: 22 }));
    const stopReason = plan.stop ?? (withCall ? "toolUse" : "stop");
    const message = { role: "assistant", model: selected.id, api: selected.api, provider: selected.provider,
      timestamp: 2, stopReason, content };
    return {
      async *[Symbol.asyncIterator]() {
        try {
          if (!plan.noStart) yield { type: "start", partial: { ...message, content: [] } };
          if (!withCall) yield { type: "text_delta", contentIndex: 0, delta: "answer", partial: message };
          if (!plan.eof) yield stopReason === "aborted" || stopReason === "error"
            ? { type: "error", reason: stopReason, error: message } : { type: "done", reason: stopReason, message };
        } finally {
          closed++;
          observe("closed");
          if (plan.badClose) throw new Error("close failed");
        }
      },
      result: async () => message,
    };
  };
  const emit = async event => {
    await Promise.resolve();
    observe("event", event);
    if (plan.checkHistory) observe("history", context.messages);
    if (plan.reject && event.type === "message_update") throw new Error("observer failed");
    if (plan.rejectEnd && event.type === "message_end" && event.message.role === "assistant") {
      throw new Error("end observer failed");
    }
  };
  const prompt = [user("start"), { role: "note", content: "host only" }];
  let result, error;
  try {
    result = plan.resume
      ? await core.runAgentLoopContinue(context, config, emit, controller.signal, provider)
      : await core.runAgentLoop(prompt, context, config, emit, controller.signal, provider);
  } catch (failure) {
    error = failure.message;
  }
  return record({ trace, error, result, closed, context: context.messages });
}

for (const [name, plan] of Object.entries({
  text: {}, noStart: { noStart: true }, noTerminalFrame: { eof: true }, error: { stop: "error" },
  cancelled: { stop: "aborted" }, rejectedObserver: { reject: true }, continuation: { resume: true },
  switchModel: { change: true }, steerBeforeRequest: { steer: 1 }, steeringThenFollowUp: { steer: 2, follow: true },
  preparedSteer: { steer: 3, action: "continue" }, followUpWins: { follow: true, action: "continue" },
  endWithPending: { follow: true, action: "end" }, tool: { tool: true },
  truncated: { tool: true, stop: "length" }, blocked: { tool: true, block: true },
  terminated: { tool: true, terminate: true }, terminateAndFollowUp: { tool: true, terminate: true, follow: true },
  closeFailed: { badClose: true }, endAndCloseFailed: { badClose: true, rejectEnd: true },
  updateAndCloseFailed: { badClose: true, reject: true },
  continuedToolBatch: { resume: true, tool: true, batch: true, checkHistory: true },
  continuedSteering: { resume: true, steer: 1, checkHistory: true },
})) {
  it("matches Pi trace for " + name, async () => {
    const expected = await trace(pi, plan);
    expect(expected.error).toBe(plan.reject ? "observer failed" : plan.rejectEnd ? "end observer failed"
      : plan.badClose ? "close failed" : undefined);
    expect(await trace(kotlin, plan)).toEqual(expected);
  });
}
