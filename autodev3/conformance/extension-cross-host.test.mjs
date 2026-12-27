import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { cp, mkdir, mkdtemp, realpath, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ExtensionHost } from "../host/js/index.mjs";

const install = fileURLToPath(new URL("../cli/build/install/autodev3/", import.meta.url));
const executable = join(install, "bin", "autodev3");
const example = fileURLToPath(new URL("../examples/plugins/java-command/", import.meta.url));
const scratchRoot = fileURLToPath(new URL("../../build/extension-cross-host/", import.meta.url));
const model = { id: "fixture", api: "in-memory", provider: "local" };
const echo = {
  name: "echo", description: "Return the command arguments", pluginId: "commands", version: "1.0",
};
const inputs = [
  { argv: [], args: "" },
  { argv: ["hello"], args: "hello" },
  { argv: ["hello", "world"], args: "hello world" },
  { argv: ["  padded  "], args: "  padded  " },
  { argv: ["a  b"], args: "a  b" },
  { argv: ["   "], args: "   " },
];

async function run(args, cwd) {
  const child = spawn(executable, args, { timeout: 30_000, cwd });
  let out = "", err = "";
  child.stdout.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr.setEncoding("utf8").on("data", part => { err += part; });
  child.stdin.end("");
  const [status] = await once(child, "close");
  return { status, out, err };
}

async function fixture(t, commands = ["echo"]) {
  await mkdir(scratchRoot, { recursive: true });
  const root = await mkdtemp(join(scratchRoot, "case-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const workspace = join(root, "workspace");
  const link = join(root, "workspace-link");
  await mkdir(workspace);
  await symlink(workspace, link);
  const classes = join(root, "classes");
  await mkdir(classes);
  execFileSync("javac", ["-proc:none", "--release", "17", "-cp", join(install, "lib", "*"),
    "-d", classes, join(example, "CommandExtension.java")], { timeout: 30_000 });
  await cp(join(example, "META-INF"), join(classes, "META-INF"), { recursive: true });
  execFileSync("jar", ["--create", "--file", join(root, "java-command.jar"), "-C", classes, "."],
    { timeout: 30_000 });
  const manifest = join(root, "plugins.json");
  await writeFile(manifest, JSON.stringify({
    plugins: [{ id: "commands", jar: "java-command.jar", commands }],
  }));
  return { root, workspace: await realpath(workspace), link: await realpath(link), manifest };
}

function openHost(t, cwd, commands = ["echo"]) {
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd, model,
    streamFn() { throw new Error("Unexpected model request"); },
    pluginGrants: [{ id: "commands", commands }],
  });
  t.after(() => host.close());
  return host;
}

async function loadEcho(host, name = "echo") {
  await host.reload([{
    id: "commands", version: "1.0",
    factory(api) {
      api.registerCommand(name, {
        description: echo.description,
        handler: (args, ctx) => args === "" ? ctx.cwd : args,
      });
    },
  }]);
}

test("JVM JAR CLI and JS host share the same echo command matrix", async t => {
  const { root, workspace, link, manifest } = await fixture(t);
  assert.equal(link, workspace);
  const flags = ["--plugins", manifest, "--workspace", join(root, "workspace-link"), "--json"];
  const listed = await run([...flags, "--list-commands"], root);
  assert.equal(listed.status, 0, listed.err);
  const catalog = JSON.parse(listed.out).commands;
  const host = openHost(t, workspace);
  await loadEcho(host);
  assert.deepEqual(catalog, [echo]);
  assert.deepEqual([...host.commands], catalog);
  assert.equal(Object.isFrozen(host.commands), true);

  for (const item of inputs) {
    const cliArgs = item.argv.length
      ? [...flags, "--command", "echo", "--", ...item.argv]
      : [...flags, "--command", "echo"];
    const cli = await run(cliArgs, root);
    assert.equal(cli.status, 0, cli.err);
    const expected = item.args === "" ? workspace : item.args;
    assert.deepEqual(JSON.parse(cli.out), { name: "echo", output: expected });
    assert.equal(await host.invokeCommand("echo", item.args), expected);
  }

  const missing = await run([...flags, "--command", "missing"], root);
  assert.equal(missing.status, 2, missing.err);
  assert.equal(missing.out, "");
  await assert.rejects(host.invokeCommand("missing"), /command|unknown|not|found/i);
});

test("both hosts reject ungranted, unknown and invalid command names", async t => {
  const granted = await fixture(t);
  const denied = await fixture(t, []);
  const flags = ["--plugins", denied.manifest, "--workspace", denied.workspace, "--json"];
  const blocked = await run([...flags, "--list-commands"], denied.root);
  assert.notEqual(blocked.status, 0, blocked.err);
  assert.equal(blocked.out, "");
  const invokeDenied = await run([...flags, "--command", "echo"], denied.root);
  assert.notEqual(invokeDenied.status, 0, invokeDenied.err);
  assert.doesNotMatch(invokeDenied.out, new RegExp(denied.workspace.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")));

  const host = openHost(t, granted.workspace, []);
  await assert.rejects(loadEcho(host), /not granted|Command not granted/);
  assert.deepEqual([...host.commands], []);

  const invalidGrant = await fixture(t, ["echo cmd"]);
  const invalidCli = await run([
    "--plugins", invalidGrant.manifest, "--workspace", invalidGrant.workspace, "--json", "--list-commands",
  ], invalidGrant.root);
  assert.equal(invalidCli.status, 2, invalidCli.err);
  assert.throws(() => openHost(t, granted.workspace, ["echo cmd"]), /Invalid command name|command/i);

  const named = openHost(t, granted.workspace);
  await assert.rejects(loadEcho(named, "echo cmd"), /Invalid command name|non-empty/);
  await assert.rejects(loadEcho(named, ""), /non-empty string name/);
  await loadEcho(named);
  await assert.rejects(named.invokeCommand("echo cmd"), /Invalid command name|command/i);
  assert.equal(await named.invokeCommand("echo", "keep"), "keep");
});
