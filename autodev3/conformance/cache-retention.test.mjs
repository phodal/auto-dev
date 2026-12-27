import assert from "node:assert/strict";
import { test } from "node:test";
import { stream as anthropic } from "../ai/js/anthropic.mjs";
import { stream as chat } from "../ai/js/chat.mjs";
import { stream as responses } from "../ai/js/responses.mjs";
import { stream as piMessages } from "../ai/js/pi-messages.mjs";

const context = {
  messages: [
    { role: "system", content: "Answer briefly.", timestamp: 0 },
    { role: "user", content: "Hello", timestamp: 1 },
  ],
};

// Capture the production request without the conformance SDK's env injection.
async function payload(stream, api, options, compat = {}) {
  const model = {
    api, provider: "local", id: "fixture", baseUrl: "https://proxy.invalid/v1",
    contextWindow: 8192, maxTokens: 1024, compat,
  };
  let body;
  await stream(model, context, {
    apiKey: "fixture", sessionId: "session", ...options,
    async fetch(url, init) {
      body = JSON.parse(init.body);
      return new Response("{}", { status: 400 });
    },
  }).result();
  assert.ok(body, api);
  return body;
}

function setHostRetention(t, value) {
  const previous = process.env.PI_CACHE_RETENTION;
  process.env.PI_CACHE_RETENTION = value;
  t.after(() => {
    if (previous === undefined) delete process.env.PI_CACHE_RETENTION;
    else process.env.PI_CACHE_RETENTION = previous;
  });
}

// Kotlin coroutines select the host scheduler on first use, before any Node requests.
test("a host without process still accepts scoped retention", async t => {
  t.mock.getter(globalThis, "process", () => undefined);
  const env = {
    PI_CACHE_RETENTION: "long",
    get unrelated() { throw new Error("Unrelated environment field read"); },
  };
  assert.equal((await payload(chat, "openai-completions")).prompt_cache_retention, undefined);
  assert.equal((await payload(chat, "openai-completions", { env })).prompt_cache_retention, "24h");
});

for (const [api, stream, read, long] of [
  ["anthropic-messages", anthropic, body => body.system[0].cache_control.ttl, "1h"],
  ["openai-completions", chat, body => body.prompt_cache_retention, "24h"],
  ["openai-responses", responses, body => body.prompt_cache_retention, "24h"],
  ["pi-messages", piMessages, body => body.options.cacheRetention, "long"],
]) {
  test(api + " resolves cache retention per request", async t => {
    const retention = async options => read(await payload(stream, api, options));
    setHostRetention(t, "long");
    assert.equal(await retention(), long);
    assert.equal(await retention({ env: {} }), undefined);
    assert.equal(await retention({ env: { PI_CACHE_RETENTION: "short" } }), undefined);
    assert.equal(await retention({ cacheRetention: "short" }), api === "pi-messages" ? "short" : undefined);
    process.env.PI_CACHE_RETENTION = "none";
    assert.equal(await retention(), undefined);
    assert.equal(await retention({ env: { PI_CACHE_RETENTION: "long" } }), long);
    assert.equal(await retention({ cacheRetention: "long", env: {} }), long);
  });
}

test("explicit none wins over the host and scoped defaults", async t => {
  setHostRetention(t, "long");
  const options = { cacheRetention: "none", env: { PI_CACHE_RETENTION: "long" } };
  assert.equal((await payload(anthropic, "anthropic-messages", options)).system[0].cache_control, undefined);
  assert.equal((await payload(chat, "openai-completions", options)).prompt_cache_key, undefined);
  assert.equal((await payload(responses, "openai-responses", options)).prompt_cache_key, undefined);
  assert.equal((await payload(piMessages, "pi-messages", options)).options.cacheRetention, "none");
});

test("the Responses model selects the supported TTL field", async t => {
  setHostRetention(t, "long");
  const body = await payload(responses, "openai-responses", {}, { supportsExplicitPromptCacheMode: true });
  assert.deepEqual(body.prompt_cache_options, { ttl: "30m" });
  assert.equal(body.prompt_cache_retention, undefined);
});
