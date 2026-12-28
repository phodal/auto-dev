import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { ExtensionRunner, createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const indexMethods = [
  "getExtensionPaths", "getAllRegisteredTools", "getToolDefinition", "resolveToolRenderers",
  "getRegisteredCommands", "getCommand", "getCommandDiagnostics", "getShortcuts", "getShortcutDiagnostics",
  "getMessageRenderer", "getEntryRenderer", "getMarkdownTransformers", "getFlags", "setFlagValue",
  "getFlagValues", "getActiveTools",
];
const defaultKeybindings = {
  "app.interrupt": "escape",
  "app.clear": "ctrl+c",
  "app.exit": "ctrl+d",
  "app.suspend": "ctrl+z",
  "app.thinking.cycle": "shift+tab",
  "app.model.cycleForward": "ctrl+p",
  "app.model.cycleBackward": "shift+ctrl+p",
  "app.model.select": "ctrl+l",
  "app.tools.expand": "ctrl+o",
  "app.thinking.toggle": "ctrl+t",
  "app.editor.external": "ctrl+g",
  "app.message.copy": "ctrl+x",
  "app.message.followUp": "alt+enter",
  "app.clipboard.pasteImage": "ctrl+v",
  "app.session.togglePath": "ctrl+p",
  "tui.input.submit": "enter",
  "tui.select.confirm": "enter",
  "tui.select.cancel": ["escape", "ctrl+c"],
  "tui.input.copy": "ctrl+c",
  "tui.editor.deleteToLineEnd": "ctrl+k",
};

function tool(name, description = name) {
  return {
    name, label: name, description, parameters: { type: "object", properties: {} },
    async execute() { return { content: [{ type: "text", text: "ok" }], details: {} }; },
  };
}

function messages(runner) {
  return runner.getShortcutDiagnostics().map(item => item.message);
}

async function open(t, factories) {
  if (typeof ExtensionRunner !== "function") {
    throw new Error("ExtensionRunner is not exported from coding-agent/js/extensions.mjs");
  }
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-index-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const loader = await createExtensionResourceLoader({ cwd, factories });
  const result = loader.getExtensions();
  const runner = new ExtensionRunner(result.extensions, result.runtime, cwd, {}, {});
  return { cwd, loader, result, runner };
}

async function openSession(t, factories) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-index-session-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const loader = await createExtensionResourceLoader({ cwd, factories });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  const { session } = await createAgentSession({
    cwd, model, resourceLoader: loader,
    streamFn() { throw new Error("Unexpected model request"); },
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  const runner = session.extensionRunner;
  for (const method of indexMethods) {
    if (typeof runner?.[method] !== "function") {
      throw new Error("Production Kotlin session.extensionRunner is missing " + method);
    }
  }
  return { cwd, loader, result, session, runner };
}

test("collects tools from anonymous extensions and keeps the first duplicate", async t => {
  const { runner, result } = await open(t, [
    pi => pi.registerTool(tool("tool_a")),
    pi => pi.registerTool(tool("tool_b")),
    pi => pi.registerTool(tool("shared", "first")),
    pi => pi.registerTool(tool("shared", "second")),
  ]);
  assert.deepEqual(result.extensions.map(item => item.path), ["<inline:1>", "<inline:2>", "<inline:3>", "<inline:4>"]);
  const tools = runner.getAllRegisteredTools();
  assert.deepEqual(tools.map(item => item.definition.name).sort(), ["shared", "tool_a", "tool_b"]);
  assert.equal(tools.find(item => item.definition.name === "shared").definition.description, "first");
  assert.equal(runner.getToolDefinition("tool_a").name, "tool_a");
  assert.equal(runner.getToolDefinition("missing"), undefined);
});

test("collects commands, suffixes duplicates, and looks up by invocation name", async t => {
  const { runner } = await open(t, [
    pi => pi.registerCommand("cmd-a", { description: "A", handler() {} }),
    pi => pi.registerCommand("cmd-b", { description: "B", handler() {} }),
  ]);
  const unique = runner.getRegisteredCommands();
  assert.deepEqual(unique.map(item => item.name).sort(), ["cmd-a", "cmd-b"]);
  assert.deepEqual(unique.map(item => item.invocationName).sort(), ["cmd-a", "cmd-b"]);
  assert.equal(runner.getCommand("cmd-a").description, "A");
  assert.equal(runner.getCommand("missing"), undefined);
  assert.deepEqual(runner.getCommandDiagnostics(), []);
});

test("duplicate anonymous commands keep insertion order and generated suffixes", async t => {
  const { runner, result } = await open(t, [
    pi => pi.registerCommand("shared-cmd", { description: "First command", handler() {} }),
    pi => pi.registerCommand("shared-cmd", { description: "Second command", handler() {} }),
  ]);
  const commands = runner.getRegisteredCommands();
  assert.deepEqual(commands.map(item => item.invocationName), ["shared-cmd:1", "shared-cmd:2"]);
  assert.deepEqual(commands.map(item => item.description), ["First command", "Second command"]);
  assert.deepEqual(commands.map(item => item.sourceInfo.path), ["<inline:1>", "<inline:2>"]);
  assert.equal(result.extensions[0].path, "<inline:1>");
  assert.equal(runner.getCommand("shared-cmd"), undefined);
  assert.equal(runner.getCommand("shared-cmd:1").description, "First command");
  assert.equal(runner.getCommand("shared-cmd:2").description, "Second command");
  assert.deepEqual(runner.getCommandDiagnostics(), []);
});

test("reserved built-in shortcuts are skipped and recorded for the host", async t => {
  const { runner } = await open(t, [
    pi => pi.registerShortcut("ctrl+c", { description: "Conflicts with built-in", handler() {} }),
  ]);
  const shortcuts = runner.getShortcuts(defaultKeybindings);
  assert.equal(shortcuts.has("ctrl+c"), false);
  assert.equal(messages(runner).some(text => text.includes("conflicts with built-in")), true);
  assert.equal(runner.getShortcutDiagnostics()[0].path, "<inline:1>");
});

test("a freed reserved default can be registered after rebinding", async t => {
  const { runner } = await open(t, [
    pi => pi.registerShortcut("ctrl+p", { description: "Uses freed default", handler() {} }),
  ]);
  const shortcuts = runner.getShortcuts({ ...defaultKeybindings, "app.model.cycleForward": "ctrl+n" });
  assert.equal(shortcuts.has("ctrl+p"), true);
  assert.equal(messages(runner).some(text => text.includes("conflicts with built-in")), false);
});

test("non-reserved built-in shortcuts warn and stay available", async t => {
  const { runner } = await open(t, [
    pi => pi.registerShortcut("ctrl+v", { description: "Overrides non-reserved", handler() {} }),
  ]);
  const shortcuts = runner.getShortcuts(defaultKeybindings);
  assert.equal(shortcuts.has("ctrl+v"), true);
  assert.equal(messages(runner).some(text => text.includes("built-in shortcut for app.clipboard.pasteImage")), true);
});

test("rebound reserved keys stay blocked, including shared and multi-key bindings", async t => {
  const rebound = await open(t, [
    pi => pi.registerShortcut("ctrl+x", { description: "Conflicts with rebound reserved", handler() {} }),
  ]);
  assert.equal(rebound.runner.getShortcuts({ ...defaultKeybindings, "app.interrupt": "ctrl+x" }).has("ctrl+x"), false);
  assert.equal(messages(rebound.runner).some(text => text.includes("conflicts with built-in")), true);

  const shared = await open(t, [
    pi => pi.registerShortcut("ctrl+p", { description: "Conflicts with shared reserved default", handler() {} }),
  ]);
  assert.equal(shared.runner.getShortcuts(defaultKeybindings).has("ctrl+p"), false);

  const multi = await open(t, [
    pi => pi.registerShortcut("ctrl+y", { description: "Conflicts with multi-key reserved", handler() {} }),
  ]);
  const reserved = multi.runner.getShortcuts({ ...defaultKeybindings, "app.clear": ["ctrl+x", "ctrl+y"] });
  assert.equal(reserved.has("ctrl+y"), false);

  const allowed = await open(t, [
    pi => pi.registerShortcut("ctrl+y", { description: "Overrides multi-key non-reserved", handler() {} }),
  ]);
  const openKeys = allowed.runner.getShortcuts({
    ...defaultKeybindings, "app.clipboard.pasteImage": ["ctrl+x", "ctrl+y"],
  });
  assert.equal(openKeys.has("ctrl+y"), true);
  assert.equal(messages(allowed.runner).some(text => text.includes("built-in shortcut for app.clipboard.pasteImage")), true);
});

test("later anonymous extension wins a shared shortcut", async t => {
  const { runner } = await open(t, [
    pi => pi.registerShortcut("ctrl+shift+x", { description: "First extension", handler() {} }),
    pi => pi.registerShortcut("CTRL+SHIFT+X", { description: "Second extension", handler() {} }),
  ]);
  const shortcuts = runner.getShortcuts(defaultKeybindings);
  assert.equal(shortcuts.has("ctrl+shift+x"), true);
  assert.equal(shortcuts.get("ctrl+shift+x").description, "Second extension");
  assert.equal(shortcuts.get("ctrl+shift+x").extensionPath, "<inline:2>");
  assert.equal(messages(runner).some(text => text.includes("shortcut conflict")), true);
});

test("flags keep the first registration and setFlagValue writes the shared runtime", async t => {
  const { runner, result } = await open(t, [
    pi => pi.registerFlag("shared-flag", { description: "first", type: "boolean", default: true }),
    pi => {
      pi.registerFlag("shared-flag", { description: "second", type: "boolean", default: false });
      pi.registerFlag("my-flag", { description: "My flag", type: "boolean" });
    },
  ]);
  const flags = runner.getFlags();
  assert.equal(flags.has("my-flag"), true);
  assert.equal(flags.get("shared-flag").description, "first");
  assert.equal(result.runtime.flagValues.get("shared-flag"), true);
  runner.setFlagValue("--test-flag", true);
  assert.equal(result.runtime.flagValues.get("--test-flag"), true);
  assert.equal(runner.getFlagValues().get("--test-flag"), true);
});

test("message, entry, markdown and tool renderers follow load order", async t => {
  const renderCall = () => ({ render: () => [], invalidate() {} });
  const { runner } = await open(t, [
    pi => {
      pi.registerMessageRenderer("my-type", () => "first-message");
      pi.registerEntryRenderer("my-entry", () => "first-entry");
      pi.registerMarkdownTransformer(markdown => markdown + " default");
      pi.registerToolRenderer((toolName, next) => (toolName === "a" ? { renderCall } : next()));
    },
    pi => {
      pi.registerMessageRenderer("my-type", () => "second-message");
      pi.registerEntryRenderer("my-entry", () => "second-entry");
      pi.registerMarkdownTransformer(markdown => markdown + " opt-in", {
        messageTypes: ["assistant", "changelog"],
      });
      pi.registerToolRenderer((_toolName, next) => next() ?? { renderShell: "self" });
    },
  ]);
  assert.equal(runner.getMessageRenderer("my-type")(), "first-message");
  assert.equal(runner.getMessageRenderer("not-exists"), undefined);
  assert.equal(runner.getEntryRenderer("my-entry")(), "first-entry");
  assert.equal(runner.getEntryRenderer("not-exists"), undefined);
  const transformers = runner.getMarkdownTransformers();
  assert.equal(transformers.length, 2);
  const apply = messageType => transformers.reduce(
    (markdown, transformer) => transformer(markdown, { messageType, isStreaming: false, availableWidth: 80 }),
    "text",
  );
  assert.equal(apply("user"), "text default");
  assert.equal(apply("assistant-thinking"), "text default");
  assert.equal(apply("assistant"), "text default opt-in");
  assert.equal(apply("changelog"), "text opt-in");
  assert.equal(apply("custom"), "text");
  assert.deepEqual(runner.resolveToolRenderers("a", () => undefined), { renderCall });
  assert.deepEqual(runner.resolveToolRenderers("b", () => undefined), { renderShell: "self" });
  assert.deepEqual(runner.resolveToolRenderers("b", () => ({ renderCall })), { renderCall });
});

test("session runner lists the same tools, commands, flags and active tools as Pi", async t => {
  const { runner, result, session } = await openSession(t, [
    pi => {
      pi.registerTool(tool("tool_a"));
      pi.registerCommand("cmd-a", { description: "A", handler() {} });
      pi.registerFlag("shared-flag", { description: "first", type: "boolean", default: true });
    },
    pi => {
      pi.registerTool(tool("shared", "second"));
      pi.registerTool(tool("tool_b"));
      pi.registerCommand("shared-cmd", { description: "First command", handler() {} });
      pi.registerFlag("shared-flag", { description: "second", type: "boolean", default: false });
      pi.registerFlag("my-flag", { description: "My flag", type: "boolean" });
    },
    pi => pi.registerCommand("shared-cmd", { description: "Second command", handler() {} }),
    pi => pi.registerTool(tool("shared", "first-wins-later")),
  ]);
  assert.deepEqual(runner.getExtensionPaths(), ["<inline:1>", "<inline:2>", "<inline:3>", "<inline:4>"]);
  assert.deepEqual(result.extensions.map(item => item.path), runner.getExtensionPaths());
  const tools = runner.getAllRegisteredTools();
  assert.deepEqual(tools.map(item => item.definition.name).sort(), ["shared", "tool_a", "tool_b"]);
  assert.equal(tools.find(item => item.definition.name === "shared").definition.description, "second");
  assert.equal(runner.getToolDefinition("tool_a").name, "tool_a");
  assert.equal(runner.getToolDefinition("missing"), undefined);
  const commands = runner.getRegisteredCommands();
  assert.deepEqual(commands.map(item => item.invocationName), ["cmd-a", "shared-cmd:1", "shared-cmd:2"]);
  assert.equal(runner.getCommand("cmd-a").description, "A");
  assert.equal(runner.getCommand("shared-cmd"), undefined);
  assert.equal(runner.getCommand("shared-cmd:2").description, "Second command");
  assert.deepEqual(runner.getCommandDiagnostics(), []);
  const flags = runner.getFlags();
  assert.equal(flags.get("shared-flag").description, "first");
  assert.equal(flags.has("my-flag"), true);
  runner.setFlagValue("--test-flag", true);
  assert.equal(result.runtime.flagValues.get("--test-flag"), true);
  assert.equal(runner.getFlagValues().get("--test-flag"), true);
  assert.equal(runner.getActiveTools().includes("tool_a"), true);
  assert.equal(session.getActiveToolNames().includes("tool_a"), true);
});

test("session runner applies the same shortcut, renderer and markdown rules as Pi", async t => {
  const renderCall = () => ({ render: () => [], invalidate() {} });
  const { runner } = await openSession(t, [
    pi => {
      pi.registerShortcut("ctrl+c", { description: "Conflicts with built-in", handler() {} });
      pi.registerShortcut("ctrl+shift+x", { description: "First extension", handler() {} });
      pi.registerMessageRenderer("my-type", () => "first-message");
      pi.registerEntryRenderer("my-entry", () => "first-entry");
      pi.registerMarkdownTransformer(markdown => markdown + " default");
      pi.registerToolRenderer((toolName, next) => (toolName === "a" ? { renderCall } : next()));
    },
    pi => {
      pi.registerShortcut("CTRL+SHIFT+X", { description: "Second extension", handler() {} });
      pi.registerMessageRenderer("my-type", () => "second-message");
      pi.registerEntryRenderer("my-entry", () => "second-entry");
      pi.registerMarkdownTransformer(markdown => markdown + " opt-in", {
        messageTypes: ["assistant", "changelog"],
      });
      pi.registerToolRenderer((_toolName, next) => next() ?? { renderShell: "self" });
    },
  ]);
  const shortcuts = runner.getShortcuts(defaultKeybindings);
  assert.equal(shortcuts.has("ctrl+c"), false);
  assert.equal(messages(runner).some(text => text.includes("conflicts with built-in")), true);
  assert.equal(shortcuts.get("ctrl+shift+x").description, "Second extension");
  assert.equal(runner.getMessageRenderer("my-type")(), "first-message");
  assert.equal(runner.getEntryRenderer("my-entry")(), "first-entry");
  const transformers = runner.getMarkdownTransformers();
  const apply = messageType => transformers.reduce(
    (markdown, transformer) => transformer(markdown, { messageType, isStreaming: false, availableWidth: 80 }),
    "text",
  );
  assert.equal(apply("user"), "text default");
  assert.equal(apply("assistant"), "text default opt-in");
  assert.equal(apply("custom"), "text");
  assert.deepEqual(runner.resolveToolRenderers("a", () => undefined), { renderCall });
  assert.deepEqual(runner.resolveToolRenderers("b", () => undefined), { renderShell: "self" });
});

test("stale session runner cannot query index methods after reload", async t => {
  const { session, runner } = await openSession(t, [
    pi => {
      pi.registerTool(tool("tool_a"));
      pi.registerCommand("cmd-a", { description: "A", handler() {} });
      pi.registerFlag("my-flag", { description: "My flag", type: "boolean" });
    },
  ]);
  const previous = runner;
  await session.reload();
  await session.bindExtensions({});
  assert.throws(() => previous.getAllRegisteredTools(), /stale/);
  assert.throws(() => previous.getFlags(), /stale/);
  assert.throws(() => previous.getShortcuts(defaultKeybindings), /stale/);
  assert.throws(() => previous.getActiveTools(), /stale/);
  assert.equal(session.extensionRunner.getToolDefinition("tool_a").name, "tool_a");
  assert.equal(session.extensionRunner.getCommand("cmd-a").description, "A");
});
