// Unix CLI SIGINT and ACP SIGTERM: cooperative abort, plugin dispose, and bash stop.
// Loopback SSE, temp dirs under ./build, packaged CLI. Signals go only to this test's child PID.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { Readable, Writable } from "node:stream";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { client, ndJsonStream, PROTOCOL_VERSION } from "@agentclientprotocol/sdk";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const scratchRoot = fileURLToPath(new URL("../../build/cli-acp-signal/", import.meta.url));
const unix = process.platform !== "win32";
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

const hangJava = `
import cc.unitmesh.autodev.host.Effect;
import cc.unitmesh.autodev.host.jvm.plugins.*;
import java.nio.file.*;
import java.util.concurrent.*;

public final class HangPlugin implements JavaExtension {
    public String id() { return "hang"; }
    public String version() { return "1"; }
    private static void mark(Path path, String line) {
        try { Files.writeString(path, line + "\\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (Exception failure) { throw new RuntimeException(failure); }
    }
    public void activate(JavaExtensionApi api) {
        Path life = Path.of(api.getBinding().getWorkspace()).resolveSibling("lifecycle");
        mark(life, "activate");
        api.onDispose(() -> mark(life, "dispose"));
        api.registerTool("hang", "Wait until aborted",
            "{\\"type\\":\\"object\\",\\"properties\\":{}}", Effect.READ, call -> {
                CompletableFuture<String> future = new CompletableFuture<>();
                Thread worker = new Thread(() -> {
                    mark(life, call.isAborted() ? "tool-started-aborted" : "tool-started");
                    try {
                        while (!call.isAborted()) Thread.sleep(5);
                        mark(life, "tool-aborted");
                        future.complete(JavaToolCall.text("stopped"));
                    } catch (Exception failure) { future.completeExceptionally(failure); }
                }, "hang-tool");
                worker.start();
                return future;
            });
    }
}
`;

function sse(delta) {
  const choice = { delta, finish_reason: delta.tool_calls ? "tool_calls" : "stop" };
  return "data: " + JSON.stringify({ choices: [choice] }) + "\n\ndata: [DONE]\n\n";
}

function hangCall() {
  return { tool_calls: [{ index: 0, id: "h1", type: "function", function: { name: "hang", arguments: "{}" } }] };
}

function bashCall(command) {
  return { tool_calls: [{ index: 0, id: "b1", type: "function",
    function: { name: "bash", arguments: JSON.stringify({ command }) } }] };
}

async function readOrEmpty(path) {
  try { return await readFile(path, "utf8"); } catch { return ""; }
}

async function waitFor(path, text, ms = 8_000) {
  const started = Date.now();
  while (Date.now() - started < ms) {
    if ((await readOrEmpty(path)).includes(text)) return;
    await delay(40);
  }
  assert.fail("Timed out waiting for " + text + " in " + path);
}

function killOwn(child, signal) {
  if (!child?.pid || child.exitCode !== null || child.signalCode !== null) return;
  child.kill(signal);
}

async function finish(run, ms = 6_000) {
  const timed = await Promise.race([
    run.closed.then(([status, signal]) => ({ status, signal })),
    delay(ms, undefined, { ref: false }).then(() => ({ timeout: true })),
  ]);
  if (timed.timeout) {
    killOwn(run.child, "SIGKILL");
    await Promise.race([run.closed, delay(1_500, undefined, { ref: false })]);
  }
  return { ...timed, ...run.text() };
}

async function fakeModel(t, first) {
  const requests = [];
  const server = createServer(async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    requests.push(JSON.parse(Buffer.concat(parts).toString("utf8") || "{}"));
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.end(sse(requests.length === 1 ? first : { content: "done" }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  return { requests, port: server.address().port };
}

async function fixture(t) {
  await mkdir(scratchRoot, { recursive: true });
  const root = await mkdtemp(join(scratchRoot, "case-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const home = join(root, "home");
  const cwd = join(root, "workspace");
  await mkdir(home);
  await mkdir(cwd);
  const env = {
    PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, HOME: home, TMPDIR: home, LANG: "en_US.UTF-8",
  };
  return { root, home, cwd, env, life: join(root, "lifecycle"), state: join(root, "state") };
}

async function compileHang(dir, env) {
  const classes = join(dir, "classes");
  await mkdir(join(classes, "META-INF", "services"), { recursive: true });
  await writeFile(join(dir, "HangPlugin.java"), hangJava);
  await writeFile(join(classes, "META-INF", "services",
    "cc.unitmesh.autodev.host.jvm.plugins.JavaExtension"), "HangPlugin\n");
  const javac = env.JAVA_HOME ? join(env.JAVA_HOME, "bin", "javac") : "javac";
  const jar = env.JAVA_HOME ? join(env.JAVA_HOME, "bin", "jar") : "jar";
  execFileSync(javac, ["-proc:none", "--release", "17", "-cp", join(install, "lib", "*"),
    "-d", classes, "HangPlugin.java"], { cwd: dir, env, timeout: 30_000 });
  execFileSync(jar, ["--create", "--file", join(dir, "hang.jar"), "-C", classes, "."],
    { cwd: dir, env, timeout: 30_000 });
  const manifest = join(dir, "plugins.json");
  await writeFile(manifest, JSON.stringify({
    plugins: [{ id: "hang", jar: "hang.jar", tools: { hang: "read" } }],
  }));
  return manifest;
}

function spawnCli(args, extra) {
  const child = spawn(executable, args, {
    cwd: extra.cwd, env: extra.env, detached: false,
    stdio: extra.stdio ?? ["ignore", "pipe", "pipe"],
  });
  let out = "", err = "";
  if (extra.captureStdout !== false) child.stdout?.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr?.setEncoding("utf8").on("data", part => { err += part; });
  return { child, closed: once(child, "close"), text: () => ({ out, err }) };
}

function modelEnv(base, port) {
  return { ...base, AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: "http://127.0.0.1:" + port + "/v1" };
}

async function assertMarkerStopped(ticks) {
  await delay(1_200);
  const before = await readOrEmpty(ticks);
  await delay(800);
  const after = await readOrEmpty(ticks);
  assert.equal(after, before, "bash marker kept growing after stop:\n" + after);
}

// Self-limiting, even when testing an older CLI which leaks its child on shutdown.
const ticker = "printf started > started; for n in {1..100}; do test -f started || break; printf x >> ticks; sleep 0.1; done";

test("Unix CLI prompt SIGINT aborts a hanging Java tool and disposes the JAR", { skip: !unix }, async t => {
  const f = await fixture(t);
  const manifest = await compileHang(f.root, f.env);
  const model = await fakeModel(t, hangCall());
  const run = spawnCli([
    "--plugins", manifest, "--workspace", f.cwd, "--state-dir", f.state, "--no-resources", "--", "hang please",
  ], { cwd: f.root, env: modelEnv(f.env, model.port) });
  t.after(() => killOwn(run.child, "SIGKILL"));
  await waitFor(f.life, "tool-started");
  assert.equal(typeof run.child.pid, "number");
  killOwn(run.child, "SIGINT");
  await waitFor(f.life, "tool-aborted", 4_000);
  const done = await finish(run);
  const life = await readFile(f.life, "utf8");
  assert.equal(done.timeout, undefined, "CLI did not exit after SIGINT\n" + done.err + done.out);
  assert.match(life, /tool-aborted/);
  assert.match(life, /dispose/);
});

test("Unix CLI prompt SIGINT stops an --allow-shell bash marker", { skip: !unix }, async t => {
  const f = await fixture(t);
  const model = await fakeModel(t, bashCall(ticker));
  const run = spawnCli([
    "--workspace", f.cwd, "--state-dir", f.state, "--no-resources", "--allow-shell", "--", "run bash",
  ], { cwd: f.root, env: modelEnv(f.env, model.port) });
  t.after(() => killOwn(run.child, "SIGKILL"));
  await waitFor(join(f.cwd, "started"), "started");
  killOwn(run.child, "SIGINT");
  const done = await finish(run);
  assert.equal(done.timeout, undefined, "CLI did not exit after SIGINT\n" + done.err + done.out);
  await assertMarkerStopped(join(f.cwd, "ticks"));
});

async function startAcp(t, f, extraArgs, approve) {
  const run = spawnCli(["acp", "--workspace", f.cwd, "--state-dir", f.state, "--no-resources", ...extraArgs], {
    cwd: f.root, env: f.env, stdio: ["pipe", "pipe", "pipe"], captureStdout: false,
  });
  t.after(() => killOwn(run.child, "SIGKILL"));
  const agent = client()
    .onRequest("session/request_permission", async ({ params }) => approve
      ? { outcome: { outcome: "selected", optionId: params.options.find(option => option.kind === "allow_once").optionId } }
      : { outcome: { outcome: "cancelled" } })
    .connect(ndJsonStream(Writable.toWeb(run.child.stdin), Readable.toWeb(run.child.stdout))).agent;
  await Promise.race([
    agent.request("initialize", { protocolVersion: PROTOCOL_VERSION, clientCapabilities: {} }),
    delay(8_000, undefined, { ref: false }).then(() => { throw new Error("initialize timed out\n" + run.text().err); }),
  ]);
  const { sessionId } = await Promise.race([
    agent.request("session/new", { cwd: f.cwd, mcpServers: [] }),
    delay(8_000, undefined, { ref: false }).then(() => { throw new Error("session/new timed out\n" + run.text().err); }),
  ]);
  return { run, agent, sessionId };
}

test("Unix ACP SIGTERM aborts a hanging Java tool and disposes the JAR", { skip: !unix }, async t => {
  const f = await fixture(t);
  const manifest = await compileHang(f.root, f.env);
  const model = await fakeModel(t, hangCall());
  f.env = modelEnv(f.env, model.port);
  const { run, agent, sessionId } = await startAcp(t, f, ["--plugins", manifest]);
  agent.request("session/prompt", { sessionId, prompt: [{ type: "text", text: "hang" }] }).catch(() => {});
  await waitFor(f.life, "tool-started");
  killOwn(run.child, "SIGTERM");
  await waitFor(f.life, "tool-aborted", 4_000);
  const done = await finish(run);
  const life = await readFile(f.life, "utf8");
  assert.equal(done.timeout, undefined, "ACP did not exit after SIGTERM\n" + done.err);
  assert.match(life, /tool-aborted/);
  assert.match(life, /dispose/);
});

test("Unix ACP SIGTERM stops an --allow-shell bash marker", { skip: !unix }, async t => {
  const f = await fixture(t);
  const model = await fakeModel(t, bashCall(ticker));
  f.env = modelEnv(f.env, model.port);
  const { run, agent, sessionId } = await startAcp(t, f, ["--allow-shell"], true);
  agent.request("session/prompt", { sessionId, prompt: [{ type: "text", text: "run bash" }] }).catch(() => {});
  await waitFor(join(f.cwd, "started"), "started");
  killOwn(run.child, "SIGTERM");
  const done = await finish(run);
  assert.equal(done.timeout, undefined, "ACP did not exit after SIGTERM\n" + done.err);
  await assertMarkerStopped(join(f.cwd, "ticks"));
});
