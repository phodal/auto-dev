import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdir, mkdtemp, readdir, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Readable, Writable } from "node:stream";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { isDeepStrictEqual } from "node:util";
import { client, ndJsonStream, PROTOCOL_VERSION } from "@agentclientprotocol/sdk";

const executable = fileURLToPath(new URL("../cli/build/install/autodev3/bin/autodev3", import.meta.url));
const tool = (id, name, args) => ({ tool_calls: [
  { id, index: 0, type: "function", function: { name, arguments: JSON.stringify(args) } },
] });
const lines = text => text.trim().split("\n").map(line => JSON.parse(line));

test("CLI to ACP to read-only CLI resumes the same branch without inheriting approval", async t => {
  const tmp = await mkdtemp(join(tmpdir(), "autodev3-cli-acp-"));
  const root = join(tmp, "repo"), state = join(tmp, "state"), sessionId = randomUUID();
  const note = join(root, "note"), dir = join(state, sessionId);
  const stored = name => readFile(join(dir, name), "utf8");
  const before = randomUUID(), after = randomUUID();
  const edit = { path: "note", edits: [{ oldText: before, newText: after }] };
  const replies = [
    tool("inspect", "read", { path: "note" }), { content: "inspected" },
    tool("change", "edit", edit), tool("deny", "write", { path: "note", content: "rejected" }), { content: "edited" },
    tool("retry", "write", { path: "note", content: "forbidden" }),
    tool("verify", "read", { path: "note" }), { content: "verified" },
  ];
  const requests = [], children = new Map();
  const server = createServer(async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    const delta = replies[requests.length];
    requests.push(JSON.parse(Buffer.concat(parts)));
    if (!delta) return response.writeHead(400).end();
    const choice = { delta, finish_reason: delta.tool_calls ? "tool_calls" : "stop" };
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.write("data: " + JSON.stringify({ choices: [choice] }) + "\n\n");
    response.end("data: [DONE]\n\n");
  });
  t.after(async () => {
    const pending = [...children.values()];
    for (const child of children.keys()) child.kill();
    server.closeAllConnections();
    server.close();
    await Promise.allSettled(pending);
    await rm(tmp, { recursive: true, force: true });
  });
  await mkdir(root);
  await writeFile(note, before + "\n");
  server.listen(0, "127.0.0.1");
  await once(server, "listening");

  const workspace = ["--workspace", root, "--state-dir", state];
  function start(args) {
    const child = spawn(executable, args, {
      cwd: root, timeout: 30_000,
      env: {
        PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, HOME: tmp, JAVA_OPTS: '-Duser.home="' + tmp + '"',
        AUTODEV3_MODEL: "fixture", AUTODEV3_API_KEY: "handoff-private-key",
        AUTODEV3_BASE_URL: "http://127.0.0.1:" + server.address().port + "/v1",
      },
    });
    const done = once(child, "close");
    children.set(child, done);
    child.on("close", () => children.delete(child));
    let err = "";
    child.stderr.setEncoding("utf8").on("data", part => { err += part; });
    return { child, async end() {
      child.stdin.end();
      assert.deepEqual(await done, [0, null], err);
      assert.doesNotMatch(err, /handoff-private-key/);
    } };
  }

  async function cli(prompt, answer) {
    const { child, end } = start([...workspace, "--session", sessionId, "--json", "--", prompt]);
    let out = "";
    child.stdout.setEncoding("utf8").on("data", part => { out += part; });
    await end();
    assert.doesNotMatch(out, /handoff-private-key/);
    const events = lines(out);
    assert.equal(events[0].type, "agent_start");
    assert.equal(events.at(-1).type, "agent_end");
    assert.equal(events.at(-1).messages.at(-1).content[0].text, answer);
    return events.filter(e => e.type === "tool_execution_end").map(e => [e.toolCallId, e.toolName, e.isError]);
  }

  assert.deepEqual(await cli("inspect note", "inspected"), [["inspect", "read", false]]);
  assert.equal(requests[1].messages.at(-1).content.trim(), before);
  const initial = await stored("session.jsonl");
  const binding = await stored("binding.json");
  assert.equal(JSON.parse(binding).workspace, await realpath(root));
  assert.equal(JSON.parse(binding).sessionId, sessionId);

  const { child, end } = start(["acp", ...workspace, "--allow-write"]);
  const updates = [], approvals = [];
  const agent = client()
    .onNotification("session/update", ({ params }) => updates.push(params))
    .onRequest("session/request_permission", async ({ params }) => {
      approvals.push({ ...params, prior: await readFile(note, "utf8") });
      const approved = params.sessionId === sessionId && approvals.length === 1 &&
        params.toolCall.title === "edit note" && isDeepStrictEqual(params.toolCall.rawInput, edit);
      const kind = approved ? "allow_once" : "reject_once";
      return { outcome: { outcome: "selected", optionId: params.options.find(o => o.kind === kind).optionId } };
    })
    .connect(ndJsonStream(Writable.toWeb(child.stdin), Readable.toWeb(child.stdout))).agent;
  const init = await agent.request("initialize", { protocolVersion: PROTOCOL_VERSION, clientCapabilities: {} });
  assert.equal(init.agentCapabilities.loadSession, true);
  assert.equal(init.agentInfo.name, "autodev3");
  assert.equal(init.agentInfo.title, "AutoDev 4");
  assert.match(init.agentInfo.version, /^4\./);
  await agent.request("session/load", { sessionId, cwd: root, mcpServers: [] });
  assert.equal(requests.length, 2);
  assert.equal(approvals.length, 0);
  assert.equal(await stored("session.jsonl"), initial);
  assert.equal(updates.find(x => x.update.sessionUpdate === "user_message_chunk").update.content.text, "inspect note");
  assert.equal(updates.find(x => x.update.sessionUpdate === "agent_message_chunk").update.content.text, "inspected");
  const calls = () => updates.map(x => x.update).filter(x => x.sessionUpdate.startsWith("tool_call"));
  assert.equal(calls()[0].title, "read note");
  assert.equal(calls()[1].rawOutput[0].text.trim(), before);

  const turn = await agent.request("session/prompt", { sessionId, prompt: [{ type: "text", text: "edit note" }] });
  assert.equal(turn.stopReason, "end_turn");
  assert(updates.every(x => x.sessionId === sessionId));
  assert.deepEqual(calls().map(x => x.status),
    ["in_progress", "completed", "in_progress", "completed", "in_progress", "failed"]);
  assert.deepEqual(approvals.map(x => x.sessionId), [sessionId, sessionId]);
  assert.deepEqual(approvals.map(x => x.toolCall.toolCallId), [calls()[2].toolCallId, calls()[4].toolCallId]);
  assert.deepEqual(approvals.map(x => x.prior), [before + "\n", after + "\n"]);
  assert.deepEqual(approvals[0].toolCall.rawInput, edit);
  assert.equal(approvals[1].toolCall.rawInput.content, "rejected");
  assert.equal(await readFile(note, "utf8"), after + "\n");
  await agent.request("session/close", { sessionId });
  await end();
  const edited = await stored("session.jsonl");
  assert(edited.startsWith(initial));

  assert.deepEqual(await cli("verify note", "verified"), [["retry", "write", true], ["verify", "read", false]]);
  assert.equal(requests.length, replies.length);
  const capabilities = request => request.tools.map(t => t.function.name).filter(n => ["edit", "write", "bash"].includes(n)).sort();
  assert.deepEqual(capabilities(requests[0]), []);
  assert.deepEqual(capabilities(requests[2]), ["edit", "write"]);
  assert.deepEqual(capabilities(requests[5]), []);
  assert.deepEqual(requests[5].messages.filter(m => m.role === "assistant" && m.content).map(m => m.content),
    ["inspected", "edited"]);
  assert.match(requests[6].messages.at(-1).content, /not found/i);
  assert.equal(requests[7].messages.at(-1).content.trim(), after);
  assert.equal(await readFile(note, "utf8"), after + "\n");
  const journal = await stored("session.jsonl");
  assert(journal.startsWith(edited));
  assert.equal(await stored("binding.json"), binding);
  const [header, ...entries] = lines(journal);
  assert.equal(header.id, sessionId);
  let parent = null;
  for (const entry of entries) {
    assert.equal(entry.parentId, parent);
    parent = entry.id;
  }
  const results = entries.map(e => e.message).filter(m => m?.role === "toolResult");
  assert.deepEqual(results.map(m => [m.toolCallId, m.isError]),
    [["inspect", false], ["change", false], ["deny", true], ["retry", true], ["verify", false]]);
  const files = await readdir(dir);
  const intents = files.filter(f => f.endsWith(".intent.json"));
  assert.equal(intents.length, 1);
  const intent = JSON.parse(await stored(intents[0]));
  assert.equal(intent.call, "change");
  assert.equal(intent.tool, "edit");
  const receipt = intents[0].replace(".intent.", ".result.");
  assert.deepEqual(files.filter(f => f.endsWith(".result.json")), [receipt]);
  const result = JSON.parse(await stored(receipt));
  assert.deepEqual(result.content, calls()[3].rawOutput);
  assert.deepEqual(result.details, results[1].details);
  assert(result.details.patch.includes("-" + before));
  assert(result.details.patch.includes("+" + after));
  assert.doesNotMatch(journal + binding + JSON.stringify({ updates, approvals, intent, result }), /handoff-private-key/);
});
