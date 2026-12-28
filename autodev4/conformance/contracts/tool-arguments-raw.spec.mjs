import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const text = value => ({ type: "text", text: value });
const result = value => ({ content: [text(value)], details: {} });
const assistant = block => ({
  role: "assistant", content: [block], stopReason: "toolUse", timestamp: 1,
  api: "local", provider: "test", model: "fixture",
});
const echo = extra => ({
  name: "echo", label: "Echo", description: "Echo",
  parameters: { type: "object", properties: { value: { type: "string" } }, required: ["value"] },
  async execute(_id, args) { extra?.ran && extra.ran.push(args); return result(String(args.value)); },
  ...extra,
});

async function invoke(core, block, tool) {
  const outcome = await core.runToolCall(block, {
    context: { messages: [] }, assistantMessage: assistant(block), tools: [tool],
  });
  return {
    isError: outcome.isError,
    text: outcome.result?.content?.[0]?.text,
    executed: typeof outcome.durationMs === "number",
  };
}

async function compare(block, tool) {
  const expected = await invoke(pi, block, tool());
  expect(await invoke(kotlin, block, tool())).toEqual(expected);
  return expected;
}

for (const [name, args] of [
  ["string", "nope"], ["array", ["nope"]], ["null", null], ["integer", 7], ["boolean", true],
]) {
  it("reports schema diagnostics for " + name + " arguments", async () => {
    const expected = await compare(
      { type: "toolCall", id: "t", name: "echo", arguments: args },
      () => echo(),
    );
    expect(expected.isError).toBe(true);
    expect(expected.executed).toBe(false);
    expect(expected.text).toContain("root: expected object, got " + name);
  });
}

it("reports schema diagnostics when arguments are missing", async () => {
  const expected = await compare({ type: "toolCall", id: "t", name: "echo" }, () => echo());
  expect(expected.text).toContain("root: expected object, got undefined");
});

it("lets argumentsError outrank schema diagnostics after preparation", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: "nope", argumentsError: "broken json" },
    () => echo(),
  );
  expect(expected.text).toBe('Invalid arguments for tool "echo": broken json');
});

it("still runs prepareArguments for non-objects and argumentsError", async () => {
  async function run(core) {
    const seen = [];
    const tool = echo({
      prepareArguments(value) { seen.push(value); return { value: "fixed" }; },
    });
    const outcome = await invoke(core, {
      type: "toolCall", id: "t", name: "echo", arguments: "nope", argumentsError: "broken json",
    }, tool);
    return { seen, outcome };
  }
  const expected = await run(pi);
  expect(expected.seen).toEqual(["nope"]);
  expect(expected.outcome.text).toBe('Invalid arguments for tool "echo": broken json');
  expect(await run(kotlin)).toEqual(expected);
});

it("normalizes non-object arguments through prepareArguments before schema checks", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: "7" },
    () => echo({ prepareArguments(value) { return { value: String(value) }; } }),
  );
  expect(expected).toEqual({ isError: false, text: "7", executed: true });
});

it("validates a non-object returned by prepareArguments", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { value: "ok" } },
    () => echo({ prepareArguments() { return "still-raw"; } }),
  );
  expect(expected.isError).toBe(true);
  expect(expected.text).toContain("Received arguments:\n\"still-raw\"");
});

it("keeps prepareArguments failures ahead of argumentsError", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: "nope", argumentsError: "broken json" },
    () => echo({ prepareArguments() { throw new Error("prepare failed"); } }),
  );
  expect(expected.text).toBe("prepare failed");
});
