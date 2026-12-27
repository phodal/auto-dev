import assert from "node:assert/strict";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { mkdir, mkdtemp, readFile, readdir, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { Readable, Writable } from "node:stream";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";
import { isDeepStrictEqual } from "node:util";
import { client, ndJsonStream, PROTOCOL_VERSION } from "@agentclientprotocol/sdk";

const dist = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const cli = join(dist, "bin", "autodev3");
const logs = fileURLToPath(new URL("../../build/pi-logs/", import.meta.url));
const lines = text => text.trim().split("\n").filter(Boolean).map(line => JSON.parse(line));
const read = path => readFile(path, "utf8");

// Compile against the installed host SPI. Keep observer output outside the tool's workspace.
const source = String.raw`
import cc.unitmesh.autodev.host.Effect;
import cc.unitmesh.autodev.host.jvm.plugins.*;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.CompletableFuture;

public final class Recorder implements JavaExtension {
    public String id() { return "recorder"; }
    public String version() { return "1"; }

    private static void append(Path path, String line) {
        try {
            Files.writeString(path, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void activate(JavaExtensionApi api) {
        Path root = Path.of(api.getBinding().getWorkspace());
        Path trace = root.resolveSibling("events");
        append(trace, "activate");
        api.onDispose(() -> append(trace, "dispose"));
        for (String type : new String[]{"tool_execution_start", "tool_execution_update", "tool_execution_end"})
            api.on(type, event -> append(trace, event));
        api.registerTool("record_entry", "Append an entry",
            "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},\"required\":[\"value\"]}",
            Effect.WRITE, call -> {
                call.update(JavaToolCall.text("Appending " + call.getId()));
                append(root.resolve("entries"), call.getArgumentsJson());
                return CompletableFuture.completedFuture(JavaToolCall.text("Saved " + call.getArgumentsJson()));
            });
    }
}
`;

let tmp;
function environment(home) {
  return {
    PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, HOME: home, TMPDIR: home,
    JAVA_OPTS: `-Duser.home="${home}" -Djava.io.tmpdir="${home}"`,
  };
}

before(async () => {
  await mkdir(logs, { recursive: true });
  tmp = await mkdtemp(join(logs, "plugins-acp-"));
  const services = join(tmp, "classes", "META-INF", "services");
  await mkdir(services, { recursive: true });
  await writeFile(join(services, "cc.unitmesh.autodev.host.jvm.plugins.JavaExtension"), "Recorder\n");
  await writeFile(join(tmp, "Recorder.java"), source);
  const options = { cwd: tmp, env: environment(tmp), timeout: 30_000 };
  execFileSync("javac", ["-proc:none", "-cp", join(dist, "lib", "*"), "-d", "classes", "Recorder.java"], options);
  execFileSync("jar", ["cf", "recorder.jar", "-C", "classes", "."], options);
  await writeFile(join(tmp, "plugins.json"), JSON.stringify({ plugins: [
    { id: "recorder", jar: "recorder.jar", tools: { record_entry: "write" }, observeEvents: true },
  ] }));
});
after(async () => { if (tmp) await rm(tmp, { recursive: true, force: true }); });

async function open(t, { port = 1, allowOnce, checkGrant = false }) {
  const home = await mkdtemp(join(tmp, "client-"));
  const root = join(home, "repo"), state = join(home, "state"), events = join(home, "events");
  await mkdir(root);
  const entries = join(root, "entries");
  await writeFile(entries, "");
  const args = ["acp", "--workspace", root, "--state-dir", state, "--no-resources", "--plugins", join(tmp, "plugins.json")];
  const options = {
    cwd: root, timeout: 30_000,
    env: { ...environment(home), AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: `http://127.0.0.1:${port}/v1` },
  };
  if (checkGrant) {
    const denied = spawnSync(cli, args, { ...options, input: "", encoding: "utf8" });
    assert.equal(denied.status, 2, denied.error?.message ?? denied.stderr);
    await assert.rejects(read(events), { code: "ENOENT" });
  }

  const child = spawn(cli, [...args, "--allow-write"], options);
  const done = once(child, "close");
  t.after(async () => { child.kill(); await done; });
  let err = "";
  child.stderr.setEncoding("utf8").on("data", chunk => { err += chunk; });
  const updates = [], permissions = [];
  const { agent } = client()
    .onNotification("session/update", ({ params }) => updates.push(params))
    .onRequest("session/request_permission", async ({ params }) => {
      const start = updates.at(-1)?.update;
      permissions.push({ ...params, start, before: lines(await read(entries)) });
      const approved = permissions.length === 1 && allowOnce && params.sessionId === sessionId &&
        params.toolCall.title === "record_entry" && isDeepStrictEqual(params.toolCall.rawInput, allowOnce);
      const kind = approved ? "allow_once" : "reject_once";
      return { outcome: { outcome: "selected", optionId: params.options.find(o => o.kind === kind).optionId } };
    })
    .connect(ndJsonStream(Writable.toWeb(child.stdin), Readable.toWeb(child.stdout)));
  await agent.request("initialize", { protocolVersion: PROTOCOL_VERSION, clientCapabilities: {} });
  const { sessionId } = await agent.request("session/new", { cwd: root, mcpServers: [] });
  assert.equal(await read(events), "activate\n");
  const prompt = () => agent.request("session/prompt", { sessionId, prompt: [{ type: "text", text: "record entries" }] });
  return {
    updates, permissions, sessionId, entries, dir: join(state, sessionId), prompt,
    async close() {
      await agent.request("session/close", { sessionId });
      const trace = await read(events);
      assert(trace.endsWith("dispose\n"));
      await assert.rejects(prompt());
      child.stdin.end();
      assert.deepEqual(await done, [0, null], err);
      assert.equal(await read(events), trace);
      return lines(trace.slice("activate\n".length, -"dispose\n".length));
    },
  };
}

test("a write plugin requires the launcher grant and is disposed at ACP session close", async t => {
  const session = await open(t, { checkGrant: true });
  assert.deepEqual(await session.close(), []);
  assert.deepEqual(session.permissions, []);
});

test("ACP allow_once and reject_once gate a JAR tool and preserve Pi events and results", async t => {
  const calls = [{ id: "first", args: { value: 'save "this"' } }, { id: "second", args: { value: "refused" } }];
  const requests = [];
  const server = createServer(async (request, response) => {
    const body = [];
    for await (const part of request) body.push(part);
    const index = requests.push(JSON.parse(Buffer.concat(body))) - 1;
    if (index > calls.length) return response.writeHead(400).end();
    const call = calls[index];
    const delta = call ? { tool_calls: [{
      index: 0, id: call.id, type: "function", function: { name: "record_entry", arguments: JSON.stringify(call.args) },
    }] } : { content: "finished" };
    const choice = { delta, finish_reason: call ? "tool_calls" : "stop" };
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.end("data: " + JSON.stringify({ choices: [choice] }) + "\n\ndata: [DONE]\n\n");
  });
  t.after(() => { server.closeAllConnections(); server.close(); });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");

  const session = await open(t, { port: server.address().port, allowOnce: calls[0].args });
  const { sessionId, entries, permissions, updates, dir } = session;
  assert.equal((await session.prompt()).stopReason, "end_turn");
  const events = await session.close();
  assert.equal(requests.length, 3);
  assert(requests[0].tools.some(t => t.function.name === "record_entry"));
  assert.deepEqual(permissions.map(p => p.before), [[], [calls[0].args]]);
  assert.deepEqual(lines(await read(entries)), [calls[0].args]);
  assert(updates.every(u => u.sessionId === sessionId));
  const tools = updates.map(u => u.update).filter(u => u.sessionUpdate.startsWith("tool_call"));
  assert.deepEqual(tools.map(u => u.status), ["in_progress", "in_progress", "completed", "in_progress", "failed"]);
  const [start, progress, saved, retry, denied] = tools;
  assert.notEqual(start.toolCallId, retry.toolCallId);
  assert.equal(progress.toolCallId, start.toolCallId);
  assert.equal(progress.content[0].content.text, "Appending first");
  assert.deepEqual(saved.rawOutput, [{ type: "text", text: "Saved " + JSON.stringify(calls[0].args) }]);
  assert(denied.rawOutput[0].text.trim());
  const answer = updates.filter(u => u.update.sessionUpdate === "agent_message_chunk");
  assert.equal(answer.map(u => u.update.content.text).join(""), "finished");

  // Pi uses provider call IDs. ACP assigns local IDs and adds a pending permission request.
  assert.deepEqual(events.map(e => [e.type, e.toolCallId]), [
    ["tool_execution_start", "first"], ["tool_execution_update", "first"], ["tool_execution_end", "first"],
    ["tool_execution_start", "second"], ["tool_execution_end", "second"],
  ]);
  assert(events.every(e => e.toolName === "record_entry"));
  assert.deepEqual(events[1].args, calls[0].args);
  assert.equal(events[1].partialResult.content[0].text, progress.content[0].content.text);
  const journal = lines(await read(join(dir, "session.jsonl")));
  const results = journal.map(e => e.message).filter(m => m?.role === "toolResult");
  assert.equal(results.length, 2);
  for (const [i, { id, args }] of calls.entries()) {
    const begin = [start, retry][i], end = [saved, denied][i], permission = permissions[i];
    assert.equal(begin.sessionUpdate, "tool_call");
    assert.equal(begin.title, "record_entry");
    assert.deepEqual(begin.rawInput, args);
    assert.equal(permission.start, begin);
    assert.equal(permission.sessionId, sessionId);
    assert.deepEqual(permission.options.map(o => o.kind).sort(), ["allow_once", "reject_once"]);
    assert.equal(permission.toolCall.title, begin.title);
    assert.equal(permission.toolCall.status, "pending");
    assert.equal(permission.toolCall.toolCallId, begin.toolCallId);
    assert.deepEqual(permission.toolCall.rawInput, args);
    assert.equal(end.sessionUpdate, "tool_call_update");
    assert.equal(end.toolCallId, begin.toolCallId);
    const [opened, closed] = events.filter(e => e.toolCallId === id && e.type !== "tool_execution_update");
    assert.deepEqual(opened.args, args);
    assert.equal(closed.isError, i === 1);
    assert.deepEqual(closed.result.content, end.rawOutput);
    assert.equal(results[i].toolCallId, id);
    assert.equal(results[i].isError, closed.isError);
    assert.deepEqual(results[i].content, end.rawOutput);
    const message = requests[i + 1].messages.at(-1);
    assert.equal(message.role, "tool");
    assert.equal(message.tool_call_id, id);
    assert.equal(message.content, end.rawOutput[0].text);
  }
  const files = await readdir(dir);
  const intents = files.filter(f => f.endsWith(".intent.json"));
  assert.equal(intents.length, 1);
  assert.equal(JSON.parse(await read(join(dir, intents[0]))).call, calls[0].id);
  const receipt = intents[0].replace(".intent.", ".result.");
  assert.deepEqual(files.filter(f => f.endsWith(".result.json")), [receipt]);
  assert.deepEqual(JSON.parse(await read(join(dir, receipt))).content, saved.rawOutput);
});
