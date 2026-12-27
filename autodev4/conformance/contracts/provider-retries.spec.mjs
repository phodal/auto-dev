import Anthropic from "../../../build/pi-reference/node_modules/@anthropic-ai/sdk/index.mjs";
import { normalizeContext } from "../../../build/pi-reference/packages/ai/src/utils/transcript.ts";
import * as piChat from "../../../build/pi-reference/packages/ai/src/api/openai-completions.ts";
import * as piResponses from "../../../build/pi-reference/packages/ai/src/api/openai-responses.ts";
import * as piAnthropic from "../../../build/pi-reference/packages/ai/src/api/anthropic-messages.ts";
import * as piCodex from "../../../build/pi-reference/packages/ai/src/api/openai-codex-responses.ts";
import * as piMistral from "../../../build/pi-reference/packages/ai/src/api/mistral-conversations.ts";
import * as piMessages from "../../../build/pi-reference/packages/ai/src/api/pi-messages.ts";
import * as chat from "../../ai/js/chat.mjs";
import * as responses from "../../ai/js/responses.mjs";
import * as anthropic from "../../ai/js/anthropic.mjs";
import * as codex from "../../ai/js/codex-responses.mjs";
import * as mistral from "../../ai/js/mistral.mjs";
import * as messages from "../../ai/js/pi-messages.mjs";

const adapters = [
  ["openai-completions", "openai", piChat, chat],
  ["openai-responses", "openai", piResponses, responses],
  ["anthropic-messages", "anthropic", piAnthropic, anthropic],
  ["openai-codex-responses", "openai-codex", piCodex, codex],
  ["mistral-conversations", "mistral", piMistral, mistral],
  ["pi-messages", "radius", piMessages, messages],
];
const marker = "private-fixture-value";
const routing = btoa(JSON.stringify({ "https://api.openai.com/auth": { chatgpt_account_id: "mock" } }));
const usage = { input: 3, output: 2, cacheRead: 0, cacheWrite: 0, totalTokens: 5,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } };

function frames(api) {
  if (api === "pi-messages") return [
    { type: "start" }, { type: "text_start", contentIndex: 0 },
    { type: "text_delta", contentIndex: 0, delta: "ok" },
    { type: "text_end", contentIndex: 0, content: "ok" }, { type: "done", reason: "stop", usage },
  ];
  if (api === "anthropic-messages") return [
    { type: "message_start", message: { id: "msg_1", usage: { input_tokens: 3, output_tokens: 0 } } },
    { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } },
    { type: "content_block_delta", index: 0, delta: { type: "text_delta", text: "ok" } },
    { type: "content_block_stop", index: 0 },
    { type: "message_delta", delta: { stop_reason: "end_turn" }, usage: { input_tokens: 3, output_tokens: 2 } },
    { type: "message_stop" },
  ];
  if (api.endsWith("-responses")) return [
    { type: "response.output_item.added", item: { type: "message", id: "msg_1", role: "assistant", content: [] } },
    { type: "response.content_part.added", part: { type: "output_text", text: "" } },
    { type: "response.output_text.delta", delta: "ok" },
    { type: "response.output_item.done", item: { type: "message", id: "msg_1", role: "assistant",
      status: "completed", content: [{ type: "output_text", text: "ok" }] } },
    { type: "response.completed", response: { status: "completed", usage: {
      input_tokens: 3, output_tokens: 2, total_tokens: 5, input_tokens_details: { cached_tokens: 0 },
    } } },
  ];
  return [
    { id: "chat_1", choices: [{ index: 0, delta: { content: "ok" } }] },
    { id: "chat_1", choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
      usage: { prompt_tokens: 3, completion_tokens: 2, total_tokens: 5 } },
  ];
}

function sse(api, interrupted, headers) {
  const events = frames(api);
  const data = (interrupted ? events.slice(0, -1) : events).map(event =>
    (api === "anthropic-messages" ? "event: " + event.type + "\n" : "") +
    "data: " + JSON.stringify(event) + "\n\n").join("");
  let sent = false;
  const body = interrupted ? new ReadableStream({
    pull(controller) {
      if (sent) controller.error(new TypeError("connection lost"));
      else controller.enqueue(new TextEncoder().encode(data));
      sent = true;
    },
  }) : data;
  return new Response(body, { headers: { ...headers, "content-type": "text/event-stream" } });
}

async function run(adapter, api, provider, scenario) {
  const model = { api, provider, id: "test-model", name: "Mock", baseUrl: "https://mock.invalid/v1",
    reasoning: false, input: ["text"], cost: usage.cost, contextWindow: 32768, maxTokens: 512 };
  const context = normalizeContext({ messages: [{ role: "user", content: "hello", timestamp: 1 }] });
  const log = [];
  const controller = new AbortController();
  const bodies = [];
  const started = Date.now();
  const options = {
    apiKey: provider === "openai-codex" ? "mock." + routing + ".mock" : marker,
    transport: "sse", signal: controller.signal, maxRetries: 1, ...scenario.options,
    onPayload(_payload, target) { log.push(["payload", target === model]); },
    async onResponse({ status, headers }, target) {
      await Promise.resolve();
      log.push(["response", status, headers["x-attempt"], headers["retry-after-ms"], target === model]);
      if (scenario.hookError && log.filter(item => item[0] === "response").length === 1) throw new Error(marker);
      if (scenario.abort) controller.abort();
    },
    async fetch(_url, init) {
      const n = bodies.push(init.body);
      log.push(["fetch", n, scenario.timed ? Date.now() - started : undefined]);
      const step = scenario.steps[n - 1] ?? 200;
      if (step instanceof Error) throw step;
      const headers = { "x-attempt": String(n) };
      if (step === 200 || step === "partial") return sse(api, step === "partial", headers);
      return Response.json({ error: { code: scenario.code ?? "busy", message: marker } }, {
        status: step, headers: { ...headers, ...(scenario.headers ?? { "retry-after-ms": "2" }) },
      });
    },
  };
  let create;
  if (scenario.client) {
    options.client = new Anthropic({ apiKey: marker, baseURL: model.baseUrl, fetch: options.fetch });
    delete options.fetch;
    create = vi.spyOn(options.client.beta.messages, "create");
  }
  const stream = adapter[scenario.simple ? "streamSimple" : "stream"](model, context, options);
  const events = [];
  for await (const event of stream) events.push(event.type);
  const result = await stream.result();
  if (create) {
    expect(create).toHaveBeenCalledTimes(bodies.length);
    for (const [, settings] of create.mock.calls) expect(settings.maxRetries).toBe(0);
  }
  expect(bodies.length).toBeGreaterThan(0);
  expect(bodies.every(body => JSON.stringify(body) === JSON.stringify(bodies[0]))).toBe(true);
  return { log, attempts: bodies.length, stop: result.stopReason, events, error: result.errorMessage,
    ...(result.stopReason === "stop" && { text: result.content[0]?.text, tokens: result.usage.totalTokens }) };
}

async function exercise(adapter, api, provider, scenario) {
  if (!scenario.timed) return run(adapter, api, provider, scenario);
  vi.useFakeTimers({ toFake: ["Date", "setTimeout", "clearTimeout"] });
  try {
    const result = run(adapter, api, provider, scenario);
    await vi.advanceTimersByTimeAsync(8000);
    return await result;
  } finally {
    vi.useRealTimers();
  }
}

beforeEach(() => {
  vi.stubGlobal("fetch", vi.fn(() => { throw new Error("Unexpected ambient fetch"); }));
});

for (const [api, provider, reference, actual] of adapters) {
  const single = actual === mistral || actual === messages;
  describe(api, () => {
    function compare(title, scenario, attempts, stop) {
      it(title, async () => {
        const { error: referenceError, ...expected } = await exercise(reference, api, provider, scenario);
        const { error, ...received } = await exercise(actual, api, provider, scenario);
        expect(expected).toMatchObject({ attempts, stop });
        expect(received).toStrictEqual(expected);
        expect(error ?? "").not.toContain(marker);
        if (scenario.delayLimit) {
          expect(referenceError).toContain("Server requested 2s retry delay (max: 1s)");
          expect(error).toContain("Server requested 2s retry delay (max: 1s)");
        }
        expect(globalThis.fetch).not.toHaveBeenCalled();
      });
    }
    compare("decodes successful SSE", { steps: [200] }, 1, "stop");
    compare("observes each 503 and recovery", { steps: [503], simple: true }, single ? 1 : 2, single ? "error" : "stop");
    compare("reports every failed attempt", { steps: [429, 503] }, single ? 1 : 2, "error");
    compare("never replays after SSE starts", { steps: ["partial"] }, 1, "error");
    compare("defaults to a single request", { steps: [503], options: { maxRetries: undefined } }, 1, "error");
    const terminal = single || actual === codex;
    compare("handles insufficient quota", { steps: [429], code: "insufficient_quota" },
      terminal ? 1 : 2, terminal ? "error" : "stop");
    compare("handles a rejected response hook", { steps: [503], hookError: true },
      actual === codex ? 2 : 1, actual === codex ? "stop" : "error");
    compare("handles fetch rejections", { steps: [new Error(marker)] }, single ? 1 : 2, single ? "error" : "stop");
    if (!single) {
      compare("enforces the delay limit after reporting headers", { steps: [429], delayLimit: true,
        headers: { "retry-after-ms": "2000" }, options: { maxRetryDelayMs: 1000 } }, 1, "error");
      compare("honors cancellation from the response hook", { steps: [503], abort: true }, 1, "aborted");
      compare("handles x-should-retry false", { steps: [503], headers: { "x-should-retry": "false", "retry-after-ms": "2" } },
        actual === codex ? 2 : 1, actual === codex ? "stop" : "error");
      compare("reuses one payload through multiple retries", { steps: [429, 503], options: { maxRetries: 2 } }, 3, "stop");
    }
    if (actual === anthropic) {
      compare("retries SDK rejections with SDK retries disabled", { steps: [503], client: true }, 2, "stop");
      compare("reports final SDK failures once", { steps: [503, 429], client: true }, 2, "error");
      compare("retries SDK connection failures", { steps: [new Error(marker)], client: true }, 2, "stop");
    }
    if (actual === codex) {
      compare("backs off exponentially without retry headers", {
        steps: [503, 429, 502], headers: {}, timed: true, options: { maxRetries: 3 },
      }, 4, "stop");
      compare("falls back to seconds on malformed milliseconds", {
        steps: [503], headers: { "retry-after-ms": "17ms", "retry-after": "0.5" }, timed: true,
      }, 2, "stop");
      compare("uses server timing for transient error text", { steps: [400], code: "overloaded", timed: true }, 2, "stop");
      compare("uses connection backoff for other failures", { steps: [400], timed: true }, 2, "stop");
      compare("recognizes an exhaustion code on a non-429 response", { steps: [403], code: "usage_not_included" }, 1, "error");
      compare("ignores retry instructions on terminal quota", {
        steps: [429], code: "billing", headers: { "x-should-retry": "true", "retry-after-ms": "1" },
      }, 1, "error");
    } else if (!single) {
      compare("honors explicit retry overrides on 400", {
        steps: [400], headers: { "x-should-retry": "true", "retry-after-ms": "2" },
      }, 2, "stop");
      compare("does not retry an ordinary 400", { steps: [400] }, 1, "error");
    }
  });
}
