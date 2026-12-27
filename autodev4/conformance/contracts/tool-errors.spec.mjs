import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

async function run(core, stage, reason) {
  const block = { type: "toolCall", id: "test", name: "fail", arguments: {} };
  const options = {
    context: { messages: [] },
    assistantMessage: { role: "assistant", content: [block], stopReason: "toolUse" },
    tools: [{ name: "fail", label: "Fail", parameters: { type: "object" },
      execute: async () => ({ content: [{ type: "text", text: "result" }], details: {} }) }],
  };
  const reject = () => Promise.reject(reason);
  if (stage === "execute") options.tools[0].execute = reject;
  else options[stage] = reject;
  const outcome = await core.runToolCall(block, options);
  return { isError: outcome.isError, result: outcome.result, executed: typeof outcome.durationMs === "number" };
}

for (const stage of ["beforeToolCall", "execute", "afterToolCall"]) {
  it("settles a non-Error rejection from " + stage, async () => {
    for (const reason of [null, undefined, false, 42, "failed", { message: "value" }, new Error("failure")]) {
      const expected = await run(pi, stage, reason);
      expect(expected.isError).toBe(true);
      expect(await run(kotlin, stage, reason)).toEqual(expected);
    }
  });
}
