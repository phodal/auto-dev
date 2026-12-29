import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import {
  createAgentSession, createReadTool, createEditTool, SessionManager, streamOpenAICompletions,
} from "../coding-agent/js/index.mjs";

async function listen(t, handler) {
  const server = createServer(handler);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  return {
    provider: "local", api: "openai-completions", id: "fixture", contextWindow: 4096,
    baseUrl: "http://127.0.0.1:" + server.address().port + "/v1",
  };
}

test("Node SDK streams HTTP, calls host tools, journals and reopens without Pi installed", { timeout: 15000 }, async t => {
  const temp = await mkdtemp(join(tmpdir(), "autodev3-js-"));
  t.after(() => rm(temp, { recursive: true, force: true }));
  const cwd = join(temp, "repo");
  await mkdir(cwd);
  await writeFile(join(cwd, "note"), "hello");
  const calls = [
    ["read", { path: "note" }],
    ["edit", { path: "note", edits: [{ oldText: "hello", newText: "changed" }] }],
  ];
  const sent = [];
  const model = await listen(t, async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    const index = sent.length;
    sent.push({ auth: request.headers.authorization, body: JSON.parse(Buffer.concat(parts)) });
    const call = calls[index];
    const delta = call ? { tool_calls: [{
      index: 0, id: "call" + index, type: "function",
      function: { name: call[0], arguments: JSON.stringify(call[1]) },
    }] } : { content: "ok" };
    response.writeHead(200, { "content-type": "text/event-stream" });
    const chunk = { choices: [{ delta, finish_reason: call ? "tool_calls" : "stop" }] };
    response.write("data: " + JSON.stringify(chunk) + "\r\n\r\n");
    response.end('data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2}}\n\ndata: [DONE]\n\n');
  });
  const sm = SessionManager.create(cwd, join(temp, "sessions"));
  const { session } = await createAgentSession({
    cwd, sessionManager: sm, model, tools: [createReadTool(cwd), createEditTool(cwd)],
    getApiKey: () => "test-fixture",
  });
  t.after(() => session.dispose());
  const events = [];
  session.subscribe(e => events.push(e));
  const preflight = [];
  assert.equal(await session.prompt("update note", { preflightResult: result => preflight.push(result) }), undefined);
  assert.deepEqual(preflight, ["started"]);
  assert.equal(events.at(-2).type, "agent_end");
  assert.deepEqual(events.at(-1), { type: "agent_settled", aborted: false });
  assert.equal(session.messages.at(-1).content[0]?.text, "ok", session.messages.at(-1).errorMessage);
  assert.equal(sent.length, 3);
  assert(sent.every(s => s.auth === "Bearer test-fixture"));
  assert.equal(sent[1].body.messages.at(-1).content, "hello");
  assert.equal(await readFile(join(cwd, "note"), "utf8"), "changed");
  assert.deepEqual(events.filter(e => e.type === "tool_execution_end").map(e => e.isError), [false, false]);
  assert(events.some(e => e.assistantMessageEvent?.delta === "ok"));
  assert.equal(session.getSessionStats().tokens.total, 36);
  assert.doesNotMatch(await readFile(sm.getSessionFile(), "utf8"), /test-fixture/);
  const restored = SessionManager.open(sm.getSessionFile());
  assert.equal(restored.getSessionId(), session.sessionId);
  assert.equal(restored.buildSessionContext().messages.at(-1).content[0].text, "ok");
  assert.equal(sent.length, 3);
});

test("an abort releases a stalled HTTP response and settles result and iterator", { timeout: 10000 }, async t => {
  const model = await listen(t, (_, response) => {
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.write('data: {"choices":[{"delta":{"content":"partial"}}]}\n\n');
  });
  const controller = new AbortController();
  const stream = streamOpenAICompletions(model, { messages: [] }, { signal: controller.signal });
  const observed = [];
  for await (const event of stream) {
    observed.push(event.type);
    if (event.type === "text_delta") controller.abort();
  }
  assert.deepEqual(observed, ["start", "text_start", "text_delta", "error"]);
  assert.equal((await stream.result()).stopReason, "aborted");
});

for (const hook of ["emitInput", "emitBeforeAgentStart"]) {
  test("abort withdraws a pending " + hook + " without delivering a stale prompt", { timeout: 5000 }, async t => {
    const entered = Promise.withResolvers(), release = Promise.withResolvers();
    const extensionRunner = {
      [hook]() {
        entered.resolve();
        return release.promise;
      },
    };
    const prompts = [];
    const model = await listen(t, async (request, response) => {
      const data = [];
      for await (const part of request) data.push(part);
      prompts.push(JSON.parse(Buffer.concat(data)).messages);
      response.writeHead(200, { "content-type": "text/event-stream" });
      response.end('data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
    });
    const { session } = await createAgentSession({ model, extensionRunner });
    t.after(() => session.dispose());
    const verdict = [];
    const pending = session.promptWithResult("stale", { preflightResult: result => verdict.push(result) });
    await entered.promise;
    assert.equal(session.isIdle, false);
    let idle = false;
    const waiting = session.waitForIdle().then(() => { idle = true; });
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(idle, false);
    await session.abort();
    await waiting;
    assert.equal(session.isIdle, true);
    assert.equal(await pending, "handled");
    assert.deepEqual(verdict, ["handled"]);
    assert.equal(prompts.length, 0);
    if (hook === "emitBeforeAgentStart") {
      assert.equal(session.messages.at(-1).stopReason, "aborted");
    } else {
      assert.equal(session.messages.length, 0);
    }
    delete extensionRunner[hook];
    release.resolve({ action: "transform", text: "late" });
    await session.prompt("next");
    assert.equal(prompts.length, 1);
    assert.deepEqual(prompts[0].filter(item => item.role === "user").map(item => item.content), ["next"]);
  });
}
