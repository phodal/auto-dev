import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const model = { id: "local-model", provider: "fixture", api: "openai-responses", contextWindow: 8192 };
const user = content => ({ role: "user", content, timestamp: 1 });
const proxyUrl = "https://proxy.invalid/root";
const usage = {
  input: 21, output: 9, cacheRead: 5, cacheWrite: 2, totalTokens: 37,
  cost: { input: 0.2, output: 0.3, cacheRead: 0.01, cacheWrite: 0.02, total: 0.53 },
};
const done = reason => ({ type: "done", reason, usage, providerThinkingLevel: "high" });
const line = event => "data: " + JSON.stringify(event);
const encoder = new TextEncoder();

// Capture Pi's live partial before submitting the next frame. Preserve clock field presence and type.
function record(value) {
  return JSON.parse(JSON.stringify(value, function (key, field) {
    return this.role && (key === "timestamp" || key === "durationMs") ? typeof field : field;
  }));
}

function contract(name, exercise) {
  it(name, async () => {
    const expected = await exercise(pi);
    const actual = await exercise(kotlin);
    expect(actual).toStrictEqual(expected);
  });
}

function mockFetch(...responses) {
  const requests = [];
  vi.stubGlobal("fetch", vi.fn(async (url, init) => {
    const headers = Object.fromEntries(new Headers(init.headers));
    requests.push({ url, method: init.method, headers, body: JSON.parse(init.body) });
    if (!responses.length) throw new Error("Unexpected proxy request");
    return responses.shift();
  }));
  return requests;
}

function channel() {
  let writer;
  const cancel = vi.fn();
  const response = new Response(new ReadableStream({
    start(controller) { writer = controller; },
    cancel,
  }), { headers: { "Content-Type": "text/event-stream" } });
  return {
    response, cancel,
    write(data, width = Infinity) {
      const bytes = encoder.encode(data);
      for (let i = 0; i < bytes.length; i += width) writer.enqueue(bytes.subarray(i, i + width));
    },
    close() { writer.close(); },
  };
}

function open(core, body, sessionId, options = {}) {
  const controller = new AbortController();
  const stream = core.streamProxy({ ...model }, { messages: [user(sessionId)] }, {
    proxyUrl, authToken: "token-" + sessionId, sessionId, signal: controller.signal, ...options,
  });
  const iterator = stream[Symbol.asyncIterator]();
  const events = [];
  async function read(type) {
    const item = await iterator.next();
    expect(item.done).toBe(false);
    expect(item.value.type).toBe(type);
    events.push(record(item.value));
  }
  return {
    async send(event, width) {
      body.write(line(event) + "\r\n", width);
      await read(event.type);
    },
    async finish(event) {
      if (event) {
        body.write(line(event), 3);
        body.close();
      } else {
        controller.abort();
      }
      await read(event?.type ?? "error");
      expect((await iterator.next()).done).toBe(true);
      const result = record(await stream.result());
      const last = events.at(-1);
      expect(result).toStrictEqual(last.message ?? last.error);
      expect(result.stopReason).toBe(event?.reason ?? "aborted");
      return { events, result };
    },
  };
}

contract("splits UTF-8, CRLF and long SSE lines across signed thinking and text blocks", async core => {
  const body = channel();
  const requests = mockFetch(body.response);
  const stream = open(core, body, "signed");
  body.write(": heartbeat\r\nevent: update\r\nid: 42\r\ndata:   \r\n\r\n", 2);
  await stream.send({ type: "start" }, 1);
  await stream.send({ type: "thinking_start", contentIndex: 0 });
  await stream.send({ type: "text_start", contentIndex: 1 });
  await stream.send({ type: "thinking_delta", contentIndex: 0, delta: "check \u4e2d\ud83e\uddea" }, 1);
  await stream.send({ type: "text_delta", contentIndex: 1, delta: "line\n".repeat(400) }, 17);
  await stream.send({ type: "thinking_delta", contentIndex: 0, delta: " again" });
  await stream.send({ type: "thinking_end", contentIndex: 0, contentSignature: "reason-sig" });
  await stream.send({ type: "text_delta", contentIndex: 1, delta: "\u00e9\ud83c\udf0d" }, 1);
  await stream.send({ type: "text_end", contentIndex: 1, contentSignature: "answer-sig" });
  return { trace: await stream.finish(done("stop")), requests };
});

contract("keeps concurrent argument previews independent and finalizes in reverse order", async core => {
  const body = channel();
  mockFetch(body.response);
  const stream = open(core, body, "tools");
  await stream.send({ type: "start" });
  await stream.send({ type: "toolcall_start", contentIndex: 0, id: "a", toolName: "lo" });
  await stream.send({ type: "toolcall_start", contentIndex: 1, id: "b", toolName: "list" });
  for (const [contentIndex, delta] of [
    [0, '{"key":"hel'], [1, '{"ids":[1,'], [0, 'lo","ok":tr'], [1, '2]}'], [0, 'ue}'],
  ]) await stream.send({ type: "toolcall_delta", contentIndex, delta }, 5);
  await stream.send({ type: "toolcall_end", contentIndex: 1, toolCall: {
    type: "toolCall", id: "b", name: "list", arguments: { ids: [2, 1] }, namespace: "remote",
  } });
  await stream.send({ type: "toolcall_end", contentIndex: 0, toolCall: {
    type: "toolCall", id: "a", name: "lookup", arguments: { key: "canonical" }, thoughtSignature: "sig",
  } });
  return stream.finish(done("toolUse"));
});

for (const reason of ["length", "error", "aborted"]) {
  contract("retains the preview and usage on proxy terminal reason " + reason, async core => {
    const body = channel();
    mockFetch(body.response);
    const stream = open(core, body, reason);
    await stream.send({ type: "start" });
    await stream.send({ type: "toolcall_start", contentIndex: 0, id: "partial", toolName: "lookup" });
    await stream.send({ type: "toolcall_delta", contentIndex: 0, delta: '{"key":"unfinished' });
    return stream.finish(reason === "length" ? done(reason) : {
      type: "error", reason, usage, providerThinkingLevel: "medium", errorMessage: "generation interrupted",
    });
  });
}

contract("cancels a pending read without affecting another in-flight request", async core => {
  const first = channel(), second = channel();
  const requests = mockFetch(first.response, second.response);
  const a = open(core, first, "first");
  await a.send({ type: "start" });
  const b = open(core, second, "second");
  await b.send({ type: "start" });
  for (const stream of [a, b]) await stream.send({ type: "text_start", contentIndex: 0 });
  await a.send({ type: "text_delta", contentIndex: 0, delta: "interrupted" });
  await b.send({ type: "text_delta", contentIndex: 0, delta: "still" });
  const interrupted = await a.finish();
  expect(first.cancel).toHaveBeenCalledTimes(1);
  expect(second.cancel).not.toHaveBeenCalled();
  await b.send({ type: "text_delta", contentIndex: 0, delta: " here" });
  await b.send({ type: "text_end", contentIndex: 0 });
  return { interrupted, completed: await b.finish(done("stop")), requests };
});

contract("forwards serializable options and keeps proxy and provider credentials separate", async core => {
  const body = channel();
  const requests = mockFetch(body.response);
  const stream = open(core, body, "options", {
    apiKey: "private-provider-key", identity: { name: "private-client" }, extra: "private-option",
    temperature: 0, maxTokens: 512, reasoning: "high", cacheRetention: "short",
    disableContinuation: false, transport: "sse", maxRetryDelayMs: 0,
    samplingParams: { top_p: 0.85 }, thinkingBudgets: { high: 256 },
    metadata: { task: "example" }, headers: { "X-Provider-Tag": "demo" },
  });
  await stream.send({ type: "start" });
  const trace = await stream.finish(done("stop"));
  expect(requests).toHaveLength(1);
  expect(requests[0].headers.authorization).toBe("Bearer token-options");
  expect(JSON.stringify({ body: requests[0].body, trace })).not.toContain("token-options");
  expect(JSON.stringify({ requests, trace })).not.toContain("private-");
  return { requests, trace };
});

it("intentionally redacts a proxy credential echoed in an HTTP error", async () => {
  const authToken = "synthetic-denied-token";
  async function denied(core) {
    const requests = mockFetch(Response.json({ error: "denied " + authToken }, { status: 403 }));
    const stream = core.streamProxy({ ...model }, { messages: [user("access")] }, { proxyUrl, authToken });
    const events = [];
    for await (const event of stream) events.push(record(event));
    const result = record(await stream.result());
    expect(requests).toHaveLength(1);
    expect(events).toHaveLength(1);
    expect(events[0]).toMatchObject({ type: "error", reason: "error", error: result });
    return { events, result };
  }
  const expected = await denied(pi);
  const actual = await denied(kotlin);
  expect(expected.result.errorMessage).toContain(authToken);
  expect(JSON.stringify(actual)).not.toContain(authToken);
  // Only transform the reference diagnostic. Compare the Kotlin output unchanged.
  for (const message of [expected.events[0].error, expected.result]) {
    message.errorMessage = message.errorMessage.replaceAll(authToken, "[redacted]");
  }
  expect(actual).toStrictEqual(expected);
});

contract("replays finalized calls and real tool results through the next proxy turn", async core => {
  function response(...events) {
    const body = channel();
    body.write(events.map(line).join("\n") + "\n");
    body.close();
    return body.response;
  }
  const requests = mockFetch(
    response({ type: "start" },
      { type: "toolcall_start", contentIndex: 0, id: "inc-1", toolName: "increment" },
      { type: "toolcall_delta", contentIndex: 0, delta: '{"n":3}' },
      { type: "toolcall_end", contentIndex: 0, toolCall: {
        type: "toolCall", id: "inc-1", name: "increment", arguments: { n: 8 },
      } }, done("toolUse")),
    response({ type: "start" }, { type: "text_start", contentIndex: 0 },
      { type: "text_delta", contentIndex: 0, delta: "finished" },
      { type: "text_end", contentIndex: 0, contentSignature: "final" }, done("stop")),
  );
  const executions = [];
  const tool = {
    name: "increment", label: "Increment", description: "Add one",
    parameters: { type: "object", properties: { n: { type: "integer" } }, required: ["n"] },
    async execute(id, args) {
      executions.push({ id, args });
      return { content: [{ type: "text", text: String(args.n + 1) }], details: { n: args.n } };
    },
  };
  const config = { model: { ...model }, sessionId: "loop", reasoning: "high", convertToLlm: messages => messages };
  const result = await core.runAgentLoop([user("increment")], { messages: [], tools: [tool] },
    config, async () => {}, new AbortController().signal,
    (selected, context, options) => core.streamProxy(selected, context, {
      ...options, proxyUrl, authToken: "turn-" + requests.length,
    }));
  expect(requests).toHaveLength(2);
  expect(executions).toHaveLength(1);
  expect(result.at(-1).stopReason).toBe("stop");
  return record({ requests, executions, result });
});
