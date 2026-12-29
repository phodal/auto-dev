import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const fields = ["systemPrompt", "model", "thinkingLevel", "tools", "messages", "isStreaming",
  "streamingMessage", "pendingToolCalls", "errorMessage"];
const user = content => ({ role: "user", content, timestamp: 1 });
const text = text => ({ type: "text", text });
const work = execute => ({ name: "work", label: "Work", description: "Test tool", parameters: { type: "object" }, execute });
function stream(content = [text("done")], stopReason = "stop") {
  const message = { role: "assistant", content, stopReason, timestamp: 2, model: "local", provider: "test", api: "local" };
  return {
    async *[Symbol.asyncIterator]() {
      yield { type: "start", partial: { ...message, content: [] } };
      yield { type: "done", message, reason: stopReason };
    },
    async result() { return message; },
  };
}

function shape(state) {
  const spread = { ...state }, copied = Object.assign({}, state);
  expect(Object.getPrototypeOf(state)).toBe(Object.prototype);
  expect(Reflect.ownKeys(state)).toEqual(fields);
  expect(Object.keys(state)).toEqual(fields);
  for (const view of [spread, copied]) {
    expect(Object.keys(view)).toEqual(fields);
    for (const field of fields) expect(view[field]).toBe(state[field]);
  }
  const descriptors = fields.map(key => {
    const d = Object.getOwnPropertyDescriptor(state, key);
    return [key, d.enumerable, d.configurable, d.writable, typeof d.get, typeof d.set];
  });
  return { descriptors, json: JSON.stringify(state) };
}

it("exposes the same own properties and serialized state with no internal Kotlin objects", () => {
  function inspect({ Agent }) {
    const initialState = { systemPrompt: "system", tools: [work(async () => {})], messages: [user("start")] };
    const agent = new Agent({ initialState, streamFn: stream, privateOption: "host-only" });
    const populated = shape(agent.state);
    expect(populated.json).not.toContain("host-only");
    return [shape(new Agent({ streamFn: stream }).state), populated];
  }
  expect(inspect(kotlin)).toEqual(inspect(pi));
});

it("Object.assign copies only the outer arrays and keeps the system prompt derived from messages", () => {
  function assign({ Agent }) {
    const agent = new Agent({ streamFn: stream });
    const state = agent.state;
    const head = { role: "system", content: "first", timestamp: 0 };
    const messages = [head], tool = work(async () => {}), tools = [tool], pending = new Set(["external"]);
    Object.assign(state, {
      messages, tools, thinkingLevel: "medium", model: { id: "replaced" },
      isStreaming: true, streamingMessage: user("draft"), pendingToolCalls: pending, errorMessage: "old",
    });
    messages.length = tools.length = 0;
    expect(state.messages[0]).toBe(head);
    expect(state.tools[0]).toBe(tool);
    expect(state.pendingToolCalls).toBe(pending);
    expect(() => Object.assign(state, { systemPrompt: "ignored" })).toThrow(TypeError);
    const copy = { ...state };
    head.content = "changed";
    expect(copy.systemPrompt).toBe("first");
    expect(state.systemPrompt).toBe("changed");
    const assigned = shape(state);
    agent.reset();
    expect(agent.state).toBe(state);
    return [assigned, shape(state), [...copy.pendingToolCalls], [...state.pendingToolCalls]];
  }
  expect(assign(kotlin)).toEqual(assign(pi));
});

it("spreads a live state at each event while earlier pending set snapshots stay unchanged", async () => {
  async function run({ Agent }) {
    const gate = Promise.withResolvers();
    const calls = ["a", "b"].map(id => ({ type: "toolCall", name: "work", arguments: {}, id }));
    const tool = work(async id => {
      if (id === "a") await gate.promise;
      return { content: [text(id)], details: { id }, terminate: true };
    });
    const agent = new Agent({ initialState: { tools: [tool] }, streamFn: () => stream(calls, "toolUse") });
    const state = agent.state, snapshots = [], observations = [];
    function record(type, event) {
      const copy = { ...agent.state };
      snapshots.push(copy.pendingToolCalls);
      const json = JSON.parse(JSON.stringify(state));
      observations.push([type, state === agent.state, copy.isStreaming, json.isStreaming,
        copy.streamingMessage === event?.message, json.streamingMessage?.role, [...copy.pendingToolCalls],
        json.pendingToolCalls, json.messages.map(m => m.role)]);
    }
    agent.subscribe(async event => {
      record(event.type, event);
      if (event.type === "tool_execution_end" && event.toolCallId === "b") gate.resolve();
      if (event.type === "agent_end") {
        await Promise.resolve();
        record("end-listener");
      }
    });
    await agent.prompt(user("start"));
    record("idle");
    return { observations, pending: snapshots.map(ids => [...ids]) };
  }
  const expected = await run(pi);
  expect(expected.pending).toContainEqual(["a", "b"]);
  expect(expected.observations.at(-2)[2]).toBe(true);
  expect(expected.observations.at(-1)[2]).toBe(false);
  expect(await run(kotlin)).toEqual(expected);
});

it("includes an error only until the next run resets it", async () => {
  async function run({ Agent }) {
    const agent = new Agent({ streamFn: () => { throw new Error("offline"); } });
    await agent.prompt(user("first"));
    const failure = { ...agent.state };
    const error = JSON.parse(JSON.stringify(agent.state)).errorMessage;
    agent.streamFunction = () => stream();
    await agent.prompt(user("retry"));
    return [error, failure.errorMessage, agent.state.errorMessage, Object.keys(JSON.parse(JSON.stringify(agent.state)))];
  }
  const expected = await run(pi);
  expect(expected.slice(0, 3)).toEqual(["offline", "offline", undefined]);
  expect(await run(kotlin)).toEqual(expected);
});

it("accepts null constructor options when a default stream function is installed", async () => {
  async function run(core) {
    core.setDefaultStreamFn(() => stream());
    try {
      const agent = new core.Agent(null);
      await agent.prompt(user("start"));
      return shape(agent.state);
    } finally {
      core.setDefaultStreamFn(undefined);
    }
  }
  expect(await run(kotlin)).toEqual(await run(pi));
});
