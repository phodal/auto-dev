// Run in conformance with AUTODEV_REFERENCE=1 and PI_OFFLINE=1. Both sides consume the same SSE bytes.
import { stream as piChat } from "../../../build/pi-reference/packages/ai/src/api/openai-completions.ts";
import { stream as piResponses } from "../../../build/pi-reference/packages/ai/src/api/openai-responses.ts";
import { processResponsesStream as piProcess } from "../../../build/pi-reference/packages/ai/src/api/openai-responses-shared.ts";
import { stream as piCodex } from "../../../build/pi-reference/packages/ai/src/api/openai-codex-responses.ts";
import { stream as chat } from "../../ai/js/chat.mjs";
import { processResponsesStream, stream as responses } from "../../ai/js/responses.mjs";
import { stream as codex } from "../../ai/js/codex-responses.mjs";

const cost = {
  input: 1, output: 2, cacheRead: 0.25, cacheWrite: 1.25,
  tiers: [
    { inputTokensAbove: 100, input: 10, output: 12, cacheRead: 3, cacheWrite: 9 },
    { inputTokensAbove: 50, input: 5, output: 6, cacheRead: 2, cacheWrite: 7 },
  ],
};
const account = Buffer.from(JSON.stringify({ "https://api.openai.com/auth": { chatgpt_account_id: "fixture" } }));
const cache = { cached_tokens: 10, cache_write_tokens: 10 };

async function compare(reference, implementation, model, events, serviceTier) {
  const body = events.map(event => "data: " + JSON.stringify(event) + "\n\n").join("");
  const request = async stream => {
    const fetch = vi.fn(async () => new Response(body, { headers: { "content-type": "text/event-stream" } }));
    vi.stubGlobal("fetch", fetch);
    const result = await stream({
      id: "gpt-5.5", name: "Fixture", baseUrl: "https://example.invalid/v1", provider: "openai",
      reasoning: false, input: ["text"], contextWindow: 8192, maxTokens: 256, cost, ...model,
    }, { messages: [{ role: "user", content: "hello", timestamp: 1 }] }, {
      fetch, transport: "sse", serviceTier, maxRetries: 0,
      apiKey: model.api === "openai-codex-responses" ? "x." + account.toString("base64") + ".x" : "sk-fixture",
    }).result();
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(result.stopReason, result.errorMessage).toBe("stop");
    return result.usage;
  };
  const expected = await request(reference);
  expect(await request(implementation)).toStrictEqual(expected);
}

describe("Chat wire pricing", () => {
  const model = { api: "openai-completions" };
  const usage = {
    prompt_tokens: 101, prompt_tokens_details: cache, completion_tokens: 5,
    completion_tokens_details: { reasoning_tokens: 2 }, total_tokens: 999,
  };
  const choices = [{ index: 0, delta: { content: "ok" }, finish_reason: "stop" }];
  it("leaves initial usage untouched when no accounting arrives", () =>
    compare(piChat, chat, model, [{ choices }]));
  for (const prompt_tokens of [50, 51, 100, 101]) {
    it("counts both caches at prompt length " + prompt_tokens, () =>
      compare(piChat, chat, model, [{ choices }, { choices: [], usage: { ...usage, prompt_tokens } }]));
  }

  const components = { upstream_inference_prompt_cost: 0.2, upstream_inference_completions_cost: 0.3 };
  const byok = { cost: 0.1, is_byok: true };
  const billed = { cost: 0.1, is_byok: false };
  const router = { provider: "openrouter" };
  for (const [name, target, bill] of [
    ["non-router ignores billing", {}, billed],
    ["zero bill", router, { ...billed, cost: 0 }],
    ["regional host", { baseUrl: "https://eu.openrouter.ai/api/v1" }, billed],
    ["upstream already included", router, { ...billed, cost_details: { upstream_inference_cost: 1 } }],
    ["BYOK total", router, { ...byok, cost_details: { upstream_inference_cost: 0.6, server_tool_cost: 0.05 } }],
    ["BYOK split", router, { ...byok, cost_details: { upstream_inference_cost: null, ...components } }],
    ["missing upstream field", router, { ...byok, cost_details: components }],
    ["incomplete accounting", router, byok],
    ["invalid upstream", router, { ...byok, cost_details: { upstream_inference_cost: -1 } }],
    ["partial split", router, { ...byok, cost_details: { upstream_inference_cost: null, upstream_inference_prompt_cost: 0.2 } }],
    ["invalid charge", router, { ...billed, cost: "0.1" }],
    ["unknown BYOK", router, { cost: 0.1 }],
  ]) {
    it(name, () => compare(piChat, chat, { ...model, ...target }, [
      { choices: [{ ...choices[0], usage: { ...usage, ...bill } }] },
    ]));
  }
  it("reprices a later usage chunk without a bill", () =>
    compare(piChat, chat, { ...model, ...router }, [
      { choices, usage: { ...usage, ...billed } }, { choices: [], usage },
    ]));
});

it("reprices retained Responses counters and clears a previous provider total without new usage", async () => {
  const model = { api: "openai-responses", id: "fixture", provider: "openai", cost: { ...cost, imageOutput: 20 } };
  const finish = async processStream => {
    const output = {
      role: "assistant", content: [], stopReason: "pending",
      usage: {
        input: 81, cacheRead: 10, cacheWrite: 10, cacheWrite1h: 4, output: 10, imageOutput: 2, totalTokens: 111,
        cost: { total: 9, totalFromProvider: true },
      },
    };
    const event = { type: "response.completed", response: { status: "completed", output: [] } };
    await processStream([event], output, [], model);
    expect(output.stopReason).toBe("stop");
    return output.usage;
  };
  expect(await finish(processResponsesStream)).toStrictEqual(await finish(piProcess));
});

for (const [api, provider, reference, implementation, type] of [
  ["openai-responses", "openai", piResponses, responses, "response.completed"],
  ["openai-codex-responses", "openai-codex", piCodex, codex, "response.done"],
]) {
  describe(api + " wire pricing", () => {
    const model = { api, provider };
    const usage = {
      input_tokens: 101, input_tokens_details: cache, output_tokens: 5,
      output_tokens_details: { reasoning_tokens: 2 },
    };
    const terminal = fields => [{ type, response: { id: "resp_fixture", status: "completed", output: [], ...fields } }];
    it("prices the initial counters when usage is missing", () =>
      compare(reference, implementation, model, terminal({})));
    it("does not infer a missing total_tokens", () =>
      compare(reference, implementation, model, terminal({ usage })));
    it("keeps explicit zero total_tokens", () =>
      compare(reference, implementation, model, terminal({ usage: { ...usage, total_tokens: 0 } })));
    for (const [id, requested, returned] of [
      ["gpt-5.5", "priority", "default"], ["gpt-5.5", "flex", "default"],
      ["gpt-5.5", "priority", undefined], ["gpt-5.4", "flex", "priority"],
      ["gpt-5.4", "priority", "flex"], ["gpt-5.5", "auto", "fast"],
    ]) {
      it([id, requested, "echo", returned ?? "absent"].join(" "), () =>
        compare(reference, implementation, { ...model, id }, terminal({
          service_tier: returned, usage: { ...usage, total_tokens: 123 },
        }), requested));
    }
  });
}
