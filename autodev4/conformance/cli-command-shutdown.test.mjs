import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const scratchRoot = fileURLToPath(new URL("../../build/cli-command-shutdown/", import.meta.url));
const jdk = command => process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", command) : command;
const unix = process.platform !== "win32";

const extension = String.raw`
import cc.unitmesh.autodev.host.jvm.plugins.*;
import java.nio.file.*;
import java.util.concurrent.*;

public final class HangExtension implements JavaExtension {
    public String id() { return "hang"; }
    public String version() { return "1"; }

    private static void mark(Path path, String line) {
        try {
            Files.writeString(path, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
    }

    public void activate(JavaExtensionApi api) {
        Path workspace = Path.of(api.getBinding().getWorkspace());
        Path life = workspace.resolveSibling("lifecycle");
        mark(life, "activate");
        api.onDispose(() -> mark(life, "dispose"));
        api.registerCommand("echo", "Echo", call ->
            CompletableFuture.completedFuture(call.getArgs()));
        api.registerCommand("hang", "Wait until aborted", call -> {
            CompletableFuture<String> future = new CompletableFuture<>();
            Thread worker = new Thread(() -> {
                mark(life, call.isAborted() ? "started-aborted" : "started");
                try {
                    while (!call.isAborted()) Thread.sleep(5);
                    mark(life, "aborted");
                    future.complete("stopped");
                } catch (Exception failure) {
                    future.completeExceptionally(failure);
                }
            }, "hang-command");
            worker.start();
            return future;
        });
    }
}
`;

async function fixture(t) {
  await mkdir(scratchRoot, { recursive: true });
  const root = await mkdtemp(join(scratchRoot, "case-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const home = join(root, "home");
  const cwd = join(root, "workspace");
  await mkdir(home);
  await mkdir(cwd);
  const env = {
    PATH: process.env.PATH,
    JAVA_HOME: process.env.JAVA_HOME,
    HOME: home,
    TMPDIR: home,
  };
  await writeFile(join(root, "HangExtension.java"), extension);
  const classes = join(root, "classes");
  await mkdir(join(classes, "META-INF", "services"), { recursive: true });
  await writeFile(join(classes, "META-INF", "services",
    "cc.unitmesh.autodev.host.jvm.plugins.JavaExtension"), "HangExtension\n");
  execFileSync(jdk("javac"), ["-proc:none", "--release", "17", "-cp", join(install, "lib", "*"),
    "-d", classes, "HangExtension.java"], { cwd: root, env, timeout: 30_000 });
  execFileSync(jdk("jar"), ["--create", "--file", join(root, "HangExtension.jar"), "-C", classes, "."],
    { cwd: root, env, timeout: 30_000 });
  const manifest = join(root, "plugins.json");
  await writeFile(manifest, JSON.stringify({
    plugins: [{ id: "hang", jar: "HangExtension.jar", commands: ["echo", "hang"] }],
  }));
  return { root, cwd, env, manifest, life: join(root, "lifecycle") };
}

async function run(args, extra) {
  const child = spawn(executable, args, { timeout: 30_000, env: extra.env, cwd: extra.cwd });
  let out = "", err = "";
  child.stdout.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr.setEncoding("utf8").on("data", part => { err += part; });
  child.stdin.end("");
  const [status] = await once(child, "close");
  return { status, out, err };
}

async function waitFor(path, text, ms = 8_000) {
  const started = Date.now();
  while (Date.now() - started < ms) {
    try {
      if ((await readFile(path, "utf8")).includes(text)) return;
    } catch {}
    await new Promise(resolve => setTimeout(resolve, 40));
  }
  assert.fail("Timed out waiting for " + text + " in " + path);
}

test("offline CLI command still disposes the Java extension on the normal path", async t => {
  const f = await fixture(t);
  const echoed = await run(["--plugins", f.manifest, "--workspace", f.cwd, "--command", "echo", "--", "ok"], f);
  assert.equal(echoed.status, 0, echoed.err);
  assert.equal(echoed.out, "ok\n");
  assert.equal(await readFile(f.life, "utf8"), "activate\ndispose\n");
});

test("Unix SIGINT during an offline Java command sets isAborted and disposes the JAR", { skip: !unix }, async t => {
  const f = await fixture(t);
  const child = spawn(executable, ["--plugins", f.manifest, "--workspace", f.cwd, "--command", "hang"], {
    cwd: f.root, env: f.env, stdio: ["ignore", "pipe", "pipe"],
  });
  let out = "", err = "";
  child.stdout.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr.setEncoding("utf8").on("data", part => { err += part; });
  const closed = once(child, "close");
  t.after(() => { if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL"); });
  await waitFor(f.life, "started");
  assert.equal(child.kill("SIGINT"), true);
  await waitFor(f.life, "aborted", 4_000);
  const finished = await Promise.race([
    closed,
    new Promise((_, reject) => setTimeout(() => reject(new Error("CLI did not exit after SIGINT\n" + err + out)), 5_000)),
  ]);
  const life = await readFile(f.life, "utf8");
  assert.match(life, /activate/);
  assert.match(life, /started/);
  assert.match(life, /aborted/);
  assert.match(life, /dispose/);
  assert.doesNotMatch(out + err, /AUTODEV3_API_KEY|cli-secret/);
  assert.ok(finished[0] === 130 || finished[0] === 1 || finished[0] === 0 || finished[1] === "SIGINT",
    "unexpected exit " + JSON.stringify(finished) + "\n" + err + out);
});
