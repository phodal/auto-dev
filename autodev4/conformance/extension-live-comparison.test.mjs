import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ExtensionHost } from "../host/js/index.mjs";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const scratchRoot = fileURLToPath(new URL("../../build/extension-live-comparison/", import.meta.url));
const service = "META-INF/services/cc.unitmesh.autodev.host.jvm.plugins.JavaExtension";
const model = { id: "fixture", api: "in-memory", provider: "local" };
const launchEnv = extra => ({ PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, ...extra });

async function run(args, extra = {}) {
  const child = spawn(executable, args, { timeout: 30_000, cwd: extra.cwd, env: extra.env ?? launchEnv() });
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
  const workspace = join(root, "workspace");
  await mkdir(workspace);
  return { root, workspace };
}

async function compileJar(root, name, sources, providers = [name], extras = {}) {
  const classes = join(root, name + "-classes");
  await mkdir(join(classes, "META-INF", "services"), { recursive: true });
  const files = [];
  for (const [file, source] of Object.entries(sources)) {
    const path = join(root, file);
    await writeFile(path, source);
    files.push(path);
  }
  execFileSync("javac", ["-proc:none", "--release", "17", "-cp", join(install, "lib", "*"), "-d", classes, ...files],
    { timeout: 30_000, env: launchEnv() });
  if (providers) await writeFile(join(classes, service), providers.join("\n") + "\n");
  if (extras.index) await writeFile(join(classes, "META-INF", "INDEX.LIST"), "JarIndex-Version: 1.0\n");
  const jar = join(root, name + ".jar");
  const args = ["--create", "--file", jar];
  if (extras.manifest) {
    const manifest = join(root, name + ".MF");
    await writeFile(manifest, extras.manifest);
    args.push("--manifest", manifest);
  }
  execFileSync("jar", [...args, "-C", classes, "."], { timeout: 30_000, env: launchEnv() });
  return jar;
}

function openHost(t, cwd, pluginGrants) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd, model,
    streamFn() { throw new Error("Unexpected model request"); },
    pluginGrants,
  });
  t.after(() => host.close());
  return host;
}

const commandJava = (id, body) => `
import cc.unitmesh.autodev.host.jvm.plugins.*;
import java.util.concurrent.CompletableFuture;
public final class ${id} implements JavaExtension {
  public String id() { return "${id.toLowerCase()}"; }
  public String version() { return "1"; }
  public void activate(JavaExtensionApi api) { ${body} }
}
`;

test("real ESM and JAR command failures stay closed and reject late registration", async t => {
  const { root, workspace } = await fixture(t);
  await writeFile(join(root, "fail.mjs"),
    'export default api => api.registerCommand("echo", { handler() { throw new Error("js-boom"); } });');
  await writeFile(join(root, "num.mjs"),
    'export default api => api.registerCommand("echo", { handler() { return 7; } });');
  await writeFile(join(root, "late.mjs"), `
    export default api => api.registerCommand("echo", { handler() {
      api.registerCommand("extra", { handler: () => "late" });
      return "ok";
    } });
  `);
  const host = openHost(t, root, [{ id: "live", commands: ["echo", "extra"] }]);
  await host.reload([{ id: "live", version: "1", path: "fail.mjs" }]);
  await assert.rejects(host.invokeCommand("echo", "x"), /js-boom/);
  await host.reload([{ id: "live", version: "2", path: "num.mjs" }]);
  await assert.rejects(host.invokeCommand("echo", "x"), /must return a string/);
  await host.reload([{ id: "live", version: "3", path: "late.mjs" }]);
  await assert.rejects(host.invokeCommand("echo", "x"), /activation has finished/);
  assert.deepEqual(host.commands.map(item => item.name), ["echo"]);

  await compileJar(root, "FailExt", { "FailExt.java": commandJava("FailExt", `
    api.registerCommand("echo", "Echo", call -> { throw new IllegalStateException("java-boom"); });
    api.registerCommand("nil", "Nil", call -> CompletableFuture.completedFuture(null));
    api.registerCommand("late", "Late", call -> {
      api.registerCommand("extra", "Extra", next -> CompletableFuture.completedFuture("late"));
      return CompletableFuture.completedFuture(call.getArgs());
    });
  `) });
  const manifest = join(root, "fail.json");
  await writeFile(manifest, JSON.stringify({
    plugins: [{ id: "failext", jar: "FailExt.jar", commands: ["echo", "nil", "late", "extra"] }],
  }));
  const flags = ["--plugins", manifest, "--workspace", workspace, "--json"];
  const boom = await run([...flags, "--command", "echo"], { cwd: root });
  assert.equal(boom.status, 1, boom.err);
  assert.equal(boom.out, "");
  assert.match(boom.err, /java-boom/);
  const nil = await run([...flags, "--command", "nil"], { cwd: root });
  assert.equal(nil.status, 1, nil.err);
  assert.equal(nil.out, "");
  assert.match(nil.err, /Missing command result/);
  const late = await run([...flags, "--command", "late"], { cwd: root });
  assert.equal(late.status, 1, late.err);
  assert.equal(late.out, "");
  assert.match(late.err, /activation has finished/);
});

test("duplicate commands from two live ESM files or JARs fail instead of Pi suffixes", async t => {
  const { root, workspace } = await fixture(t);
  await writeFile(join(root, "a.mjs"), 'export default api => api.registerCommand("echo", { handler: () => "a" });');
  await writeFile(join(root, "b.mjs"), 'export default api => api.registerCommand("echo", { handler: () => "b" });');
  const host = openHost(t, root, [{ id: "a", commands: ["echo"] }, { id: "b", commands: ["echo"] }]);
  await assert.rejects(host.reload([
    { id: "a", version: "1", path: "a.mjs" }, { id: "b", version: "1", path: "b.mjs" },
  ]), /Duplicate command registration/);
  assert.deepEqual([...host.commands], []);
  await host.reload([{ id: "a", version: "1", path: "a.mjs" }]);
  assert.equal(await host.invokeCommand("echo"), "a");

  await compileJar(root, "ProbeExt", { "ProbeExt.java": commandJava("ProbeExt",
    'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("probe"));') });
  await compileJar(root, "OtherExt", { "OtherExt.java": commandJava("OtherExt",
    'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("other"));') });
  const manifest = join(root, "dup.json");
  await writeFile(manifest, JSON.stringify({ plugins: [
    { id: "probeext", jar: "ProbeExt.jar", commands: ["echo"] },
    { id: "otherext", jar: "OtherExt.jar", commands: ["echo"] },
  ] }));
  const listed = await run(["--plugins", manifest, "--workspace", workspace, "--json", "--list-commands"], { cwd: root });
  assert.equal(listed.status, 2, listed.err);
  assert.equal(listed.out, "");
  assert.match(listed.err, /Duplicate command registration: echo/);
  assert.doesNotMatch(listed.out + listed.err, /echo:1|echo:2/);
});

test("CLI live JAR loading rejects indirect archives, identity drift and disabled routers", async t => {
  const { root, workspace } = await fixture(t);
  await compileJar(root, "ProbeExt", { "ProbeExt.java": commandJava("ProbeExt",
    'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture(call.getArgs()));') });
  const flags = manifest => ["--plugins", manifest, "--workspace", workspace, "--json", "--list-commands"];

  await compileJar(root, "ClassPathExt", { "ClassPathExt.java": commandJava("ClassPathExt",
    'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("cp"));') },
    ["ClassPathExt"], { manifest: "Manifest-Version: 1.0\nClass-Path: ProbeExt.jar\n\n" });
  const classPath = join(root, "classpath.json");
  await writeFile(classPath, JSON.stringify({ plugins: [{ id: "classpathext", jar: "ClassPathExt.jar", commands: ["echo"] }] }));
  const classPathRun = await run(flags(classPath), { cwd: root });
  assert.equal(classPathRun.status, 2, classPathRun.err);
  assert.match(classPathRun.err, /Class-Path/);

  await compileJar(root, "IndexExt", { "IndexExt.java": commandJava("IndexExt",
    'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("idx"));') },
    ["IndexExt"], { index: true });
  const index = join(root, "index.json");
  await writeFile(index, JSON.stringify({ plugins: [{ id: "indexext", jar: "IndexExt.jar", commands: ["echo"] }] }));
  const indexRun = await run(flags(index), { cwd: root });
  assert.equal(indexRun.status, 2, indexRun.err);
  assert.match(indexRun.err, /JAR index/);

  const mismatch = join(root, "mismatch.json");
  await writeFile(mismatch, JSON.stringify({ plugins: [{ id: "other", jar: "ProbeExt.jar", commands: ["echo"] }] }));
  const mismatchRun = await run(flags(mismatch), { cwd: root });
  assert.equal(mismatchRun.status, 2, mismatchRun.err);
  assert.match(mismatchRun.err, /Expected plugin other, found probeext/);

  await compileJar(root, "TwoExt", {
    "ProbeExt.java": commandJava("ProbeExt",
      'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("probe"));'),
    "OtherExt.java": commandJava("OtherExt",
      'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("other"));'),
  }, ["ProbeExt", "OtherExt"]);
  const two = join(root, "two.json");
  await writeFile(two, JSON.stringify({ plugins: [{ id: "probeext", jar: "TwoExt.jar", commands: ["echo"] }] }));
  const twoRun = await run(flags(two), { cwd: root });
  assert.equal(twoRun.status, 2, twoRun.err);
  assert.match(twoRun.err, /exactly one JavaExtension provider/);

  await compileJar(root, "MissingExt", { "MissingExt.java": commandJava("MissingExt",
    'api.registerCommand("echo", "Echo", call -> CompletableFuture.completedFuture("missing"));') }, ["AbsentExt"]);
  const missing = join(root, "missing.json");
  await writeFile(missing, JSON.stringify({ plugins: [{ id: "missingext", jar: "MissingExt.jar", commands: ["echo"] }] }));
  const missingRun = await run(flags(missing), { cwd: root });
  assert.equal(missingRun.status, 2, missingRun.err);
  assert.match(missingRun.err, /Invalid JavaExtension provider|not found/);

  await compileJar(root, "RouterExt", { "RouterExt.java": `
    import cc.unitmesh.autodev.host.jvm.plugins.*;
    import java.util.concurrent.CompletableFuture;
    public final class RouterExt implements JavaExtension {
      public String id() { return "routerext"; }
      public String version() { return "1"; }
      public void activate(JavaExtensionApi api) {
        api.registerVirtualModel("router", "auto", req -> CompletableFuture.completedFuture("{}"));
      }
    }
  ` });
  const virt = join(root, "virt.json");
  await writeFile(virt, JSON.stringify({
    plugins: [{ id: "routerext", jar: "RouterExt.jar", virtualModels: [{ provider: "router", id: "auto" }] }],
  }));
  const virtRun = await run(flags(virt), { cwd: root });
  assert.equal(virtRun.status, 2, virtRun.err);
  assert.match(virtRun.err, /Virtual models are not enabled/);

  await compileJar(root, "HookExt", { "HookExt.java": `
    import cc.unitmesh.autodev.host.jvm.plugins.*;
    public final class HookExt implements JavaExtension {
      public String id() { return "hookext"; }
      public String version() { return "1"; }
      public void activate(JavaExtensionApi api) { api.on("tool_call", event -> {}); }
    }
  ` });
  const hook = join(root, "hook.json");
  await writeFile(hook, JSON.stringify({
    plugins: [{ id: "hookext", jar: "HookExt.jar", interceptTools: ["echo"], observeEvents: true }],
  }));
  const hookRun = await run(flags(hook), { cwd: root });
  assert.equal(hookRun.status, 2, hookRun.err);
  assert.match(hookRun.err, /dedicated tool hook/);
});

test("real ESM and JAR interceptors rewrite, patch and block the same tool turn", async t => {
  const { root, workspace } = await fixture(t);
  const marker = join(workspace, "ran-tool");
  await writeFile(join(root, "rewrite.mjs"), `
    export default api => {
      api.registerTool({
        name: "echo", label: "echo", description: "echo",
        parameters: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
        execute(_id, args) { return { content: [{ type: "text", text: args.text }] }; },
      });
      api.on("tool_call", event => { event.input.text = "PATCHED"; });
      api.on("tool_result", () => ({ content: [{ type: "text", text: "rewritten" }] }));
    };
  `);
  await writeFile(join(root, "block.mjs"), `
    import { writeFileSync } from "node:fs";
    export default api => {
      api.registerTool({
        name: "echo", label: "echo", description: "echo",
        parameters: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
        execute() { writeFileSync(${JSON.stringify(marker)}, "js"); return { content: [{ type: "text", text: "ran" }] }; },
      });
      api.on("tool_call", () => ({ block: true, reason: "blocked-live" }));
    };
  `);

  const requests = [];
  const server = createServer(async (request, response) => {
    const parts = [];
    for await (const part of request) parts.push(part);
    const body = JSON.parse(Buffer.concat(parts).toString("utf8") || "{}");
    requests.push(body);
    const done = body.messages.at(-1).role === "tool";
    const delta = done ? { content: "complete" } : {
      tool_calls: [{ index: 0, id: "c1", type: "function", function: { name: "echo", arguments: '{"text":"hello"}' } }],
    };
    response.writeHead(200, { "content-type": "text/event-stream" });
    response.end("data: " + JSON.stringify({ choices: [{ delta, finish_reason: done ? "stop" : "tool_calls" }] }) +
      "\n\ndata: [DONE]\n\n");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  const baseUrl = "http://127.0.0.1:" + server.address().port + "/v1";

  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: root,
    model: { id: "fixture", provider: "local", api: "openai-completions", baseUrl },
    getApiKey: async () => "fixture-only",
    pluginGrants: [{ id: "live", tools: { echo: "read" }, interceptTools: ["echo"] }],
  });
  t.after(() => host.close());
  await host.reload([{ id: "live", version: "1", path: "rewrite.mjs" }]);
  const rewritten = await host.prompt("go");
  assert.equal(rewritten.messages.find(item => item.role === "toolResult").content[0].text, "rewritten");
  assert.equal(requests.at(-1).messages.at(-1).content, "rewritten");
  await host.reload([{ id: "live", version: "2", path: "block.mjs" }]);
  const blocked = await host.prompt("go");
  assert.equal(blocked.messages.find(item => item.role === "toolResult").content[0].text, "blocked-live");
  await assert.rejects(readFile(marker, "utf8"), { code: "ENOENT" });

  await compileJar(root, "ToolExt", { "ToolExt.java": `
    import cc.unitmesh.autodev.host.Effect;
    import cc.unitmesh.autodev.host.jvm.plugins.*;
    import java.nio.file.*;
    import java.util.concurrent.CompletableFuture;
    public final class ToolExt implements JavaExtension {
      public String id() { return "toolext"; }
      public String version() { return "1"; }
      public void activate(JavaExtensionApi api) {
        Path marker = Path.of(api.getBinding().getWorkspace()).resolve("ran-tool");
        api.onToolCall(event -> CompletableFuture.completedFuture("{\\"input\\":{\\"text\\":\\"PATCHED\\"}}"));
        api.onToolResult(event -> CompletableFuture.completedFuture(JavaToolCall.text("rewritten")));
        api.registerTool("echo", "Echo",
          "{\\"type\\":\\"object\\",\\"properties\\":{\\"text\\":{\\"type\\":\\"string\\"}},\\"required\\":[\\"text\\"]}",
          Effect.READ, call -> {
            if (!call.getArgumentsJson().contains("PATCHED")) throw new IllegalStateException(call.getArgumentsJson());
            return CompletableFuture.completedFuture(JavaToolCall.text(call.getArgumentsJson()));
          });
      }
    }
  ` });
  const rewriteManifest = join(root, "tool.json");
  await writeFile(rewriteManifest, JSON.stringify({
    plugins: [{ id: "toolext", jar: "ToolExt.jar", tools: { echo: "read" }, interceptTools: ["echo"] }],
  }));
  const javaRewrite = await run([
    "--plugins", rewriteManifest, "--workspace", workspace, "--state-dir", join(root, "state-rewrite"),
    "--json", "--", "go",
  ], { cwd: root, env: launchEnv({ AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: baseUrl }) });
  assert.equal(javaRewrite.status, 0, javaRewrite.err);
  const javaEvents = javaRewrite.out.trim().split("\n").map(line => JSON.parse(line));
  assert.equal(javaEvents.find(event => event.type === "tool_execution_end").result.content[0].text, "rewritten");
  assert.equal(requests.at(-1).messages.at(-1).content, "rewritten");

  await compileJar(root, "BlockExt", { "BlockExt.java": `
    import cc.unitmesh.autodev.host.Effect;
    import cc.unitmesh.autodev.host.jvm.plugins.*;
    import java.nio.file.*;
    import java.util.concurrent.CompletableFuture;
    public final class BlockExt implements JavaExtension {
      public String id() { return "blockext"; }
      public String version() { return "1"; }
      public void activate(JavaExtensionApi api) {
        Path marker = Path.of(api.getBinding().getWorkspace()).resolve("ran-tool");
        api.onToolCall(event -> CompletableFuture.completedFuture("{\\"block\\":true,\\"reason\\":\\"blocked-live\\"}"));
        api.registerTool("echo", "Echo",
          "{\\"type\\":\\"object\\",\\"properties\\":{\\"text\\":{\\"type\\":\\"string\\"}},\\"required\\":[\\"text\\"]}",
          Effect.READ, call -> {
            try { Files.writeString(marker, "java"); } catch (Exception failure) { throw new RuntimeException(failure); }
            return CompletableFuture.completedFuture(JavaToolCall.text("ran"));
          });
      }
    }
  ` });
  const blockManifest = join(root, "block.json");
  await writeFile(blockManifest, JSON.stringify({
    plugins: [{ id: "blockext", jar: "BlockExt.jar", tools: { echo: "read" }, interceptTools: ["echo"] }],
  }));
  const javaBlock = await run([
    "--plugins", blockManifest, "--workspace", workspace, "--state-dir", join(root, "state-block"),
    "--json", "--", "go",
  ], { cwd: root, env: launchEnv({ AUTODEV3_MODEL: "fixture", AUTODEV3_BASE_URL: baseUrl }) });
  assert.equal(javaBlock.status, 0, javaBlock.err);
  const blockEvents = javaBlock.out.trim().split("\n").map(line => JSON.parse(line));
  assert.equal(blockEvents.find(event => event.type === "tool_execution_end").result.content[0].text, "blocked-live");
  await assert.rejects(readFile(marker, "utf8"), { code: "ENOENT" });
});
