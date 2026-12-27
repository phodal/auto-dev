import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createAgentSession as trustedSession } from "../coding-agent/js/trusted-local.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-loader-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function tool(name, execute) {
  return {
    name, label: name, description: name, parameters: { type: "object", properties: {} },
    async execute(id, args, signal, update, context) {
      return execute ? execute(id, args, signal, update, context) : { content: [{ type: "text", text: name }] };
    },
  };
}

async function open(t, resourceLoader, extra = {}) {
  const { session } = await createAgentSession({
    cwd: extra.cwd, model, resourceLoader,
    streamFn() { throw new Error("Unexpected model request"); },
    ...extra,
  });
  t.after(() => session.dispose());
  return session;
}

test("explicit factories install tools, commands and session handlers on a real SDK session", async t => {
  const cwd = await fixture(t);
  const seen = [];
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [
      pi => {
        pi.registerTool(tool("echo_ext", (_id, _args, _signal, _update, context) => ({
          content: [{ type: "text", text: context.cwd }],
        })));
        pi.registerCommand("note", {
          description: "Record a note",
          handler: (args, ctx) => seen.push(["command", args, ctx.cwd]),
        });
        pi.on("session_start", event => seen.push(["start", event.reason]));
      },
    ],
  });
  const session = await open(t, loader, { cwd });
  assert.equal(session.getToolDefinition("echo_ext").name, "echo_ext");
  const echo = session.agent.state.tools.find(item => item.name === "echo_ext");
  assert.equal((await echo.execute("call", {})).content[0].text, cwd);
  await session.bindExtensions({});
  assert.deepEqual(seen, [["start", "startup"]]);
  assert.equal(await session.promptWithResult("/note hello"), "handled");
  assert.deepEqual(seen.at(-1), ["command", "hello", cwd]);
  assert.equal(loader.getExtensions().errors.length, 0);
  assert.equal(loader.getExtensions().extensions[0].path, "<inline:1>");
});

test("named factories keep Pi inline paths and a later factory still loads after a failure", async t => {
  const cwd = await fixture(t);
  let captured;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [
      { name: "broken", factory: pi => {
        captured = pi;
        pi.registerTool(tool("lost"));
        pi.registerProvider("failed-provider", { baseUrl: "https://provider.test/v1" });
        throw new Error("factory failed");
      } },
      { name: "kept", factory: pi => pi.registerTool(tool("kept_tool")) },
    ],
  });
  const result = loader.getExtensions();
  assert.deepEqual(result.errors.map(item => [item.path, item.error]), [["<inline:broken>", "factory failed"]]);
  assert.deepEqual(result.extensions.map(item => item.path), ["<inline:kept>"]);
  assert.equal(result.extensions[0].tools.has("kept_tool"), true);
  assert.equal(result.runtime.pendingProviderRegistrations.length, 0);
  assert.throws(() => captured.registerTool(tool("late")), /no longer active/);
  const session = await open(t, loader, { cwd });
  assert.equal(session.getToolDefinition("lost"), undefined);
  assert.equal(session.getToolDefinition("kept_tool").name, "kept_tool");
});

test("trusted local files load without discovering nearby workspace modules", async t => {
  const cwd = await fixture(t);
  const hidden = join(cwd, "extensions");
  await mkdir(hidden);
  await writeFile(join(hidden, "discovered.mjs"), `
    export default pi => pi.registerTool({
      name: "discovered", label: "discovered", description: "discovered",
      parameters: { type: "object", properties: {} }, execute: async () => ({ content: [] }),
    });
  `);
  const explicit = join(cwd, "explicit.mjs");
  await writeFile(explicit, `
    export default pi => {
      pi.registerTool({
        name: "explicit", label: "explicit", description: "explicit",
        parameters: { type: "object", properties: {} },
        execute: async () => ({ content: [{ type: "text", text: "ok" }] }),
      });
      pi.registerCommand("ping", { handler: async () => {} });
    };
  `);
  const empty = await createExtensionResourceLoader({ cwd });
  assert.deepEqual(empty.getExtensions().extensions, []);
  const loader = await createExtensionResourceLoader({ cwd, paths: [explicit] });
  const session = await open(t, loader, { cwd });
  assert.equal(session.getToolDefinition("explicit").name, "explicit");
  assert.equal(session.getToolDefinition("discovered"), undefined);
  assert.equal(loader.getExtensions().extensions[0].commands.has("ping"), true);
});

test("reload replaces the runtime, drops stale registrations and reports path diagnostics", async t => {
  const cwd = await fixture(t);
  const path = join(cwd, "reload.mjs");
  await writeFile(path, `
    export default pi => pi.registerTool({
      name: "first", label: "first", description: "first",
      parameters: { type: "object", properties: {} }, execute: async () => ({ content: [] }),
    });
  `);
  const loader = await createExtensionResourceLoader({ cwd, paths: [path] });
  const session = await open(t, loader, { cwd });
  await session.bindExtensions({});
  assert.equal(session.getToolDefinition("first").name, "first");
  const previous = loader.getExtensions().runtime;
  await writeFile(path, `
    export default pi => pi.registerTool({
      name: "second", label: "second", description: "second",
      parameters: { type: "object", properties: {} }, execute: async () => ({ content: [] }),
    });
  `);
  await session.reload();
  assert.equal(session.getToolDefinition("first"), undefined);
  assert.equal(session.getToolDefinition("second").name, "second");
  assert.throws(() => previous.refreshTools(), /stale/);
  await writeFile(path, "export default 1;");
  await loader.reload();
  assert.equal(loader.getExtensions().extensions.length, 0);
  assert.match(loader.getExtensions().errors[0].error, /Failed to load extension/);
});

test("invalid tool schemas fail closed and action methods stay unavailable during load", async t => {
  const cwd = await fixture(t);
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [
      pi => pi.registerTool({ name: "noop", execute: async () => ({ content: [] }) }),
      pi => {
        pi.getActiveTools();
      },
      pi => pi.registerCommand("", { handler: async () => {} }),
    ],
  });
  const errors = loader.getExtensions().errors;
  assert.equal(loader.getExtensions().extensions.length, 0);
  assert.match(errors[0].error, /object parameter schema/);
  assert.match(errors[1].error, /runtime not initialized/);
  assert.match(errors[2].error, /non-empty string name/);
  const session = await open(t, loader, { cwd });
  assert.deepEqual(session.getAllTools().map(item => item.name), []);
});

test("trusted-local sessions keep host text resources while installing explicit factories", async t => {
  const cwd = await fixture(t);
  const skillDir = join(cwd, "skills", "inbox");
  await mkdir(skillDir, { recursive: true });
  await writeFile(join(skillDir, "SKILL.md"), "---\nname: inbox\ndescription: Test skill\n---\nInstructions");
  const { session: discovered } = await trustedSession({
    cwd, agentDir: cwd, noTools: "builtin",
  });
  t.after(() => discovered.dispose());
  const loader = await createExtensionResourceLoader({
    cwd, resourceLoader: discovered.resourceLoader,
    factories: [pi => pi.registerTool(tool("from_factory"))],
  });
  const { session } = await trustedSession({
    cwd, agentDir: cwd, noTools: "builtin", resourceLoader: loader, model,
    streamFn() { throw new Error("Unexpected model request"); },
  });
  t.after(() => session.dispose());
  await session.reload();
  assert.ok(session.resourceLoader.getSkills().skills.some(skill => skill.name === "inbox"));
  assert.equal(session.getToolDefinition("from_factory").name, "from_factory");
});

test("a host importer can supply a factory without granting extra module discovery", async t => {
  const cwd = await fixture(t);
  const calls = [];
  const loader = await createExtensionResourceLoader({
    cwd,
    paths: ["bundled"],
    importer: async key => {
      calls.push(key);
      return { default: pi => pi.registerCommand("bundled", { handler: async () => calls.push("ran") }) };
    },
  });
  assert.deepEqual(calls, ["bundled"]);
  const session = await open(t, loader, { cwd });
  await session.bindExtensions({});
  assert.equal(await session.promptWithResult("/bundled"), "handled");
  assert.deepEqual(calls, ["bundled", "ran"]);
});
