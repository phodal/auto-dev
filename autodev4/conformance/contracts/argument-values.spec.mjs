import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const text = value => ({ type: "text", text: value });
const result = value => ({ content: [text(value)], details: {} });
const assistant = block => ({
  role: "assistant", content: [block], stopReason: "toolUse", timestamp: 1,
  api: "local", provider: "test", model: "fixture",
});
const integerTool = extra => ({
  name: "echo", label: "Echo", description: "Echo",
  parameters: { type: "object", properties: { n: { type: "integer" } }, required: ["n"] },
  async execute(_id, args) { extra?.ran && extra.ran.push(args); return result("ran"); },
  ...extra,
});

function show(value) {
  if (typeof value === "number" && Number.isNaN(value)) return "NaN";
  if (value === Infinity) return "Infinity";
  if (value === -Infinity) return "-Infinity";
  if (typeof value === "bigint") return value.toString() + "n";
  if (value instanceof Uint8Array) return { bytes: Array.from(value) };
  if (Array.isArray(value)) return value.map(show);
  if (value && typeof value === "object") {
    const out = {};
    for (const key of Object.keys(value)) out[key] = show(value[key]);
    return out;
  }
  return value;
}

async function invoke(core, block, tool, extra = {}) {
  const ran = [];
  const definition = integerTool({
    ...tool,
    ran,
    async execute(id, args, signal, update) {
      ran.push(show(args));
      if (tool.execute) return tool.execute(id, args, signal, update);
      return result("ran");
    },
  });
  const outcome = await core.runToolCall(block, {
    context: extra.context ?? { messages: [] },
    assistantMessage: extra.assistantMessage ?? assistant(block),
    tools: [definition],
    ...extra.options,
  });
  return {
    isError: outcome.isError,
    text: outcome.result?.content?.[0]?.text,
    executed: typeof outcome.durationMs === "number",
    ran,
    sameCall: outcome.toolCall === block,
  };
}

async function compare(block, tool, extra) {
  const expected = await invoke(pi, block, tool, extra);
  expect(await invoke(kotlin, block, tool, extra)).toEqual(expected);
  return expected;
}

for (const [name, args] of [
  ["NaN", { n: NaN }],
  ["Infinity", { n: Infinity }],
  ["-Infinity", { n: -Infinity }],
  ["nested NaN", { n: 1, nested: { x: NaN } }],
]) {
  it("rejects non-finite " + name + " instead of coercing JSON null", async () => {
    const parameters = name === "nested NaN"
      ? {
        type: "object",
        properties: { n: { type: "integer" }, nested: { type: "object", properties: { x: { type: "number" } } } },
        required: ["n"],
      }
      : integerTool().parameters;
    const expected = await compare(
      { type: "toolCall", id: "t", name: "echo", arguments: args },
      { parameters },
    );
    expect(expected.isError).toBe(true);
    expect(expected.executed).toBe(false);
    expect(expected.ran).toEqual([]);
    expect(expected.text).toContain("got " + (name === "nested NaN" ? "NaN" : name));
  });
}

it("still coerces JSON null to 0 for integer arguments", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: null } },
    {},
  );
  expect(expected).toMatchObject({ isError: false, executed: true, ran: [{ n: 0 }] });
});

it("keeps explicit undefined from satisfying a required integer", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: undefined } },
    {},
  );
  expect(expected.isError).toBe(true);
  expect(expected.text).toContain("n: missing");
});

it("preserves integer precision across bigint tool conversions", async () => {
  const coerced = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: 1n } },
    {},
  );
  expect(coerced).toMatchObject({ isError: false, executed: true, ran: [{ n: 1 }] });
  const parameters = { type: "object", properties: { n: { type: "bigint" } }, required: ["n"] };
  for (const n of [1n, 1e20, -1e23]) {
    const kept = await compare(
      { type: "toolCall", id: "t", name: "echo", arguments: { n } }, { parameters },
    );
    expect(kept).toMatchObject({ isError: false, executed: true, ran: [{ n: BigInt(n).toString() + "n" }] });
  }
});

it("does not treat bytes as objects and accepts bytes schema values", async () => {
  const rejected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: new Uint8Array([1, 2]) } },
    { parameters: { type: "object", properties: { n: { type: "object" } }, required: ["n"] } },
  );
  expect(rejected.isError).toBe(true);
  expect(rejected.text).toContain("got bytes");
  const accepted = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: new Uint8Array([1, 2]) } },
    { parameters: { type: "object", properties: { n: { type: "bytes" } }, required: ["n"] } },
  );
  expect(accepted).toMatchObject({ isError: false, executed: true, ran: [{ n: { bytes: [1, 2] } }] });
});

it("reads inherited schema keywords and required lists", async () => {
  const inherited = Object.create({
    type: "object",
    properties: { n: { type: "integer" } },
    required: ["n"],
  });
  const typed = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: "nope" } },
    { parameters: inherited },
  );
  expect(typed.isError).toBe(true);
  expect(typed.text).toContain("expected integer, got string");
  const required = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: {} },
    { parameters: Object.assign(Object.create({ required: ["n"] }), {
      type: "object", properties: { n: { type: "integer" } },
    }) },
  );
  expect(required.isError).toBe(true);
  expect(required.text).toContain("n: missing");
});

it("does not let inherited argument properties satisfy required keys", async () => {
  const expected = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: Object.create({ n: 1 }) },
    {},
  );
  expect(expected.isError).toBe(true);
  expect(expected.text).toContain("n: missing");
});

it("rejects aggressive own keys instead of dropping them", async () => {
  const proto = {};
  Object.defineProperty(proto, "__proto__", {
    value: { polluted: true }, enumerable: true, configurable: true, writable: true,
  });
  proto.n = 1;
  const blocked = { type: "object", properties: { n: { type: "integer" } }, additionalProperties: false, required: ["n"] };
  const protoResult = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: proto },
    { parameters: blocked },
  );
  expect(protoResult.isError).toBe(true);
  expect(protoResult.text).toContain("__proto__: unknown field");
  const ctor = await compare(
    { type: "toolCall", id: "t", name: "echo", arguments: { n: 1, constructor: "x" } },
    { parameters: blocked },
  );
  expect(ctor.isError).toBe(true);
  expect(ctor.text).toContain("constructor: unknown field");
});

it("lets prepareArguments observe original NaN and still rejects after clone", async () => {
  async function run(core) {
    const seen = [];
    const block = { type: "toolCall", id: "t", name: "echo", arguments: { n: NaN } };
    const outcome = await invoke(core, block, {
      prepareArguments(value) {
        seen.push({ same: value === block.arguments, isNaN: Number.isNaN(value?.n) });
        return value;
      },
    });
    return { seen, outcome };
  }
  const expected = await run(pi);
  expect(expected.seen).toEqual([{ same: true, isNaN: true }]);
  expect(expected.outcome.isError).toBe(true);
  expect(await run(kotlin)).toEqual(expected);
});

it("keeps hook object identity and does not mix call arguments with assistantMessage", async () => {
  async function run(core) {
    const call = { type: "toolCall", id: "t", name: "echo", arguments: { n: 1 } };
    const other = { type: "toolCall", id: "t", name: "echo", arguments: { n: NaN } };
    const assistantMessage = assistant(other);
    const context = { messages: [] };
    const seen = [];
    const outcome = await invoke(core, call, {}, {
      assistantMessage,
      context,
      options: {
        async beforeToolCall(input) {
          seen.push({
            sameCall: input.toolCall === call,
            sameAssistant: input.assistantMessage === assistantMessage,
            sameContext: input.context === context,
            callN: input.toolCall.arguments.n,
            assistantIsNaN: Number.isNaN(input.assistantMessage.content[0].arguments.n),
            argsN: input.args.n,
            argsAreCall: input.args === call.arguments,
          });
        },
      },
    });
    return { outcome, seen };
  }
  const expected = await run(pi);
  expect(expected.seen).toEqual([{
    sameCall: true, sameAssistant: true, sameContext: true,
    callN: 1, assistantIsNaN: true, argsN: 1, argsAreCall: false,
  }]);
  expect(await run(kotlin)).toEqual(expected);
});

it("still executes after a hook writes NaN onto already validated args", async () => {
  async function run(core) {
    const seen = [];
    const outcome = await invoke(core, {
      type: "toolCall", id: "t", name: "echo", arguments: { n: 1 },
    }, {
      async execute(_id, args) { seen.push(Number.isNaN(args.n)); return result("ran"); },
    }, {
      options: { async beforeToolCall(input) { input.args.n = NaN; } },
    });
    return { seen, isError: outcome.isError, executed: outcome.executed };
  }
  const expected = await run(pi);
  expect(expected).toEqual({ seen: [true], isError: false, executed: true });
  expect(await run(kotlin)).toEqual(expected);
});
