import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdir, mkdtemp, readdir, readFile, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const executable = fileURLToPath(new URL("../cli/build/install/autodev3/bin/autodev3", import.meta.url));
const logs = fileURLToPath(new URL("../../build/pi-logs/", import.meta.url));
const lines = text => text.trim().split("\n").map(line => JSON.parse(line));
const append = "printf x >> effects";
const command = append + " && printf recorded";

function bash(id, command) {
  return { tool_calls: [{
    index: 0, id, type: "function", function: { name: "bash", arguments: JSON.stringify({ command }) },
  }] };
}

function stream(delta, finish = delta.tool_calls ? "tool_calls" : "stop") {
  return response => {
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.write("data: " + JSON.stringify({ choices: [{ delta, finish_reason: finish }] }) + "\n\n");
    // A clean HTTP EOF can still truncate the SSE conversation.
    response.end(finish === null ? "" : "data: [DONE]\n\n");
  };
}

async function fixture(t) {
  await mkdir(logs, { recursive: true });
  const tmp = await mkdtemp(join(logs, "cli-recovery-"));
  const root = join(tmp, "repo"), state = join(tmp, "state"), session = randomUUID();
  const directory = join(state, session);
  const children = new Map(), replies = [], requests = [];
  const barrier = Promise.withResolvers();
  const failures = [];
  let effectSeen = false;
  const server = createServer(async (request, response) => {
    try {
      if (request.method === "GET" && request.url === "/effect") {
        assert.equal(effectSeen, false, "The interrupted shell command ran again");
        effectSeen = true;
        barrier.resolve(response);
        return;
      }
      assert.equal(request.method, "POST");
      assert.equal(request.url, "/v1/chat/completions");
      const parts = [];
      for await (const part of request) parts.push(part);
      const body = JSON.parse(Buffer.concat(parts));
      assert.equal(body.stream, true);
      requests.push(body);
      const reply = replies.shift();
      assert.ok(reply, "Unexpected model request " + requests.length);
      reply(response);
    } catch (error) {
      failures.push(error);
      response.writeHead(400).end();
    }
  });
  t.after(async () => {
    const pending = [...children.values()];
    for (const child of children.keys()) child.kill("SIGKILL");
    server.close();
    server.closeAllConnections();
    await Promise.allSettled(pending);
    await rm(tmp, { recursive: true, force: true });
    if (failures.length) throw failures[0];
  });
  await mkdir(root);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const url = "http://127.0.0.1:" + server.address().port;

  function start(prompt) {
    const child = spawn(executable, [
      "--workspace", root, "--state-dir", state, "--session", session,
      "--no-resources", "--allow-shell", "--json", "--", prompt,
    ], {
      cwd: root, stdio: ["ignore", "pipe", "pipe"], timeout: 30_000, killSignal: "SIGKILL",
      env: {
        PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, HOME: tmp, TMPDIR: tmp,
        JAVA_OPTS: '-Duser.home="' + tmp + '" -Djava.io.tmpdir="' + tmp + '"',
        AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: url + "/v1",
      },
    });
    let out = "", err = "";
    child.stdout.setEncoding("utf8").on("data", part => { out += part; });
    child.stderr.setEncoding("utf8").on("data", part => { err += part; });
    const done = once(child, "close");
    children.set(child, done);
    child.once("close", () => children.delete(child));
    return {
      async waitForBarrier() {
        return Promise.race([barrier.promise, done.then(status => {
          assert.fail("CLI exited before the interruption point " + status + "\n" + err + out);
        })]);
      },
      async interrupt() {
        assert.ok(child.kill("SIGKILL"));
        assert.deepEqual(await done, [null, "SIGKILL"], err);
      },
      async blocked() {
        assert.deepEqual(await done, [1, null], err);
        assert.match(err, /Session already has an active writer/);
        assert.equal(out, "");
      },
      async success(answer) {
        assert.deepEqual(await done, [0, null], err);
        const events = lines(out);
        assert.equal(events.at(-1).type, "agent_end");
        assert.equal(events.at(-1).messages.at(-1).content[0].text, answer);
        return events;
      },
    };
  }

  const stored = name => readFile(join(directory, name), "utf8");
  async function receipts() {
    const files = (await readdir(directory)).filter(name => /\.(intent|result)\.json$/.test(name)).sort();
    return Object.fromEntries(await Promise.all(files.map(async name => [name, await stored(name)])));
  }
  return {
    start, url, requests, replies, hold: barrier.resolve, receipts,
    journal: () => stored("session.jsonl"),
    effects: () => readFile(join(root, "effects"), "utf8"),
  };
}

function checkReceipts(files, id, completed) {
  const names = Object.keys(files);
  assert.equal(names.length, completed ? 2 : 1);
  assert.match(names[0], /\.intent\.json$/);
  const intent = JSON.parse(files[names[0]]);
  assert.equal(intent.call, id);
  assert.equal(intent.tool, "bash");
  assert.ok(intent.attempt);
  if (completed) {
    assert.equal(names[1], names[0].replace(".intent.", ".result."));
    assert.equal(JSON.parse(files[names[1]]).content[0].text, "recorded");
  }
}

function history(request) {
  return request.messages.filter(m => m.role !== "system").map(m => {
    if (m.tool_calls) return [m.role, ...m.tool_calls.map(call => call.id)];
    if (m.role === "tool") return [m.role, m.tool_call_id, m.content];
    return [m.role, m.content];
  });
}

test("SSE EOF after a completed tool retries only the assistant request", async t => {
  const f = await fixture(t);
  const id = randomUUID();
  const incomplete = randomUUID();
  f.replies.push(stream(bash(id, command)), stream(bash(incomplete, append), null), stream({ content: "done" }));
  const events = await f.start("append once").success("done");
  assert.equal(f.requests.length, 3);
  assert.deepEqual(history(f.requests[1]), [
    ["user", "append once"], ["assistant", id], ["tool", id, "recorded"],
  ]);
  assert.deepEqual(f.requests[2].messages, f.requests[1].messages);
  assert.deepEqual(events.filter(e => e.type === "tool_execution_start").map(e => e.toolCallId), [id]);
  const entries = lines(await f.journal());
  const failed = entries.filter(e => e.message?.stopReason === "error");
  assert.equal(failed.length, 1);
  assert.match(failed[0].message.errorMessage, /ended without finish_reason/);
  assert.ok(failed[0].message.content.some(block => block.type === "toolCall" && block.id === incomplete));
  assert.ok(entries.some(e => e.type === "context_edit" && e.targetId === failed[0].id && e.replacement === null));
  assert.equal(entries.filter(e => e.message?.role === "toolResult").length, 1);
  checkReceipts(await f.receipts(), id, true);
  assert.equal(await f.effects(), "x");
});

test("redelivery in one attempt reuses the receipt and rejects changed arguments", async t => {
  const f = await fixture(t);
  const id = randomUUID();
  f.replies.push(
    stream(bash(id, command)), stream(bash(id, command)), stream(bash(id, append)), stream({ content: "done" }),
  );
  const events = await f.start("append once").success("done");
  const ends = events.filter(e => e.type === "tool_execution_end");
  assert.deepEqual(ends.map(e => [e.toolCallId, e.isError]), [[id, false], [id, false], [id, true]]);
  assert.deepEqual(ends[1].result, ends[0].result);
  assert.match(ends[2].result.content[0].text, /different arguments/);
  assert.equal(f.requests.length, 4);
  checkReceipts(await f.receipts(), id, true);
  assert.equal(await f.effects(), "x");
});

async function reopen(f, id, completed) {
  const saved = await f.journal(), files = await f.receipts();
  checkReceipts(files, id, completed);
  assert.equal(await f.effects(), "x");
  const before = lines(saved);
  const calls = before.filter(e => e.message?.role === "assistant").flatMap(e => e.message.content);
  assert.deepEqual(calls.map(block => [block.type, block.id, block.name]), [["toolCall", id, "bash"]]);
  const results = before.filter(e => e.message?.role === "toolResult");
  assert.deepEqual(results.map(e => e.message.toolCallId), completed ? [id] : []);
  const previous = f.requests.length;
  f.replies.push(stream({ content: "resumed" }));
  const events = await f.start("check history").success("resumed");
  assert.equal(f.requests.length, previous + 1);
  const request = f.requests.at(-1);
  assert.deepEqual(history(request), [
    ["user", "append once"], ["assistant", id],
    ["tool", id, completed ? "recorded" : "No result provided"], ["user", "check history"],
  ]);
  const [call] = request.messages.find(m => m.role === "assistant").tool_calls;
  assert.equal(call.function.name, "bash");
  assert.deepEqual(JSON.parse(call.function.arguments), calls[0].arguments);
  assert.ok(request.tools.some(tool => tool.function.name === "bash"));
  assert.ok(!events.some(e => e.type.startsWith("tool_execution_")));
  assert.equal(await f.effects(), "x");
  assert.deepEqual(await f.receipts(), files);
  const journal = await f.journal();
  assert.ok(journal.startsWith(saved + "\n"));
  const entries = lines(journal);
  for (let i = before.length; i < entries.length; i++) {
    assert.equal(entries[i].parentId, entries[i - 1].id);
  }
  assert.deepEqual(entries.filter(e => e.message?.role === "toolResult"), results);
  assert.equal(entries.at(-1).message.content[0].text, "resumed");
}

test("a live CLI owns the writer lock until killed after a durable tool result", async t => {
  const f = await fixture(t);
  const id = randomUUID();
  // The next POST proves the tool returned. Keep it unanswered while the writer owns the session.
  f.replies.push(stream(bash(id, command)), f.hold);
  const owner = f.start("append once");
  await owner.waitForBarrier();
  assert.deepEqual(history(f.requests[1]).at(-1), ["tool", id, "recorded"]);
  const saved = await f.journal(), files = await f.receipts();
  await f.start("competing prompt").blocked();
  assert.equal(f.requests.length, 2);
  assert.equal(await f.journal(), saved);
  assert.deepEqual(await f.receipts(), files);
  await owner.interrupt();
  await reopen(f, id, true);
});

test("death after a shell effect leaves an unknown intent and no invented durable result", async t => {
  const f = await fixture(t);
  const id = randomUUID();
  // The shell replaces itself with a loopback client after the append. Only the test
  // can release it, so no completion can race the journal snapshot or SIGKILL.
  const node = "'" + process.execPath.replaceAll("'", "'\\''") + "'";
  const wait = `exec ${node} -e 'require("node:http").get("${f.url}/effect", r => r.resume())'`;
  f.replies.push(stream(bash(id, append + " && " + wait)));
  const owner = f.start("append once");
  const response = await owner.waitForBarrier();
  assert.equal(f.requests.length, 1);
  assert.equal(await f.effects(), "x");
  checkReceipts(await f.receipts(), id, false);
  await owner.interrupt();
  response.writeHead(204, { connection: "close" }).end();
  await reopen(f, id, false);
});
