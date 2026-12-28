import assert from "node:assert/strict";
import { mkdir, mkdtemp, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { basename, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { discoverAndLoadExtensions, loadExtensions } from "../coding-agent/js/trusted-extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

const commandExt = `
  export default pi => pi.registerCommand("test", { handler: async () => {} });
`;

function toolExt(name) {
  return `
    export default pi => pi.registerTool({
      name: ${JSON.stringify(name)}, label: ${JSON.stringify(name)}, description: ${JSON.stringify(name)},
      parameters: { type: "object", properties: {} },
      execute: async () => ({ content: [{ type: "text", text: "ok" }] }),
    });
  `;
}

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, "sdk-extension-discovery-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  return { root, cwd, agentDir };
}

async function open(t, resourceLoader, cwd) {
  const { session } = await createAgentSession({
    cwd, model, resourceLoader,
    streamFn() { throw new Error("Unexpected model request"); },
  });
  t.after(() => session.dispose());
  return session;
}

test("default loaders and importing trusted-extensions do not discover local directories", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "hidden.mjs"), toolExt("hidden"));
  await writeFile(join(cwd, ".pi", "extensions", "project.mjs"), toolExt("project"));
  const empty = await createExtensionResourceLoader({ cwd });
  assert.deepEqual(empty.getExtensions().extensions, []);
  await empty.dispose();
  const explicit = await loadExtensions([], cwd);
  assert.deepEqual(explicit.extensions, []);
  await explicit.dispose();
});

test("discoverAndLoadExtensions requires explicit cwd and agentDir", async () => {
  await assert.rejects(discoverAndLoadExtensions([], "", "agent"), /cwd is required/);
  await assert.rejects(discoverAndLoadExtensions([], "project", ""), /agentDir is required/);
});

test("discovers real JS and TS files from agent and project directories", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "agent.mjs"), commandExt);
  await writeFile(join(agentDir, "extensions", "typed.ts"), `
    const name: string = "typed";
    export default (pi: { registerCommand: Function }) => {
      pi.registerCommand(name, { handler: async () => {} });
    };
  `);
  await writeFile(join(cwd, ".pi", "extensions", "project.js"), commandExt);
  await writeFile(join(cwd, "package.json"), JSON.stringify({ type: "module" }));
  const result = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => result.dispose());
  assert.equal(result.errors.length, 0);
  assert.deepEqual(result.extensions.map(item => basename(item.path)).sort(), ["agent.mjs", "project.js", "typed.ts"]);
  assert.equal(result.extensions.every(item => item.commands.has("test") || item.commands.has("typed")), true);
});

test("directory rules prefer pi manifest, then index.ts, and do not recurse", async t => {
  const { cwd, agentDir } = await fixture(t);
  const ext = join(agentDir, "extensions");
  await mkdir(join(ext, "with-index"));
  await writeFile(join(ext, "with-index", "index.ts"), toolExt("from-index"));
  await writeFile(join(ext, "with-index", "index.js"), toolExt("from-js"));
  await mkdir(join(ext, "with-manifest", "src"), { recursive: true });
  await writeFile(join(ext, "with-manifest", "index.ts"), toolExt("from-index"));
  await writeFile(join(ext, "with-manifest", "src", "main.ts"), toolExt("from-custom"));
  await writeFile(join(ext, "with-manifest", "package.json"), JSON.stringify({
    pi: { extensions: ["./src/main.ts"] },
  }));
  await mkdir(join(ext, "ignored"));
  await writeFile(join(ext, "ignored", "helper.ts"), toolExt("helper"));
  await mkdir(join(ext, "container", "nested"), { recursive: true });
  await writeFile(join(ext, "container", "nested", "index.ts"), toolExt("nested"));
  await mkdir(join(ext, "tilde-package", "~"), { recursive: true });
  await writeFile(join(ext, "tilde-package", "~entry.ts"), toolExt("tilde-direct"));
  await writeFile(join(ext, "tilde-package", "~", "entry.ts"), toolExt("tilde-slash"));
  await writeFile(join(ext, "tilde-package", "package.json"), JSON.stringify({
    pi: { extensions: ["~entry.ts", "~/entry.ts"] },
  }));
  const result = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => result.dispose());
  assert.equal(result.errors.length, 0);
  const tools = result.extensions.flatMap(item => [...item.tools.keys()]).sort();
  assert.deepEqual(tools, ["from-custom", "from-index", "tilde-direct", "tilde-slash"]);
  assert.equal(result.extensions.some(item => item.path.includes("index.ts") && item.path.includes("with-index")), true);
});

test("invalid package.json falls back to index and escaped manifest paths stay unloaded", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const pack = join(agentDir, "extensions", "broken-manifest");
  await mkdir(pack);
  await writeFile(join(pack, "index.mjs"), toolExt("from-index"));
  await writeFile(join(pack, "package.json"), "{");
  await writeFile(join(root, "escaped.mjs"), toolExt("escaped"));
  const escapePack = join(agentDir, "extensions", "escape-manifest");
  await mkdir(escapePack);
  await writeFile(join(escapePack, "package.json"), JSON.stringify({
    pi: { extensions: ["../../../escaped.mjs"] },
  }));
  const result = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => result.dispose());
  assert.equal(result.errors.length, 0);
  assert.deepEqual(result.extensions.flatMap(item => [...item.tools.keys()]), ["from-index"]);
});

test("configured symlink to a discovered extension loads once", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const extensionPath = join(agentDir, "extensions", "foo.ts");
  const aliasPath = join(root, "alias.ts");
  await writeFile(extensionPath, commandExt);
  await symlink(extensionPath, aliasPath);
  const result = await discoverAndLoadExtensions([aliasPath], cwd, agentDir);
  t.after(() => result.dispose());
  assert.equal(result.errors.length, 0);
  assert.deepEqual(result.extensions.map(item => item.path), [extensionPath]);
});

test("loadExtensions only loads explicit files", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "discovered.mjs"), toolExt("discovered"));
  const explicitPath = join(cwd, "explicit.mjs");
  await writeFile(explicitPath, toolExt("explicit"));
  const result = await loadExtensions([explicitPath], cwd);
  t.after(() => result.dispose());
  assert.equal(result.errors.length, 0);
  assert.equal(result.extensions.length, 1);
  assert.equal(result.extensions[0].tools.has("explicit"), true);
  assert.equal(result.extensions[0].tools.has("discovered"), false);
});

test("failed discovery load rolls back and dispose releases survivors", async t => {
  const { cwd, agentDir } = await fixture(t);
  const marker = join(cwd, "life.txt");
  await writeFile(marker, "");
  await writeFile(join(agentDir, "extensions", "bad.mjs"), `
    import { appendFileSync } from "node:fs";
    export default pi => {
      pi.onDispose(() => appendFileSync(${JSON.stringify(marker)}, "rollback\\n"));
      pi.registerTool({
        name: "lost", label: "lost", description: "lost",
        parameters: { type: "object", properties: {} },
        execute: async () => ({ content: [] }),
      });
      throw new Error("Initialization failed!");
    };
  `);
  await writeFile(join(agentDir, "extensions", "good.mjs"), `
    import { appendFileSync } from "node:fs";
    export default pi => {
      pi.onDispose(() => appendFileSync(${JSON.stringify(marker)}, "dispose\\n"));
      pi.registerCommand("kept", { handler: async () => {} });
    };
  `);
  const result = await discoverAndLoadExtensions([], cwd, agentDir);
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0].error, /Initialization failed!/);
  assert.deepEqual(result.extensions.map(item => basename(item.path)), ["good.mjs"]);
  assert.equal(await readFile(marker, "utf8"), "rollback\n");
  const session = await open(t, result.loader, cwd);
  assert.equal(session.getToolDefinition("lost"), undefined);
  await result.dispose();
  assert.equal(await readFile(marker, "utf8"), "rollback\ndispose\n");
});

test("discovered input handlers run on a real session", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "input.ts"), `
    export default (pi: { on: Function }) => {
      pi.on("input", async (event: { text: string }) => ({ action: "transform", text: "T:" + event.text }));
    };
  `);
  const result = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => result.dispose());
  const session = await open(t, result.loader, cwd);
  await session.bindExtensions({});
  assert.deepEqual(await session.extensionRunner.emitInput("hi", undefined, "interactive"), {
    action: "transform", text: "T:hi", images: undefined,
  });
});

test("host importer is used and Pi package aliases are not installed", async t => {
  const { cwd, agentDir } = await fixture(t);
  const calls = [];
  const imported = await loadExtensions(["bundled"], cwd, {
    importer: async key => {
      calls.push(key);
      return { default: pi => pi.registerCommand("bundled", { handler: async () => {} }) };
    },
  });
  t.after(() => imported.dispose());
  assert.deepEqual(calls, ["bundled"]);
  assert.equal(imported.extensions[0].commands.has("bundled"), true);

  await writeFile(join(agentDir, "extensions", "pi-self.mjs"), `
    import { getAgentDir } from "@earendil-works/pi-coding-agent";
    void getAgentDir;
    export default pi => pi.registerCommand("test", { handler: async () => {} });
  `);
  const denied = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => denied.dispose());
  assert.equal(denied.extensions.length, 0);
  assert.equal(denied.errors.length, 1);
  assert.match(denied.errors[0].error, /Failed to load extension/);
});

test("invalid extension source is reported and later files still load", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "aaa-invalid.ts"), "this is not valid typescript export");
  await writeFile(join(agentDir, "extensions", "zzz-ok.mjs"), commandExt);
  const result = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => result.dispose());
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0].path, /aaa-invalid\.ts/);
  assert.deepEqual(result.extensions.map(item => basename(item.path)), ["zzz-ok.mjs"]);
});
