import assert from "node:assert/strict";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { copyFile, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { Readable, Writable } from "node:stream";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { client, ndJsonStream, PROTOCOL_VERSION } from "@agentclientprotocol/sdk";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const example = fileURLToPath(new URL("../examples/plugins/java-router/", import.meta.url));
const scratchRoot = fileURLToPath(new URL("../../build/acp-java-router/", import.meta.url));
const jdk = command => process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", command) : command;
const secret = "acp-router-secret";
const text = updates => updates.filter(({ update }) => update.sessionUpdate === "agent_message_chunk")
  .map(({ update }) => update.content.text).join("");

async function fixture(t) {
  await mkdir(scratchRoot, { recursive: true });
  const root = await mkdtemp(join(scratchRoot, "case-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const home = join(root, "home");
  const cwd = join(root, "workspace");
  const plugins = join(root, "plugins");
  await mkdir(home);
  await mkdir(cwd);
  await mkdir(plugins);
  const env = {
    PATH: process.env.PATH,
    JAVA_HOME: process.env.JAVA_HOME,
    HOME: home,
    TMPDIR: home,
  };
  const classes = join(plugins, "classes");
  await mkdir(classes);
  execFileSync(jdk("javac"), ["-proc:none", "--release", "17", "-cp", join(install, "lib", "*"),
    "-d", classes, join(example, "RouterExtension.java")], { env, timeout: 30_000 });
  execFileSync(jdk("jar"), ["--create", "--file", join(plugins, "java-router.jar"),
    "-C", classes, ".", "-C", example, "META-INF"], { env, timeout: 30_000 });
  await copyFile(join(example, "plugins.json"), join(plugins, "plugins.json"));
  return { root, home, cwd, plugins, env, state: join(root, "state") };
}

async function fakeModel(t) {
  const requests = [];
  const server = createServer(async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    requests.push({
      url: request.url,
      auth: request.headers.authorization,
      body: JSON.parse(Buffer.concat(parts).toString("utf8") || "{}"),
    });
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.end('data: {"choices":[{"delta":{"content":"routed"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  return { requests, port: server.address().port };
}

function modelEnv(env, port) {
  return {
    ...env,
    AUTODEV3_MODEL: "auto",
    AUTODEV3_API_KEY: secret,
    AUTODEV3_BASE_URL: "http://127.0.0.1:" + port + "/v1",
  };
}

function acpArgs(cwd, state, manifest) {
  return ["acp", "--plugins", manifest, "--workspace", cwd, "--state-dir", state, "--no-resources"];
}

async function startAcp(t, { cwd, state, env, manifest }) {
  const child = spawn(executable, acpArgs(cwd, state, manifest), { cwd, env, timeout: 30_000 });
  const done = once(child, "close");
  t.after(async () => { child.kill(); await done; });
  let stdout = "", stderr = "";
  child.stdout.on("data", part => { stdout += part; });
  child.stderr.on("data", part => { stderr += part; });
  const updates = [];
  const agent = client()
    .onNotification("session/update", ({ params }) => updates.push(params))
    .connect(ndJsonStream(Writable.toWeb(child.stdin), Readable.toWeb(child.stdout))).agent;
  const init = await agent.request("initialize", { protocolVersion: PROTOCOL_VERSION, clientCapabilities: {} });
  assert.equal(init.protocolVersion, 1);
  assert.equal(init.agentInfo.name, "autodev3");
  return {
    agent, updates, stderr: () => stderr,
    newSession: () => agent.request("session/new", { cwd, mcpServers: [] }),
    prompt: (sessionId, prompt) => agent.request("session/prompt", { sessionId, prompt: [{ type: "text", text: prompt }] }),
    close: sessionId => agent.request("session/close", { sessionId }),
    async end() {
      child.stdin.end();
      assert.deepEqual(await done, [0, null], stderr);
      assert.doesNotMatch(stdout + stderr, new RegExp(secret));
      for (const line of stdout.trim().split("\n")) assert.equal(JSON.parse(line).jsonrpc, "2.0");
    },
  };
}

test("ACP stdio with an authorized Java router JAR sends a high-thinking turn to large", async t => {
  const { cwd, plugins, env, state } = await fixture(t);
  const { requests, port } = await fakeModel(t);
  const session = await startAcp(t, {
    cwd, state, env: modelEnv(env, port), manifest: join(plugins, "plugins.json"),
  });
  const { sessionId } = await session.newSession();
  assert.equal((await session.prompt(sessionId, "route high")).stopReason, "end_turn");
  assert.equal(text(session.updates), "routed");
  assert.equal(session.updates.every(update => update.sessionId === sessionId), true);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].url, "/v1/chat/completions");
  assert.equal(requests[0].body.model, "large");
  assert.equal(requests[0].auth, "Bearer " + secret);
  assert.doesNotMatch(JSON.stringify(session.updates), new RegExp(secret));
  await session.close(sessionId);
  await session.end();
});

test("unauthorized or unroutable Java routing never contacts the model over ACP", async t => {
  const { cwd, plugins, env, state, root } = await fixture(t);
  const { requests, port } = await fakeModel(t);
  const granted = JSON.parse(await readFile(join(plugins, "plugins.json"), "utf8"));
  const denied = join(plugins, "denied.json");
  const missing = join(plugins, "missing.json");
  await writeFile(denied, JSON.stringify({
    plugins: [{ id: "router", jar: "java-router.jar" }],
    routing: granted.routing,
  }));
  await writeFile(missing, JSON.stringify({
    ...granted,
    routing: { ...granted.routing, targets: ["small"] },
  }));
  const offline = modelEnv(env, port);
  const blocked = spawnSync(executable, acpArgs(cwd, state, denied), {
    cwd: root, env: offline, input: "", encoding: "utf8", timeout: 30_000,
  });
  assert.equal(blocked.status, 2, blocked.error?.message ?? blocked.stderr);
  assert.doesNotMatch(blocked.stdout + blocked.stderr, new RegExp(secret));
  assert.equal(requests.length, 0);

  const session = await startAcp(t, { cwd, state, env: offline, manifest: missing });
  const { sessionId } = await session.newSession();
  await assert.rejects(session.prompt(sessionId, "blocked"));
  assert.equal(requests.length, 0);
  assert.doesNotMatch(JSON.stringify(session.updates) + session.stderr(), new RegExp(secret));
  await session.close(sessionId);
  await session.end();
});
