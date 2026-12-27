import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const executable = fileURLToPath(new URL("../host/build/install/autodev3/bin/autodev3", import.meta.url));

async function run(args, env = {}, input = "") {
  const child = spawn(executable, args, {
    env: { PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, ...env },
    timeout: 30_000,
  });
  let out = "", err = "";
  child.stdout.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr.setEncoding("utf8").on("data", part => { err += part; });
  child.stdin.end(input);
  const [status] = await once(child, "close");
  return { status, out, err };
}

function call(id, name, parameters) {
  return {
    index: 0, id, type: "function",
    function: { name, arguments: JSON.stringify(parameters) },
  };
}

test("the packaged CLI rejects incomplete configuration and unsafe credential endpoints", async () => {
  const help = await run(["--help"]);
  assert.equal(help.status, 0);
  assert.match(help.out, /--allow-shell/);
  assert.equal((await run(["missing configuration"])).status, 2);
  const bad = await run(["check"], { AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: "http://private:secret@example.invalid/v1" });
  assert.equal(bad.status, 2);
  assert.doesNotMatch(bad.err, /secret/);
  assert.equal((await run(["--session", "--allow-write"])).status, 2);
});

test("two real CLI processes share a journal and narrow their capabilities on reopening", async t => {
  const tmp = await mkdtemp(join(tmpdir(), "autodev3-cli-"));
  const root = join(tmp, "repo"), state = join(tmp, "state");
  t.after(() => rm(tmp, { recursive: true, force: true }));
  await mkdir(root);
  await writeFile(join(root, "note"), "before\n");
  const requests = [];
  const replies = [
    { tool_calls: [call("r1", "read", { path: "note" })] },
    { tool_calls: [call("e1", "edit", { path: "note", edits: [{ oldText: "before", newText: "after" }] })] },
    { content: "updated" },
    { tool_calls: [call("w1", "write", { path: "note", content: "not allowed" })] },
    { content: "read only" },
  ];
  const server = createServer(async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    const delta = replies[requests.length];
    requests.push({ url: request.url, auth: request.headers.authorization, body: JSON.parse(Buffer.concat(parts)) });
    if (!delta) return response.writeHead(500).end();
    const choice = { delta, finish_reason: delta.tool_calls ? "tool_calls" : "stop" };
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.write("data: " + JSON.stringify({ choices: [choice] }) + "\n\n");
    response.end("data: [DONE]\n\n");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());
  const env = {
    AUTODEV3_MODEL: "fixture", AUTODEV3_API_KEY: "test-value",
    AUTODEV3_BASE_URL: "http://127.0.0.1:" + server.address().port + "/v1",
  };
  const options = ["--workspace", root, "--state-dir", state, "--session", "demo"];
  const result = await run([...options, "--json", "--allow-write", "-"], env, "edit note");
  assert.equal(result.status, 0, result.err);
  const events = result.out.trim().split("\n").map(line => JSON.parse(line));
  assert.equal(events[0].type, "agent_start");
  assert.equal(events.at(-1).type, "agent_end");
  assert.equal(events.at(-1).messages.at(-1).content[0].text, "updated");
  assert.deepEqual(events.filter(e => e.type === "tool_execution_end").map(e => [e.toolName, e.isError]),
    [["read", false], ["edit", false]]);
  assert.equal(await readFile(join(root, "note"), "utf8"), "after\n");
  assert.equal(requests[1].body.messages.at(-1).content.trim(), "before");
  const again = await run([...options, "--", "check again"], env);
  assert.equal(again.status, 0, again.err);
  assert.equal(again.out, "read only\n");
  assert.equal(requests.length, 5);
  assert(requests.every(req => req.url === "/v1/chat/completions" && req.auth === "Bearer test-value"));
  assert(requests[3].body.messages.some(m => m.role === "assistant" && m.content === "updated"));
  assert(!requests[3].body.tools.some(tool => tool.function.name === "write"));
  assert.doesNotMatch(requests[3].body.messages[0].content, /- (write|edit|bash):/);
  assert.match(requests[4].body.messages.at(-1).content, /not found/i);
  assert.equal(await readFile(join(root, "note"), "utf8"), "after\n");
  const journal = await readFile(join(state, "demo", "session.jsonl"), "utf8");
  assert.doesNotMatch(journal + result.out + result.err + again.out + again.err, /test-value/);
});
