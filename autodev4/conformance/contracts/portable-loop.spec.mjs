import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import * as pi from "autodev-agent-oracle";

// This suite imports only Pi. Each Kotlin target executes the same cases directly in commonTest.
const source = readFileSync(new URL(
  "../../agent/src/commonTest/kotlin/cc/unitmesh/autodev/agent/PiPortableLoopTest.kt", import.meta.url,
), "utf8");
const cases = JSON.parse(source.match(/const val PORTABLE_CASES\s*=\s*"""([\s\S]*?)"""/)[1]);
const registered = [...source.matchAll(/@Test\s+fun\s+\w+\(\)\s*=\s*verify\("(\w+)"\)/g)];
assert.deepEqual(registered.map(match => match[1]).sort(), Object.keys(cases).sort());

const model = id => ({ id, provider: "fixture", api: "local" });
const text = text => ({ type: "text", text });
const user = value => ({ role: "user", content: [text(value)], timestamp: 1 });
const content = message => message.content.filter(c => c.type === "text").map(c => c.text).join("");
const update = fields => fields && ({
  model: fields.model && model(fields.model),
  thinkingLevel: fields.level,
  messages: fields.message === undefined ? [] : [user(fields.message)],
});

async function run(input) {
  const { steps } = input;
  const history = input.history === undefined ? [] : [user(input.history)];
  const steering = [...(input.steering ?? [])], followUp = [...(input.followUp ?? [])];
  const peer = Promise.withResolvers();
  const trace = [], committed = [], results = [], outcomes = new Map();
  let openRole, pendingRequest, requestIndex = 0, finished = false;

  const tool = {
    name: "double", label: "double", description: "Double a number",
    parameters: { type: "object", properties: { n: { type: "integer" } }, required: ["n"] },
    async execute(id, { n }, signal, progress) {
      if (id === input.waitForPeer) await peer.promise;
      if (id === input.fail) throw new Error("failed");
      assert.equal(typeof n, "number");
      progress({ content: [text(String(n))], details: {} });
      return { content: [text(String(n * 2))], terminate: input.terminate ?? false };
    },
  };

  function provider(selected, request, options) {
    assert.equal(pendingRequest, undefined);
    pendingRequest = { model: selected.id, thinkingLevel: options.reasoning ?? "off" };
    assert.deepEqual(request.messages, [...history, ...committed]);
    trace.push(`request ${selected.id}/${options.reasoning ?? "off"}`);
    const step = steps[requestIndex++];
    const calls = (step.calls ?? []).map(({ id, n, name = "double" }) =>
      ({ type: "toolCall", id, name, arguments: { n } }));
    const stopReason = step.stop ?? (calls.length ? "toolUse" : "stop");
    const answer = content => ({
      role: "assistant", content, stopReason, errorMessage: step.error, timestamp: 2,
      api: selected.api, provider: selected.provider, model: selected.id,
    });
    const message = answer(calls.length ? calls : [text(step.text ?? step.tokens?.join("") ?? "")]);
    return {
      async *[Symbol.asyncIterator]() {
        if (step.tokens) {
          yield { type: "start", partial: answer([]) };
          let prefix = "";
          for (const delta of step.tokens) {
            prefix += delta;
            yield { type: "text_delta", contentIndex: 0, delta, partial: answer([text(prefix)]) };
          }
        }
        yield stopReason === "error" || stopReason === "aborted"
          ? { type: "error", reason: stopReason, error: message }
          : { type: "done", reason: stopReason, message };
      },
      async result() { return message; },
    };
  }

  const config = {
    model: model("base"), reasoning: "low", toolExecution: input.mode ?? "parallel",
    convertToLlm: messages => messages,
    getSteeringMessages: async () => (steering.shift() ?? []).map(user),
    getFollowUpMessages: async () => (followUp.shift() ?? []).map(user),
    prepareRequest: async () => update(steps[requestIndex].request),
    prepareNextTurn: async () => update(steps[requestIndex - 1].next),
    beforeToolCall: async ({ toolCall }) => toolCall.id === input.block
      ? { block: true, reason: "denied", terminate: true } : undefined,
    async finishTurn(turn) {
      assert.deepEqual({ model: turn.message.model, thinkingLevel: turn.message.thinkingLevel }, pendingRequest);
      pendingRequest = undefined;
      assert.deepEqual(turn.newMessages, committed);
      assert.deepEqual(turn.context.messages, [...history, ...committed]);
      assert.deepEqual(turn.toolResults, results);
      const action = steps[requestIndex - 1].action;
      if (action) return { action };
    },
  };

  function record(message) {
    if (message.role === "system") return "tools " + message.toolsAdded.map(tool => tool.name).join(",");
    if (message.role === "user") return "user " + content(message);
    if (message.role === "assistant") {
      const calls = message.content.filter(c => c.type === "toolCall");
      return calls.length ? "calls " + calls.map(call => call.id).join(",")
        : "assistant " + (message.errorMessage ?? content(message));
    }
    assert.equal(message.role, "toolResult");
    const outcome = outcomes.get(message.toolCallId);
    assert.deepEqual(outcome.result.content, message.content);
    assert.equal(outcome.isError, message.isError);
    results.push(message);
    return (message.isError ? "failure " : "result ") + message.toolCallId + "=" + content(message);
  }

  function observe(event) {
    assert.equal(finished, false);
    const { type, message, toolCallId: id } = event;
    switch (type) {
      case "agent_start": trace.push("start"); break;
      case "turn_start": results.length = 0; trace.push("turn"); break;
      case "message_start": assert.equal(openRole, undefined); openRole = message.role; break;
      case "message_update":
        assert.equal(openRole, "assistant");
        assert.equal(event.assistantMessageEvent.type, "text_delta");
        trace.push("delta " + event.assistantMessageEvent.delta + "=" + content(message));
        break;
      case "message_end":
        assert.equal(openRole, message.role);
        openRole = undefined;
        committed.push(message);
        trace.push(record(message));
        break;
      case "tool_execution_start": trace.push("start " + id); break;
      case "tool_execution_update": trace.push("progress " + id + "=" + content(event.partialResult)); break;
      case "tool_execution_end":
        outcomes.set(id, event);
        trace.push("finish " + id);
        if (id !== input.waitForPeer) peer.resolve();
        break;
      case "turn_end":
        assert.equal(pendingRequest, undefined);
        assert.deepEqual(event.toolResults, results);
        assert.deepEqual(committed.findLast(m => m.role === "assistant"), message);
        trace.push("end " + message.stopReason);
        break;
      case "agent_end":
        assert.equal(openRole, undefined);
        assert.deepEqual(event.messages, committed);
        finished = true;
        break;
      default: assert.fail("Unexpected event " + type);
    }
  }

  const context = { messages: [...history], tools: steps.some(step => step.calls) ? [tool] : [] };
  const { signal } = new AbortController();
  const added = input.prompt === undefined
    ? await pi.runAgentLoopContinue(context, config, observe, signal, provider)
    : await pi.runAgentLoop([user(input.prompt)], context, config, observe, signal, provider);
  assert.ok(finished);
  assert.equal(requestIndex, steps.length);
  assert.deepEqual(added, committed);
  for (const message of [...steering, ...followUp].flat()) trace.push("queued " + message);
  return trace;
}

for (const [name, { expected, ...input }] of Object.entries(cases)) {
  it("Pi portable contract: " + name, async () => {
    assert.deepEqual(await run(input), ["start", ...expected]);
  });
}
