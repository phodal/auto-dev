import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { copyFile, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const example = fileURLToPath(new URL("../examples/plugins/java-router/", import.meta.url));
const scratchRoot = fileURLToPath(new URL("../../build/cli-java-router/", import.meta.url));
const jdk = command => process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", command) : command;
const secret = "cli-router-secret";

async function run(args, extra = {}) {
  const child = spawn(executable, args, {
    timeout: 30_000,
    env: extra.env,
    cwd: extra.cwd,
  });
  let out = "", err = "";
  child.stdout.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr.setEncoding("utf8").on("data", part => { err += part; });
  child.stdin.end("");
  const [status] = await once(child, "close");
  return { status, out, err };
}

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
  return { root, home, cwd, plugins, env };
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

test("packaged CLI compiles the Java router and sends a high-thinking turn to large", async t => {
  const { root, cwd, plugins, env } = await fixture(t);
  const { requests, port } = await fakeModel(t);
  const result = await run([
    "--plugins", join(plugins, "plugins.json"), "--workspace", cwd,
    "--state-dir", join(root, "state"), "--no-resources", "--", "route high",
  ], { env: modelEnv(env, port), cwd: root });
  assert.equal(result.status, 0, result.err);
  assert.equal(result.out, "routed\n");
  assert.equal(requests.length, 1);
  assert.equal(requests[0].url, "/v1/chat/completions");
  assert.equal(requests[0].body.model, "large");
  assert.equal(requests[0].auth, "Bearer " + secret);
  assert.doesNotMatch(result.out + result.err, new RegExp(secret));
});

test("unauthorized or unroutable Java routing never contacts the model", async t => {
  const { root, cwd, plugins, env } = await fixture(t);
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
  const flags = ["--workspace", cwd, "--state-dir", join(root, "state"), "--no-resources", "--", "blocked"];
  const offline = modelEnv(env, port);
  const grantedRun = await run(["--plugins", join(plugins, "plugins.json"), ...flags], { env: offline, cwd: root });
  assert.equal(grantedRun.status, 0, grantedRun.err);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].body.model, "large");
  for (const manifest of [denied, missing]) {
    const result = await run(["--plugins", manifest, ...flags], { env: offline, cwd: root });
    assert.notEqual(result.status, 0, result.err);
    assert.doesNotMatch(result.out + result.err, new RegExp(secret));
  }
  assert.equal(requests.length, 1);
});
