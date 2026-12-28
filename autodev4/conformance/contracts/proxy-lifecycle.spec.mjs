import * as pi from "autodev-agent-oracle";
import * as kotlin from "../../agent/js/index.mjs";

const model = { id: "model", api: "local", provider: "fixture" };
const options = { proxyUrl: "https://fixture.invalid", authToken: "synthetic-local" };
const usage = { input: 2, output: 1, totalTokens: 3 };
const done = { type: "done", reason: "stop", usage };
const start = { type: "start" };
const assistant = () => ({ role: "assistant", content: [], stopReason: "stop", timestamp: Date.now() });

function contract(name, verify) {
  it(name, async () => {
    await verify(pi);
    await verify(kotlin);
  });
}

// Keep the connection open between reads so reference equality is checked at each transition.
function open(core) {
  let body;
  const response = new Response(new ReadableStream({ start(controller) { body = controller; } }));
  vi.stubGlobal("fetch", vi.fn(async () => response));
  const abort = new AbortController();
  const stream = core.streamProxy(model, { messages: [] }, { ...options, signal: abort.signal });
  const reader = stream[Symbol.asyncIterator]();
  const write = event => body.enqueue(new TextEncoder().encode("data: " + JSON.stringify(event) + "\n"));
  async function next(type) {
    const { value, done } = await reader.next();
    expect(done).toBe(false);
    expect(value.type).toBe(type);
    return value;
  }
  return {
    stream, reader, next, write,
    send(event) { write(event); return next(event.type); },
    close() { body.close(); },
    abort() { abort.abort(); },
  };
}

contract("shares one live response and preserves signed text and thinking blocks", async core => {
  const run = open(core);
  const { partial } = await run.send(start);
  const content = partial.content;
  expect(partial.stopReason).toBe("pending");
  for (const [index, kind] of ["text", "thinking"].entries()) {
    const beginning = await run.send({ type: kind + "_start", contentIndex: index });
    expect(beginning.partial).toBe(partial);
    const block = content[index];
    expect(block[kind]).toBe("");
    const delta = await run.send({ type: kind + "_delta", contentIndex: index, delta: kind });
    expect(delta.partial.content).toBe(content);
    expect(content[index]).toBe(block);
    expect(block[kind]).toBe(kind);
    const end = await run.send({ type: kind + "_end", contentIndex: index, contentSignature: "sealed" });
    expect(end.partial).toBe(partial);
    expect(content[index]).toBe(block);
    expect(block[kind + "Signature"]).toBe("sealed");
  }
  run.write({ ...done, providerThinkingLevel: "high" });
  run.close();
  expect((await run.next("done")).message).toBe(partial);
  expect(await run.stream.result()).toBe(partial);
  expect(partial.content).toBe(content);
  expect(partial).toMatchObject({ stopReason: "stop", providerThinkingLevel: "high", usage });
  expect(partial.durationMs).toBeGreaterThanOrEqual(0);
});

contract("replaces tool previews on delta and merges final metadata into the last preview", async core => {
  const run = open(core);
  const { partial } = await run.send(start);
  const content = partial.content;
  await run.send({ type: "toolcall_start", contentIndex: 0, id: "i", toolName: "count" });
  const initial = content[0];
  await run.send({ type: "toolcall_delta", contentIndex: 0, delta: '{"n":1' });
  const first = content[0];
  expect(first).not.toBe(initial);
  await run.send({ type: "toolcall_delta", contentIndex: 0, delta: '2}' });
  const last = content[0];
  expect(last).not.toBe(first);
  expect(last.arguments.n).toBe(12);
  const toolCall = { type: "toolCall", id: "i", name: "count", arguments: { n: 15 }, namespace: "local" };
  const end = await run.send({ type: "toolcall_end", contentIndex: 0, toolCall });
  expect(end.toolCall).toBe(last);
  expect(end.partial).toBe(partial);
  expect(content[0]).toBe(last);
  expect(last).toStrictEqual(toolCall);
  expect(initial.arguments).toEqual({});
  run.write({ ...done, reason: "toolUse" });
  run.close();
  expect((await run.stream.result()).content[0]).toBe(last);
});

contract("sets optional signature and error properties even when the wire omits them", async core => {
  const run = open(core);
  const { partial } = await run.send(start);
  for (const [index, kind] of ["text", "thinking"].entries()) {
    await run.send({ type: kind + "_start", contentIndex: index });
    await run.send({ type: kind + "_end", contentIndex: index });
    expect(Object.hasOwn(partial.content[index], kind + "Signature")).toBe(true);
    expect(partial.content[index][kind + "Signature"]).toBeUndefined();
  }
  run.write({ type: "error", reason: "error", usage });
  run.close();
  expect(await run.stream.result()).toBe(partial);
  expect(Object.hasOwn(partial, "errorMessage")).toBe(true);
  expect(partial.errorMessage).toBeUndefined();
});

for (const finish of ["error", "abort", "eof"]) {
  contract("updates retained partial references on " + finish, async core => {
    const run = open(core);
    const { partial } = await run.send(start);
    await run.send({ type: "text_start", contentIndex: 0 });
    await run.send({ type: "text_delta", contentIndex: 0, delta: "kept" });
    if (finish === "abort") run.abort();
    else {
      if (finish === "error") run.write({ type: "error", reason: "error", errorMessage: "busy", usage });
      run.close();
    }
    expect((await run.next("error")).error).toBe(partial);
    expect(await run.stream.result()).toBe(partial);
    expect(partial.content[0].text).toBe("kept");
    expect(partial.stopReason).toBe(finish === "abort" ? "aborted" : "error");
    expect((await run.reader.next()).done).toBe(true);
  });
}

contract("buffers before iteration, exposes a stable result promise and ignores late pushes", async core => {
  const run = open(core);
  const result = run.stream.result();
  expect(run.stream.result()).toBe(result);
  run.write(start);
  run.write(done);
  run.close();
  const answer = await result;
  const ignored = assistant();
  run.stream.push({ ...done, message: ignored });
  run.stream.end(ignored);
  expect(ignored.durationMs).toBeUndefined();
  expect((await run.next("start")).partial).toBe(answer);
  expect((await run.next("done")).message).toBe(answer);
  expect((await run.reader.next()).done).toBe(true);
  expect(await run.stream.result()).toBe(answer);
});

contract("delivers to distinct readers in order and allows an individual reader to return", async core => {
  const run = open(core);
  const other = run.stream[Symbol.asyncIterator]();
  expect(other).not.toBe(run.reader);
  const first = run.reader.next(), second = other.next();
  const a = { ...start, partial: assistant() }, b = { ...start, partial: assistant() };
  run.stream.push(a);
  run.stream.push(b);
  expect((await first).value).toBe(a);
  expect((await second).value).toBe(b);
  await run.reader.return();
  const answer = assistant();
  run.stream.push({ ...done, message: answer });
  run.close();
  expect((await other.next()).value.message).toBe(answer);
  expect((await other.next()).done).toBe(true);
  expect(await run.stream.result()).toBe(answer);
  expect(answer.durationMs).toBeGreaterThanOrEqual(0);
});

contract("end preserves buffered events and a host-supplied duration", async core => {
  const run = open(core);
  const event = { ...start, partial: assistant() };
  const answer = { ...assistant(), durationMs: 600 };
  run.stream.push(event);
  run.stream.end(answer);
  run.close();
  expect(await run.stream.result()).toBe(answer);
  expect(answer.durationMs).toBe(600);
  expect(await run.next("start")).toBe(event);
  expect((await run.reader.next()).done).toBe(true);
});

contract("end without a result wakes all waiting readers before a later explicit result", async core => {
  const run = open(core);
  const other = run.stream[Symbol.asyncIterator]();
  const first = run.reader.next(), second = other.next();
  run.stream.end();
  expect((await first).done).toBe(true);
  expect((await second).done).toBe(true);
  const answer = assistant();
  run.stream.end(answer);
  run.close();
  expect(await Promise.race([run.stream.result(), Promise.resolve("pending")])).toBe(answer);
  expect(answer.durationMs).toBeUndefined();
});

contract("preserves the supplied path and uses HTTP status text only for fallback diagnostics", async core => {
  const fetch = vi.fn()
    .mockResolvedValueOnce(new Response("unavailable", { status: 503, statusText: "Service Unavailable" }))
    .mockResolvedValueOnce(Response.json({ error: "busy" }, { status: 503, statusText: "Service Unavailable" }));
  vi.stubGlobal("fetch", fetch);
  for (const detail of ["503 Service Unavailable", "busy"]) {
    const stream = core.streamProxy(model, { messages: [] }, { ...options, proxyUrl: options.proxyUrl + "/path/" });
    expect((await stream.result()).errorMessage).toBe("Proxy error: " + detail);
  }
  expect(fetch.mock.calls[0][0]).toBe(options.proxyUrl + "/path//api/stream");
});

it("keeps credentials and untrusted response phrases out of Kotlin status diagnostics", async () => {
  for (const statusText of ["Denied " + options.authToken, "Bearer opaque", "Private=opaque", "Z".repeat(100)]) {
    vi.stubGlobal("fetch", async () => new Response("invalid", { status: 403, statusText }));
    const answer = await kotlin.streamProxy(model, { messages: [] }, options).result();
    expect(answer.errorMessage).toBe("Proxy error: 403");
  }
});

contract("a pushed terminal goes to the oldest waiter and end releases the rest", async core => {
  const run = open(core);
  const other = run.stream[Symbol.asyncIterator]();
  const first = run.reader.next();
  const second = other.next();
  const answer = assistant();
  run.stream.push({ ...done, message: answer });
  expect((await first).value.message).toBe(answer);
  expect(await run.stream.result()).toBe(answer);
  expect(await Promise.race([second, Promise.resolve("pending")])).toBe("pending");
  run.stream.end();
  run.close();
  expect((await second).done).toBe(true);
});

const user = { role: "user", content: "local", timestamp: 1 };
const config = { model, convertToLlm: messages => messages };

contract("agentLoop and agentLoopContinue settle with the array in their agent_end event", async core => {
  const reply = () => {
    const message = assistant();
    return {
      async *[Symbol.asyncIterator]() { yield { ...done, message }; },
      async result() { return message; },
    };
  };
  for (const stream of [
    core.agentLoop([user], { messages: [], tools: [] }, config, undefined, reply),
    core.agentLoopContinue({ messages: [user], tools: [] }, config, undefined, reply),
  ]) {
    const answer = await stream.result();
    stream.push({ type: "turn_start" });
    stream.end([]);
    const events = [];
    for await (const event of stream) events.push(event);
    expect(events.at(-1).type).toBe("agent_end");
    expect(events.at(-1).messages).toBe(answer);
    expect(await stream.result()).toBe(answer);
  }
});

it("propagates Kotlin host failures to iteration and result after already queued events", async () => {
  const stream = kotlin.agentLoop([user], { messages: [], tools: [] }, config, undefined,
    () => { throw new Error("host failed"); });
  const seen = [];
  const collect = async () => { for await (const event of stream) seen.push(event.type); };
  await expect(stream.result()).rejects.toThrow("host failed");
  await expect(collect()).rejects.toThrow("host failed");
  expect(seen[0]).toBe("agent_start");
});
