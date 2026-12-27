import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { copyFile, mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { ExtensionHost } from "../host/js/index.mjs";

const run = promisify(execFile);
const install = fileURLToPath(new URL("../cli/build/install/autodev3", import.meta.url));
const examples = fileURLToPath(new URL("../examples/plugins/", import.meta.url));
const env = { PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME };
const jdk = command => env.JAVA_HOME ? join(env.JAVA_HOME, "bin", command) : command;
const name = "workspace_name";

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), "autodev3-plugin-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, randomUUID());
  await mkdir(cwd);
  const requests = [];
  const server = createServer(async (req, res) => {
    let raw = "";
    for await (const data of req) raw += data;
    const body = JSON.parse(raw);
    requests.push({ url: req.url, token: req.headers.authorization, ...body });
    const reply = body.messages.at(-1).role === "tool";
    const delta = reply ? { content: "complete" } : {
      tool_calls: [{ index: 0, id: "plug1", type: "function", function: { name, arguments: "{}" } }],
    };
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.end("data: " + JSON.stringify({ id: "fixture", model: "fixture", choices: [
      { index: 0, delta, finish_reason: reply ? "stop" : "tool_calls" },
    ] }) + "\n\ndata: [DONE]\n\n");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  const baseUrl = "http://127.0.0.1:" + server.address().port + "/v1";
  const manifest = join(root, "plugins.json");
  const cli = (...extra) => run(join(install, "bin", "autodev3"), [
    "--plugins", manifest, "--workspace", cwd, "--state-dir", join(root, "state"),
    "--json", ...extra, "--", "Name this workspace",
  ], { cwd: root, timeout: 25_000, env: { ...env, AUTODEV3_BASE_URL: baseUrl, AUTODEV3_MODEL: "fixture" } });
  return { root, cwd, manifest, baseUrl, requests, cli };
}

function toolTrace(events) {
  assert.equal(events[0].type, "agent_start");
  assert.equal(events.at(-1).type, "agent_end");
  assert.equal(events.at(-1).messages.at(-1).content[0].text, "complete");
  return events.filter(e => e.type.startsWith("tool_execution_")).map(e => [
    e.type, e.toolName, e.toolCallId, e.partialResult?.content[0].text ?? e.result?.content[0].text, e.isError,
  ]);
}

test("Java ServiceLoader and ES module examples complete the same real tool turn", async t => {
  const { root, cwd, manifest, baseUrl, requests, cli } = await fixture(t);
  const classes = join(root, "classes");
  await mkdir(classes);
  await run(jdk("javac"), ["--release", "17", "-cp", join(install, "lib", "*"),
    "-d", classes, join(examples, "java/WorkspaceExtension.java")], { env, cwd: root });
  await run(jdk("jar"), ["--create", "--file", join(root, "workspace.jar"), "-C", classes, ".",
    "-C", join(examples, "java"), "META-INF"], { env, cwd: root });
  await copyFile(join(examples, "plugins.json"), manifest);

  const { stdout } = await cli();
  const javaEvents = stdout.trim().split("\n").map(line => JSON.parse(line));
  assert.equal(requests.length, 2);

  let keys = 0;
  const host = new ExtensionHost({
    cwd, principal: "test", target: "local",
    model: { id: "fixture", provider: "local", api: "openai-completions", baseUrl },
    getApiKey: async provider => {
      assert.equal(provider, "local");
      return "fixture-only-" + ++keys;
    },
    pluginGrants: [{ id: "workspace", tools: { [name]: "read" } }],
  });
  t.after(() => host.close());
  const jsEvents = [];
  const unsubscribe = host.subscribe(event => { jsEvents.push(event); });
  const handle = await host.reload([{ id: "workspace", version: "1.0",
    path: new URL("../examples/plugins/workspace.mjs", import.meta.url) }]);
  assert.deepEqual(host.plugins, [{ id: "workspace", version: "1.0", format: "js_module" }]);
  const reply = await host.prompt("Name this workspace");
  assert.equal(reply.aborted, false);
  assert.equal(reply.messages.at(-1).stopReason, "stop", reply.messages.at(-1).errorMessage);
  assert.equal(requests.length, 4);
  assert.deepEqual(requests.slice(2).map(req => req.token), ["Bearer fixture-only-1", "Bearer fixture-only-2"]);
  assert.doesNotMatch(JSON.stringify(jsEvents), /fixture-only-/);
  unsubscribe();
  assert.equal(await handle.dispose(), true);
  assert.equal(await handle.dispose(), false);
  assert.deepEqual(host.tools, []);
  assert.deepEqual(host.plugins, []);

  const answer = cwd.split(/[\\/]/).at(-1);
  for (const offset of [0, 2]) {
    const first = requests[offset];
    assert.equal(first.url, "/v1/chat/completions");
    const tools = first.tools.filter(tool => tool.function.name === name);
    assert.equal(tools.length, 1);
    assert.equal(tools[0].function.parameters.additionalProperties, false);
    const result = requests[offset + 1].messages.at(-1);
    assert.equal(result.tool_call_id, "plug1");
    assert.equal(result.content, answer);
  }
  assert.deepEqual(toolTrace(javaEvents), [
    ["tool_execution_start", name, "plug1", undefined, undefined],
    ["tool_execution_update", name, "plug1", "Reading workspace name", undefined],
    ["tool_execution_end", name, "plug1", answer, false],
  ]);
  assert.deepEqual(toolTrace(jsEvents), toolTrace(javaEvents));
});

test("an invalid plugin grant or missing JAR stops the CLI before model I/O", async t => {
  const { manifest, requests, cli } = await fixture(t);
  const plugin = { id: "workspace", jar: "missing.jar", tools: { [name]: "read" } };
  for (const plugins of [
    [{ ...plugin, tools: { [name]: "write" } }], [plugin, plugin], [{ ...plugin, observeEvents: "true" }],
    [{ ...plugin, path: "/other" }],
  ]) {
    await writeFile(manifest, JSON.stringify({ plugins }));
    await assert.rejects(cli(), { code: 2 });
  }
  await writeFile(manifest, JSON.stringify({ plugins: [plugin] }));
  await assert.rejects(cli(), e => e.code > 0 && !e.stdout.includes("agent_start"));
  assert.deepEqual(requests, []);
});
