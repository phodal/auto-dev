import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { access, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Readable, Writable } from "node:stream";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { client, ndJsonStream, PROTOCOL_VERSION } from "@agentclientprotocol/sdk";

const executable = fileURLToPath(new URL("../cli/build/install/autodev3/bin/autodev3", import.meta.url));
const tool = (id, name, args) => ({ tool_calls: [
  { id, index: 0, type: "function", function: { name, arguments: JSON.stringify(args) } },
] });

async function fixture(t, respond) {
  const tmp = await mkdtemp(join(tmpdir(), "autodev3-acp-"));
  const root = join(tmp, "repo"), state = join(tmp, "state");
  await mkdir(root);
  const requests = [];
  const server = createServer(async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    const payload = JSON.parse(Buffer.concat(parts));
    requests.push(payload);
    const reply = respond(requests.length, response, payload);
    if (reply === undefined) return;
    response.writeHead(200, { "content-type": "text/event-stream" });
    const chunks = Array.isArray(reply) ? reply : [reply];
    for (const [index, delta] of chunks.entries()) {
      const finish_reason = index !== chunks.length - 1 ? null : delta.tool_calls ? "tool_calls" : "stop";
      response.write("data: " + JSON.stringify({ choices: [{ delta, finish_reason }] }) + "\n\n");
    }
    response.end("data: [DONE]\n\n");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const children = new Set();
  t.after(async () => {
    for (const child of children) child.kill();
    server.closeAllConnections();
    server.close();
    await rm(tmp, { recursive: true, force: true });
  });
  const start = async (args = [], approve = () => ({ outcome: "cancelled" })) => {
    const child = spawn(executable, ["acp", "--workspace", root, "--state-dir", state, ...args], {
      env: {
        PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME,
        AUTODEV3_MODEL: "fixture", AUTODEV3_API_KEY: "fixture-private-key",
        AUTODEV3_BASE_URL: "http://127.0.0.1:" + server.address().port + "/v1",
      },
      timeout: 30_000,
    });
    children.add(child);
    const done = once(child, "close");
    child.on("close", () => children.delete(child));
    const stream = ndJsonStream(Writable.toWeb(child.stdin), Readable.toWeb(child.stdout));
    let stdout = "", stderr = "";
    child.stdout.on("data", data => { stdout += data; });
    child.stderr.on("data", data => { stderr += data; });
    const updates = [], permissions = [];
    const connection = client()
      .onNotification("session/update", ({ params }) => updates.push(params))
      .onRequest("session/request_permission", async ({ params, signal }) => {
        permissions.push(params);
        return { outcome: await approve(params, signal) };
      })
      .connect(stream);
    const agent = connection.agent;
    const init = await agent.request("initialize", { protocolVersion: PROTOCOL_VERSION, clientCapabilities: {} });
    assert.equal(init.protocolVersion, 1);
    assert.equal(init.agentInfo.name, "autodev3");
    assert.equal(init.agentCapabilities.loadSession, true);
    assert.equal(init.agentCapabilities.promptCapabilities.image, false);
    return {
      agent, updates, permissions,
      newSession: () => agent.request("session/new", { cwd: root, mcpServers: [] }),
      load: sessionId => agent.request("session/load", { sessionId, cwd: root, mcpServers: [] }),
      prompt: (sessionId, text) => agent.request("session/prompt", { sessionId, prompt: [{ type: "text", text }] }),
      close: sessionId => agent.request("session/close", { sessionId }),
      async end() {
        child.stdin.end();
        assert.deepEqual(await done, [0, null], stderr);
        assert.doesNotMatch(stdout + stderr, /fixture-private-key/);
        for (const line of stdout.trim().split("\n")) assert.equal(JSON.parse(line).jsonrpc, "2.0");
      },
    };
  };
  return { root, state, start, requests, tmp };
}

const text = updates => updates.filter(({ update }) => update.sessionUpdate === "agent_message_chunk")
  .map(({ update }) => update.content.text).join("");

test("the standard ACP client streams updates and approves only the displayed edit, then reloads without side effects", async t => {
  const steps = [
    tool("one", "read", { path: "note" }),
    tool("two", "edit", { path: "note", edits: [{ oldText: "before", newText: "after" }] }),
    tool("three", "write", { path: "note", content: "denied" }),
    [{ content: "ed" }, { content: "ited" }],
    { content: "restored" },
  ];
  const { root, requests, start } = await fixture(t, n => steps[n - 1]);
  await writeFile(join(root, "note"), "before\n");
  const first = await start(["--allow-write"], ({ toolCall, options }) => {
    const kind = toolCall.title.startsWith("edit ") ? "allow_once" : "reject_once";
    return { outcome: "selected", optionId: options.find(option => option.kind === kind).optionId };
  });
  const { sessionId } = await first.newSession();
  assert.equal((await first.prompt(sessionId, "change the note")).stopReason, "end_turn");
  assert.equal(await readFile(join(root, "note"), "utf8"), "after\n");
  assert.equal(text(first.updates), "edited");
  assert.equal(first.permissions.length, 2);
  assert.equal(first.permissions[0].toolCall.rawInput.edits[0].oldText, "before");
  assert.equal(first.permissions[1].toolCall.rawInput.content, "denied");
  const tools = first.updates.map(x => x.update).filter(x => x.sessionUpdate.startsWith("tool_call"));
  assert.deepEqual(tools.map(x => x.status), ["in_progress", "completed", "in_progress", "completed", "in_progress", "failed"]);
  assert.equal(tools[2].toolCallId, first.permissions[0].toolCall.toolCallId);
  assert.equal(tools[4].toolCallId, first.permissions[1].toolCall.toolCallId);
  assert.equal(first.updates.every(update => update.sessionId === sessionId), true);
  assert.equal(requests[0].tools.some(item => item.function.name === "bash"), false);
  await first.close(sessionId);
  await first.end();

  await writeFile(join(root, "note"), "outside edit");
  const second = await start();
  await second.load(sessionId);
  assert.equal(text(second.updates), "edited");
  assert.equal(second.updates.find(x => x.update.sessionUpdate === "user_message_chunk").update.content.text, "change the note");
  assert.equal(second.updates.filter(x => x.update.sessionUpdate === "tool_call").length, 3);
  assert.equal(await readFile(join(root, "note"), "utf8"), "outside edit");
  assert.equal(requests.length, 4);
  assert.equal(second.permissions.length, 0);
  assert.equal((await second.prompt(sessionId, "carry on")).stopReason, "end_turn");
  assert.equal(requests[4].tools.some(item => item.function.name === "write"), false);
  assert.equal(text(second.updates), "editedrestored");
  await second.end();
});

test("ACP rejects workspace changes, forwarded MCP, invalid sessions and unsupported content before the model", async t => {
  const { start, requests, tmp, root, state } = await fixture(t, () => ({ content: "unexpected" }));
  const cli = await start();
  const open = params => cli.agent.request("session/new", { mcpServers: [], ...params });
  await assert.rejects(open({ cwd: tmp }));
  await assert.rejects(open({ cwd: "." }));
  await assert.rejects(open({ cwd: root, mcpServers: [{ name: "fake", command: "not-run", args: [], env: [] }] }));
  await assert.rejects(cli.load("../escape"));
  await assert.rejects(cli.load("missing"));
  await assert.rejects(access(join(state, "missing")));
  const { sessionId } = await cli.newSession();
  await assert.rejects(cli.agent.request("session/prompt", { sessionId, prompt: [{ type: "image", data: "YQ==", mimeType: "image/png" }] }));
  await assert.rejects(cli.load(sessionId));
  await cli.close(sessionId);
  await assert.rejects(cli.prompt(sessionId, "closed"));
  assert.equal(requests.length, 0);
  await cli.end();
});

test("ACP cancellation interrupts a live HTTP request and leaves the session ready for a new prompt", async t => {
  const started = Promise.withResolvers();
  const { start, requests } = await fixture(t, (n, response) => {
    if (n === 1) {
      response.writeHead(200, { "content-type": "text/event-stream" });
      response.write(": partial\n\n");
      started.resolve();
      return;
    }
    return { content: "recovered" };
  });
  const cli = await start();
  const { sessionId } = await cli.newSession();
  const pending = cli.prompt(sessionId, "wait");
  await started.promise;
  await cli.agent.notify("session/cancel", { sessionId });
  assert.equal((await pending).stopReason, "cancelled");
  assert.equal((await cli.prompt(sessionId, "continue")).stopReason, "end_turn");
  assert.equal(requests.length, 2);
  assert.equal(text(cli.updates), "recovered");
  await cli.end();
});

test("a cancelled permission cannot grant a write after the next attempt starts", async t => {
  const offered = Promise.withResolvers(), decided = Promise.withResolvers();
  const { root, start, requests } = await fixture(t, n => n === 1
    ? tool("a", "write", { path: "target", content: "stale" }) : { content: "next" });
  const cli = await start(["--allow-write"], params => {
    offered.resolve(params);
    return decided.promise;
  });
  const { sessionId } = await cli.newSession();
  const pending = cli.prompt(sessionId, "write a file");
  const permission = await offered.promise;
  await cli.agent.notify("session/cancel", { sessionId });
  assert.equal((await pending).stopReason, "cancelled");
  const next = cli.prompt(sessionId, "next prompt");
  decided.resolve({ outcome: "selected", optionId: permission.options.find(x => x.kind === "allow_once").optionId });
  assert.equal((await next).stopReason, "end_turn");
  await assert.rejects(access(join(root, "target")));
  assert.equal(requests.length, 2);
  assert.equal(text(cli.updates), "next");
  await cli.end();
});

test("closing a session interrupts a running prompt and releases its journal for the same client", async t => {
  const started = Promise.withResolvers();
  const { start } = await fixture(t, n => {
    if (n === 1) { started.resolve(); return; }
    return { content: "resumed" };
  });
  const cli = await start();
  const { sessionId } = await cli.newSession();
  const pending = cli.prompt(sessionId, "slow");
  await started.promise;
  await cli.close(sessionId);
  assert.equal((await pending).stopReason, "cancelled");
  await cli.load(sessionId);
  assert.equal((await cli.prompt(sessionId, "again")).stopReason, "end_turn");
  await cli.end();
});

test("an HTTP 503 after a tool waits for retry and never requests a second write", async t => {
  const { root, start, requests } = await fixture(t, (n, response) => {
    if (n === 1) return tool("a", "write", { path: "target", content: "saved" });
    if (n === 2) { response.writeHead(503).end(); return; }
    return { content: "retried" };
  });
  const cli = await start(["--allow-write"], () => ({ outcome: "selected", optionId: "allow_once" }));
  const { sessionId } = await cli.newSession();
  assert.equal((await cli.prompt(sessionId, "write once")).stopReason, "end_turn");
  assert.equal(cli.permissions.length, 1);
  assert.equal(text(cli.updates), "retried");
  assert.equal(requests.length, 3);
  assert.equal(await readFile(join(root, "target"), "utf8"), "saved");
  assert.deepEqual(requests[2].messages, requests[1].messages);
  await cli.end();
});
