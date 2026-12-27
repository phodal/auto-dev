import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { createServer } from "node:http";
import { test } from "node:test";
import { streamOpenAICompletions } from "../ai/js/chat.mjs";

async function loopback(t, respond) {
  const apiKey = randomUUID();
  const privateBody = randomUUID();
  const requests = [];
  const server = createServer(async (request, response) => {
    const attempt = requests.push(request);
    let body = "";
    for await (const chunk of request) body += chunk;
    request.payload = body;
    function reject(status, delay) {
      response.writeHead(status, {
        "content-type": "application/json",
        "retry-after-ms": String(delay),
        "x-private": apiKey,
      });
      response.end(JSON.stringify({ error: { message: privateBody } }));
    }
    respond({ attempt, response, reject });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => {
    server.close();
    server.closeAllConnections();
  });

  const model = {
    provider: "local", api: "openai-completions", id: "fixture", contextWindow: 4096,
    baseUrl: "http://127.0.0.1:" + server.address().port + "/v1",
  };
  const context = { messages: [{ role: "user", content: "hello", timestamp: Date.now() }] };
  return async function run(count, reason, options = {}, observe = () => {}) {
    const stream = streamOpenAICompletions(model, context, { apiKey, maxRetries: 1, ...options });
    const events = [];
    for await (const event of stream) {
      events.push(event);
      observe(event);
    }
    const result = await stream.result();
    assert.equal(requests.length, count);
    for (const request of requests) {
      assert.equal(request.method, "POST");
      assert.equal(request.url, "/v1/chat/completions");
      assert.equal(request.headers.authorization, "Bearer " + apiKey);
      assert(!request.payload.includes(apiKey));
      const body = JSON.parse(request.payload);
      assert.equal(body.stream, true);
      assert.equal(body.model, model.id);
      assert.equal(body.messages.at(-1).content, "hello");
      assert.deepEqual(body, JSON.parse(requests[0].payload));
    }
    const transcript = JSON.stringify({ events, result });
    assert(!transcript.includes(apiKey), "API key leaked into the stream");
    assert(!transcript.includes(privateBody), "HTTP error body leaked into the stream");
    assert.equal(result.stopReason, reason, result.errorMessage);
    const terminal = events.at(-1);
    assert.equal(terminal.type, reason === "stop" ? "done" : "error");
    assert.equal(terminal.reason, reason);
    assert.deepEqual(terminal.message ?? terminal.error, result);
    return { result, deltas: events.filter(event => event.type === "text_delta").map(event => event.delta) };
  };
}

function chunk(content, finish_reason = null) {
  return "data: " + JSON.stringify({ choices: [{ index: 0, delta: { content }, finish_reason }] }) + "\n\n";
}

test("one retry recovers from HTTP 429 with retry-after-ms: 0", { timeout: 5000 }, async t => {
  const text = randomUUID();
  const run = await loopback(t, ({ attempt, response, reject }) => {
    if (attempt === 1) return reject(429, 0);
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.end(chunk(text, "stop") + "data: [DONE]\n\n");
  });
  const { result, deltas } = await run(2, "stop");
  assert.deepEqual(deltas, [text]);
  assert.deepEqual(result.content.map(block => block.text), [text]);
});

test("a disconnect after an observed delta never replays the request", { timeout: 5000 }, async t => {
  const text = randomUUID();
  let pending;
  const run = await loopback(t, ({ attempt, response, reject }) => {
    if (attempt > 1) return reject(503, 0);
    pending = response;
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.write(chunk(text));
  });
  const { result, deltas } = await run(1, "error", {}, event => {
    if (event.type === "text_delta") pending.destroy();
  });
  assert.deepEqual(deltas, [text]);
  assert.deepEqual(result.content.map(block => block.text), [text]);
  assert.match(result.errorMessage, /incomplete.*stream/i);
});

test("a delay above maxRetryDelayMs reports the limit and HTTP status", { timeout: 5000 }, async t => {
  const run = await loopback(t, ({ reject }) => reject(429, 3000));
  const { result } = await run(1, "error", { maxRetryDelayMs: 1000 });
  assert.match(result.errorMessage, /3s retry delay.*max: 1s/i);
  assert.match(result.errorMessage, /HTTP 429/);
});

test("exhausting one retry preserves the final status without the error body", { timeout: 5000 }, async t => {
  const run = await loopback(t, ({ attempt, reject }) => reject(attempt === 1 ? 429 : 503, 0));
  const { result } = await run(2, "error");
  assert.match(result.errorMessage, /HTTP 503/);
});

test("abort interrupts the retry delay before a second POST", { timeout: 5000 }, async t => {
  const controller = new AbortController();
  const run = await loopback(t, ({ reject }) => reject(429, 10000));
  let timer;
  t.after(() => clearTimeout(timer));
  const { result } = await run(1, "aborted", {
    signal: controller.signal,
    async fetch(url, init) {
      const response = await globalThis.fetch(url, init);
      // Start the abort clock only after the real rate-limit response has arrived.
      timer = setTimeout(() => controller.abort(), 50);
      return response;
    },
  });
  assert.equal(controller.signal.aborted, true);
  assert.match(result.errorMessage, /aborted/i);
});
