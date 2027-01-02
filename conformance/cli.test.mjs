import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, mkdir, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const executable = fileURLToPath(new URL("../cli/build/install/autodev3/bin/autodev3", import.meta.url));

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
  const route = { AUTODEV3_BASE_URL: "https://example.invalid/v1", AUTODEV3_MODEL: "fixture" };
  const invalid = await run(["check"], { ...route, AUTODEV3_API: "unsupported", AUTODEV3_API_KEY: "secret" });
  assert.equal(invalid.status, 2);
  assert.match(invalid.err, /AUTODEV3_API/);
  assert.doesNotMatch(invalid.err, /secret/);
  for (const protocol of ["pi-messages", "mistral-conversations", "openai-codex-responses"]) {
    assert(help.out.includes(protocol));
    const missing = await run(["acp"], { ...route, AUTODEV3_API: protocol });
    assert.equal(missing.status, 2);
    assert.match(missing.err, /AUTODEV3_API_KEY/);
  }
  assert.equal((await run(["--session", "--allow-write"])).status, 2);
});

async function captureModel(t, reply = () => ({ content: "ok" })) {
  const sent = [];
  const server = createServer(async (request, response) => {
    let body = "";
    for await (const chunk of request) body += chunk;
    sent.push({ body: JSON.parse(body), headers: request.headers });
    response.writeHead(200, { "content-type": "text/event-stream" });
    const delta = reply(sent.at(-1).body);
    const choices = [{ delta, finish_reason: delta.tool_calls ? "tool_calls" : "stop" }];
    response.end("data: " + JSON.stringify({ choices }) + "\n\ndata: [DONE]\n\n");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  return { server, sent };
}

test("project context is opt-in and the model only sees files inside the authorized workspace", async t => {
  const root = await mkdtemp(join(tmpdir(), "autodev3-context-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const project = join(root, "project");
  const config = join(project, ".autodev3");
  await mkdir(config, { recursive: true });
  await writeFile(join(root, "AGENTS.md"), "outside-parent");
  await writeFile(join(project, "CLAUDE.md"), "claude-fallback");
  await writeFile(join(project, "AGENTS.md"), "workspace-default");
  await writeFile(join(project, "AGENTS.override.md"), "workspace-override");
  await writeFile(join(config, "APPEND_SYSTEM.md"), "append-local");
  await symlink(join(root, "AGENTS.md"), join(config, "SYSTEM.md"));
  const { server, sent } = await captureModel(t);
  const env = { AUTODEV3_MODEL: "local", AUTODEV3_BASE_URL: "http://127.0.0.1:" + server.address().port + "/v1" };
  const args = ["--workspace", project, "--state-dir", join(root, "sessions")];
  const conflict = await run([...args, "--project-context", "--no-resources", "hello"], env);
  assert.equal(conflict.status, 2);
  assert.equal(sent.length, 0);
  for (const flags of [[], ["--project-context"]]) {
    const result = await run([...args, ...flags, "hello"], env);
    assert.equal(result.status, 0, result.err);
  }
  assert.equal(sent.length, 2);
  const [plain, trusted] = sent.map(({ body }) => JSON.stringify(body.messages));
  assert.doesNotMatch(plain, /workspace-override|workspace-default|claude-fallback|outside-parent|append-local/);
  assert.match(trusted, /workspace-override/);
  assert.match(trusted, /append-local/);
  assert.doesNotMatch(trusted, /workspace-default|claude-fallback|outside-parent/);
});

test("CLI and ACP only load an explicit model file and never fall back to process credentials", async t => {
  const root = await mkdtemp(join(tmpdir(), "autodev3-model-env-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const project = join(root, "project");
  await mkdir(project);
  const config = join(project, ".env");
  await writeFile(config, "AUTODEV3_MODEL=deepseek-flash\nAUTODEV3_BASE_URL=https://api.deepseek.com\nDEEPSEEK_API_KEY=\n");
  const rejected = await run(["acp", "--workspace", project, "--env-file", config], { AUTODEV3_API_KEY: "ambient" });
  assert.equal(rejected.status, 2);
  assert.match(rejected.err, /DEEPSEEK_API_KEY/);
  assert.doesNotMatch(rejected.err, /ambient/);
  const { server, sent } = await captureModel(t);
  await writeFile(config, "AUTODEV3_MODEL=local\nAUTODEV3_BASE_URL=http://127.0.0.1:" + server.address().port +
    "/v1\nDEEPSEEK_API_KEY=fixture-secret\n");
  const flags = ["--workspace", project, "--state-dir", join(root, "sessions")];
  assert.equal((await run([...flags, "hello"])).status, 2);
  const result = await run([...flags, "--env-file", config, "hello"], { AUTODEV3_API_KEY: "ambient" });
  assert.equal(result.status, 0, result.err);
  assert.equal(sent.length, 1);
  assert.equal(sent[0].body.model, "local");
  assert.equal(sent[0].headers.authorization, undefined);
  assert.doesNotMatch(JSON.stringify([result, sent]), /ambient|fixture-secret/);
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
  const updates = events.filter(event => event.type === "message_update");
  assert.ok(updates.length);
  assert.ok(updates.every(({ message, assistantMessageEvent }) => !message && !("partial" in assistantMessageEvent)));
  const starts = updates.map(event => event.assistantMessageEvent).filter(frame => frame.type === "toolcall_start");
  assert.deepEqual(starts.map(frame => frame.toolName), ["read", "edit"]);
  assert.ok(starts.every(frame => typeof frame.id === "string" && frame.id));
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

test("harness evolve limits tools to isolated rollouts and selects an existing anonymous result", async t => {
  const root = await mkdtemp(join(tmpdir(), "autodev-evolve-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const tasks = join(root, "tasks.json"), output = join(root, "out");
  await writeFile(tasks, JSON.stringify([
    { name: "demo", domain: "code", prompt: "调整内容", source: { "a.txt": "original" } },
  ]));
  let executions = 0, blind;
  const { server, sent } = await captureModel(t, body => {
    const last = body.messages.at(-1);
    if (body.tools?.length) {
      if (last.role === "tool") return { content: "已写入" };
      const content = "revision-" + ++executions;
      return { tool_calls: [call("change", "write", { path: "a.txt", content })] };
    }
    const data = JSON.parse(last.content);
    if (data.deliverables) {
      blind = data;
      return { content: '{"choice":"A"}' };
    }
    if (data.chosen) return { content: "{}" };
    return { content: '{"patch":{},"reason":"保留","evidence":[]}' };
  });
  const result = await run([
    "harness", "evolve", "--tasks", tasks, "--output", output, "--k", "2", "--mode", "sequential",
  ], { AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: "http://127.0.0.1:" + server.address().port + "/v1" });
  assert.equal(result.status, 0, result.err);
  assert.equal(executions, 8);
  assert.equal(sent.length, 24);
  assert.deepEqual(Object.keys(blind).sort(), ["deliverables", "source", "task"]);
  assert.deepEqual(Object.keys(blind.deliverables).sort(), ["A", "B"]);
  for (const { body } of sent) {
    assert.ok(!body.tools?.some(tool => tool.function.name === "bash"));
  }
  const home = join(output, "tasks", "demo");
  const adopted = JSON.parse(await readFile(join(home, "delivery.json"), "utf8"));
  assert.match(adopted.execution, /^c[12]$/);
  assert.equal(await readFile(join(home, adopted.execution, "deliverable.txt"), "utf8"), blind.deliverables.A);
  assert.equal(await readFile(join(home, "source", "a.txt"), "utf8"), "original");
});
