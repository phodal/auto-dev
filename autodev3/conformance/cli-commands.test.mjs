import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdir, mkdtemp, readFile, readdir, realpath, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const scratchRoot = fileURLToPath(new URL("../../build/cli-commands/", import.meta.url));
const jdk = command => process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", command) : command;

const granted = String.raw`
import cc.unitmesh.autodev.host.jvm.plugins.*;
import java.nio.file.*;
import java.util.concurrent.CompletableFuture;

public final class CommandExtension implements JavaExtension {
    public String id() { return "commands"; }
    public String version() { return "1.2"; }

    private static void append(Path path, String line) {
        try {
            Files.writeString(path, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
    }

    public void activate(JavaExtensionApi api) {
        Path workspace = Path.of(api.getBinding().getWorkspace());
        Path life = workspace.resolveSibling("lifecycle");
        append(life, "activate");
        api.onDispose(() -> append(life, "dispose"));
        api.registerCommand("echo", "Echo arguments", call ->
            CompletableFuture.completedFuture(call.getArgs()));
        api.registerCommand("who", "Show host binding", call ->
            CompletableFuture.completedFuture(
                api.getBinding().getPrincipal() + "\t" + api.getBinding().getWorkspace()));
        api.registerCommand("boom", "Fail on purpose", call -> {
            throw new IllegalStateException("boom-failed");
        });
        api.registerCommand("touch", "Write a workspace marker", call -> {
            try {
                Files.writeString(workspace.resolve("ran-command"), call.getArgs());
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
            return CompletableFuture.completedFuture("wrote");
        });
    }
}
`;

const hidden = String.raw`
import cc.unitmesh.autodev.host.jvm.plugins.*;
import java.util.concurrent.CompletableFuture;

public final class HiddenExtension implements JavaExtension {
    public String id() { return "hidden"; }
    public String version() { return "9"; }
    public void activate(JavaExtensionApi api) {
        api.registerCommand("secret", "Must stay unauthorized", call ->
            CompletableFuture.completedFuture("leaked"));
    }
}
`;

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
  await mkdir(home);
  await mkdir(cwd);
  await writeFile(join(cwd, ".env"), "AUTODEV3_MODEL=should-not-load\nAUTODEV3_API_KEY=workspace-secret\n");
  const env = {
    PATH: process.env.PATH,
    JAVA_HOME: process.env.JAVA_HOME,
    HOME: home,
    TMPDIR: home,
    AUTODEV3_API_KEY: "cli-secret-value",
  };
  return { root, home, cwd, env };
}

function compileJar(root, className, env) {
  const classes = join(root, className + "-classes");
  execFileSync(jdk("javac"), ["-proc:none", "--release", "17", "-cp", join(install, "lib", "*"),
    "-d", classes, className + ".java"], { cwd: root, env, timeout: 30_000 });
  execFileSync(jdk("jar"), ["--create", "--file", join(root, className + ".jar"), "-C", classes, "."],
    { cwd: root, env, timeout: 30_000 });
}

async function installGranted(root, env) {
  await writeFile(join(root, "CommandExtension.java"), granted);
  const classes = join(root, "CommandExtension-classes");
  await mkdir(join(classes, "META-INF", "services"), { recursive: true });
  await writeFile(join(classes, "META-INF", "services",
    "cc.unitmesh.autodev.host.jvm.plugins.JavaExtension"), "CommandExtension\n");
  compileJar(root, "CommandExtension", env);
  const manifest = join(root, "plugins.json");
  await writeFile(manifest, JSON.stringify({
    plugins: [{ id: "commands", jar: "CommandExtension.jar", commands: ["echo", "who", "boom", "touch"] }],
  }));
  return manifest;
}

test("offline CLI lists and invokes granted plugin commands without a model or session files", async t => {
  const { root, home, cwd, env } = await fixture(t);
  const manifest = await installGranted(root, env);
  const requests = [];
  const server = createServer((request, response) => {
    requests.push(request.url);
    response.writeHead(500).end();
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => { server.closeAllConnections(); server.close(); });
  const offline = {
    ...env,
    AUTODEV3_MODEL: "fixture",
    AUTODEV3_BASE_URL: "http://127.0.0.1:" + server.address().port + "/v1",
  };
  const flags = ["--plugins", manifest, "--workspace", cwd];

  const help = await run(["--help"], { env: offline, cwd: root });
  assert.equal(help.status, 0);
  assert.match(help.out, /--list-commands/);
  assert.match(help.out, /--command/);

  const listed = await run([...flags, "--list-commands"], { env: offline, cwd: root });
  assert.equal(listed.status, 0, listed.err);
  assert.match(listed.out, /^echo\tcommands@1\.2\tEcho arguments$/m);
  assert.match(listed.out, /^who\tcommands@1\.2\tShow host binding$/m);
  assert.doesNotMatch(listed.out + listed.err, /cli-secret-value|workspace-secret|should-not-load/);

  const jsonList = await run([...flags, "--json", "--list-commands"], { env: offline, cwd: root });
  assert.equal(jsonList.status, 0, jsonList.err);
  const catalog = JSON.parse(jsonList.out);
  assert.deepEqual(catalog.commands.map(item => item.name).sort(), ["boom", "echo", "touch", "who"]);
  for (const item of catalog.commands) {
    assert.deepEqual(Object.keys(item).sort(), ["description", "name", "pluginId", "version"]);
    assert.equal(item.pluginId, "commands");
    assert.equal(item.version, "1.2");
  }

  const echoed = await run([...flags, "--command", "echo", "--", "hello", "world"], { env: offline, cwd: root });
  assert.equal(echoed.status, 0, echoed.err);
  assert.equal(echoed.out, "hello world\n");

  const jsonEcho = await run([...flags, "--json", "--command", "echo", "--", "alpha", "beta"], { env: offline, cwd: root });
  assert.equal(jsonEcho.status, 0, jsonEcho.err);
  assert.deepEqual(JSON.parse(jsonEcho.out), { name: "echo", output: "alpha beta" });

  const empty = await run([...flags, "--command", "echo"], { env: offline, cwd: root });
  assert.equal(empty.status, 0, empty.err);
  assert.equal(empty.out, "");

  const who = await run([...flags, "--json", "--command", "who"], { env: offline, cwd: root });
  assert.equal(who.status, 0, who.err);
  const bound = JSON.parse(who.out);
  const [principal, workspace] = bound.output.split("\t");
  assert.equal(workspace, await realpath(cwd));
  assert.equal(typeof principal, "string");
  assert.notEqual(principal, "");

  assert.equal(requests.length, 0);
  assert.equal(await readFile(join(root, "lifecycle"), "utf8"), "activate\ndispose\n".repeat(6));
  await assert.rejects(readdir(join(home, ".autodev3")), { code: "ENOENT" });
  assert.doesNotMatch(listed.out + jsonList.out + echoed.out + jsonEcho.out + who.out, /cli-secret-value/);
});

test("offline CLI keeps command failures, grants and prompt routing separate", async t => {
  const { root, cwd, env } = await fixture(t);
  const manifest = await installGranted(root, env);
  const flags = ["--plugins", manifest, "--workspace", cwd];

  const missing = await run(["--list-commands"], { env, cwd: root });
  assert.equal(missing.status, 2);
  assert.match(missing.err, /--plugins/);

  const unknown = await run([...flags, "--command", "missing"], { env, cwd: root });
  assert.equal(unknown.status, 2, unknown.err);
  assert.match(unknown.err, /未找到已授权的插件命令/);

  const boom = await run([...flags, "--command", "boom"], { env, cwd: root });
  assert.equal(boom.status, 1, boom.err);
  assert.match(boom.err, /boom-failed/);
  const life = await readFile(join(root, "lifecycle"), "utf8");
  assert.equal(life, "activate\ndispose\n".repeat(2));

  const bare = await run([...flags, "--command", "echo", "hello"], { env, cwd: root });
  assert.equal(bare.status, 2);
  assert.match(bare.err, /--command/);

  const mixed = await run([...flags, "--list-commands", "--command", "echo"], { env, cwd: root });
  assert.equal(mixed.status, 2);

  const session = await run([...flags, "--state-dir", join(root, "state"), "--list-commands"], { env, cwd: root });
  assert.equal(session.status, 2);
  assert.match(session.err, /会话文件或模型配置/);

  const acp = await run(["acp", ...flags, "--list-commands"], { env, cwd: root });
  assert.equal(acp.status, 2);

  const prompt = await run([...flags, "--", "/echo", "hello"], { env, cwd: root });
  assert.equal(prompt.status, 2);
  assert.match(prompt.err, /AUTODEV3_MODEL|AUTODEV3_BASE_URL|提示词|模型/);
  await assert.rejects(readFile(join(cwd, "ran-command"), "utf8"), { code: "ENOENT" });

  await writeFile(join(root, "HiddenExtension.java"), hidden);
  const hiddenClasses = join(root, "HiddenExtension-classes");
  await mkdir(join(hiddenClasses, "META-INF", "services"), { recursive: true });
  await writeFile(join(hiddenClasses, "META-INF", "services",
    "cc.unitmesh.autodev.host.jvm.plugins.JavaExtension"), "HiddenExtension\n");
  compileJar(root, "HiddenExtension", env);
  const denied = join(root, "denied.json");
  await writeFile(denied, JSON.stringify({
    plugins: [{ id: "hidden", jar: "HiddenExtension.jar", commands: [] }],
  }));
  const blocked = await run(["--plugins", denied, "--workspace", cwd, "--command", "secret"], { env, cwd: root });
  assert.notEqual(blocked.status, 0, blocked.err);
  assert.doesNotMatch(blocked.out + blocked.err, /leaked/);
});
