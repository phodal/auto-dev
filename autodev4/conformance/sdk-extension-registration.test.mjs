import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import {
  createExtensionResourceLoader, createExtensionRuntime, loadExtensionFromFactory,
} from "../coding-agent/js/extensions.mjs";

if (typeof JsExtensionLoader !== "function" || typeof jsLoadExtensionFromFactory !== "function") {
  throw new Error("Compiled Kotlin extension loader is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const declaredApiKeys = [
  "appendEntry", "appendUsage", "events", "getActiveTools", "getAllTools", "getCommands", "getFlag",
  "getMcpServers", "getPendingNamespaces", "getSessionName", "getSettings", "getThinkingLevel", "on", "onDispose", "registerCommand", "registerEntryRenderer",
  "registerFlag", "registerMarkdownTransformer", "registerMcpServer", "registerMessageRenderer", "registerPendingNamespace", "registerProvider", "registerShortcut",
  "registerTool", "registerToolRenderer", "registerVirtualModel", "sendMessage", "sendUserMessage", "setActiveTools", "setFlag",
  "setLabel", "setModel", "setSessionName", "setThinkingLevel", "unregisterMcpServer", "unregisterProvider", "unregisterVirtualModel",
];

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-registration-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function bus() {
  const listeners = new Map();
  return {
    on(channel, handler) {
      const list = listeners.get(channel) ?? [];
      list.push(handler);
      listeners.set(channel, list);
      return () => listeners.set(channel, (listeners.get(channel) ?? []).filter(item => item !== handler));
    },
    emit(channel, data) {
      for (const handler of [...(listeners.get(channel) ?? [])]) handler(data);
    },
    count(channel) { return (listeners.get(channel) ?? []).length; },
  };
}

async function load(options) {
  const loader = new JsExtensionLoader(options);
  await loader.reload();
  return loader;
}

test("factory registers Pi shortcut, renderer and markdown records without changing the declared API keys", async t => {
  const cwd = await fixture(t);
  const shortcut = { description: "Open", handler() {} };
  const messageRenderer = () => null;
  const entryRenderer = () => null;
  const markdown = text => text + "!";
  let api;
  const loader = await load({
    cwd,
    factories: [pi => {
      api = pi;
      assert.deepEqual(Object.keys(pi).sort(), declaredApiKeys);
      assert.equal(typeof pi.registerShortcut, "function");
      assert.equal(typeof pi.registerMessageRenderer, "function");
      assert.equal(typeof pi.registerMarkdownTransformer, "function");
      assert.equal(typeof pi.registerEntryRenderer, "function");
      assert.equal(typeof pi.setFlag, "function");
      pi.registerShortcut("ctrl+t", shortcut);
      pi.registerMessageRenderer("my-type", messageRenderer);
      pi.registerEntryRenderer("my-entry", entryRenderer);
      pi.registerMarkdownTransformer(markdown);
      pi.on("session_start", () => {});
    }],
  });
  t.after(() => loader.dispose());
  assert.deepEqual(loader.getExtensions().errors, []);
  const extension = loader.getExtensions().extensions[0];
  assert.equal(extension.shortcuts instanceof Map, true);
  assert.deepEqual(extension.shortcuts.get("ctrl+t"), {
    shortcut: "ctrl+t", extensionPath: "<inline:1>", ...shortcut,
  });
  assert.equal(extension.messageRenderers.get("my-type"), messageRenderer);
  assert.equal(extension.entryRenderers instanceof Map, true);
  assert.equal(extension.entryRenderers.get("my-entry"), entryRenderer);
  assert.equal(extension.markdownTransformer.transformer, markdown);
  assert.equal(extension.markdownTransformer.messageTypes instanceof Set, true);
  assert.deepEqual([...extension.markdownTransformer.messageTypes], ["user", "assistant", "assistant-thinking"]);
  assert.equal(extension.handlers.get("session_start").length, 1);
  assert.deepEqual(extension.sourceInfo, {
    path: "<inline:1>", source: "inline", scope: "temporary", origin: "top-level",
  });
  assert.equal(typeof api.registerTool, "function");
});

test("markdown transformers keep custom messageTypes and later registration replaces the record", async t => {
  const cwd = await fixture(t);
  const first = text => text + " first";
  const second = text => text + " second";
  const loader = await load({
    cwd,
    factories: [pi => {
      pi.registerMarkdownTransformer(first, { messageTypes: ["assistant", "changelog"] });
      pi.registerMarkdownTransformer(second, { messageTypes: ["custom"] });
    }],
  });
  t.after(() => loader.dispose());
  assert.deepEqual(loader.getExtensions().errors, []);
  const record = loader.getExtensions().extensions[0].markdownTransformer;
  assert.equal(record.transformer, second);
  assert.deepEqual([...record.messageTypes], ["custom"]);
});

test("getFlag and setFlag follow Pi ownership, pending defaults and shared flagValues", async t => {
  const cwd = await fixture(t);
  let first;
  let second;
  let during;
  const loader = await load({
    cwd,
    factories: [
      pi => {
        first = pi;
        pi.registerFlag("shared-flag", { type: "boolean", default: true, description: "first" });
        pi.registerFlag("own-flag", { type: "string", default: "x" });
        during = pi.getFlag("own-flag");
        pi.setFlag("own-flag", "y");
      },
      pi => {
        second = pi;
        pi.registerFlag("shared-flag", { type: "boolean", default: false, description: "second" });
        pi.registerFlag("ready", { type: "boolean", default: false });
      },
    ],
  });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  assert.deepEqual(result.errors, []);
  assert.equal(during, "x");
  assert.equal(first.getFlag("own-flag"), "y");
  assert.equal(first.getFlag("shared-flag"), true);
  assert.equal(first.getFlag("ready"), undefined);
  assert.equal(second.getFlag("own-flag"), undefined);
  assert.equal(second.getFlag("ready"), false);
  assert.equal(result.extensions[0].flags.get("shared-flag").description, "first");
  assert.equal(result.runtime.flagValues.get("shared-flag"), true);
  assert.equal(result.runtime.flagValues.get("own-flag"), "y");
  first.setFlag("own-flag", "z");
  assert.equal(first.getFlag("own-flag"), "z");
  result.runtime.flagValues.set("ready", true);
  assert.equal(second.getFlag("ready"), true);
  first.setFlag("ready", true);
  assert.equal(result.runtime.flagValues.get("ready"), true);
  assert.throws(() => first.setFlag("own-flag", true), /expected string/);
});

test("failed factories roll back shortcuts, renderers, flags and event subscriptions", async t => {
  const cwd = await fixture(t);
  const eventBus = bus();
  const life = [];
  let captured;
  const loader = await load({
    cwd,
    eventBus,
    factories: [
      pi => {
        pi.registerShortcut("ctrl+k", { handler() {} });
        pi.registerFlag("kept-flag", { type: "boolean", default: true });
      },
      pi => {
        captured = pi;
        pi.onDispose(() => life.push("rollback"));
        pi.registerShortcut("ctrl+x", { handler() {} });
        pi.registerMessageRenderer("lost-type", () => null);
        pi.registerEntryRenderer("lost-entry", () => null);
        pi.registerMarkdownTransformer(text => text);
        pi.registerFlag("failed-flag", { type: "boolean", default: true });
        pi.setFlag("failed-flag", false);
        pi.events.on("factory-failure", () => life.push("event"));
        throw new Error("factory failed");
      },
      pi => pi.registerEntryRenderer("kept-entry", () => null),
    ],
  });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  eventBus.emit("factory-failure", undefined);
  assert.deepEqual(life, ["rollback"]);
  assert.deepEqual(result.errors.map(item => [item.path, item.error]), [["<inline:2>", "factory failed"]]);
  assert.deepEqual(result.extensions.map(item => item.path), ["<inline:1>", "<inline:3>"]);
  assert.equal(result.extensions[0].shortcuts.has("ctrl+k"), true);
  assert.equal(result.extensions[0].shortcuts.has("ctrl+x"), false);
  assert.equal(result.extensions[1].entryRenderers.has("kept-entry"), true);
  assert.equal(result.runtime.flagValues.has("failed-flag"), false);
  assert.equal(result.runtime.flagValues.get("kept-flag"), true);
  assert.equal(eventBus.count("factory-failure"), 0);
  assert.throws(() => captured.registerShortcut("ctrl+z", { handler() {} }), /no longer active/);
  assert.throws(() => captured.setFlag("failed-flag", true), /no longer active/);
  assert.throws(() => captured.registerMarkdownTransformer(text => text), /no longer active/);
});

test("shared runtime loadExtensionFromFactory exports the same registration records", async () => {
  const runtime = createExtensionRuntime();
  const renderer = () => null;
  const extension = await loadExtensionFromFactory(pi => {
    pi.registerShortcut("ctrl+t", { description: "Test shortcut", handler() {} });
    pi.registerMessageRenderer("my-custom-type", renderer);
    pi.registerEntryRenderer("my-entry-type", renderer);
    pi.registerMarkdownTransformer(markdown => markdown);
    pi.registerFlag("my-flag", { type: "boolean", default: true });
    pi.on("agent_start", () => {});
  }, { runtime, extensionPath: "<inline>" });
  assert.equal(extension.path, "<inline>");
  assert.equal(extension.shortcuts.has("ctrl+t"), true);
  assert.equal(extension.messageRenderers.has("my-custom-type"), true);
  assert.equal(extension.entryRenderers.has("my-entry-type"), true);
  assert.equal(extension.markdownTransformer.transformer instanceof Function, true);
  assert.equal(extension.flags.has("my-flag"), true);
  assert.equal(runtime.flagValues.get("my-flag"), true);
  assert.equal(extension.handlers.has("agent_start"), true);
  runtime.invalidate();
});

test("reload drops previous shortcut and renderer records", async t => {
  const cwd = await fixture(t);
  let pass = 0;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      pass += 1;
      pi.registerShortcut("ctrl+" + pass, { handler() {} });
      pi.registerEntryRenderer("entry-" + pass, () => null);
    }],
  });
  t.after(() => loader.dispose());
  assert.deepEqual(loader.getExtensions().errors, []);
  assert.equal(loader.getExtensions().extensions[0].shortcuts.has("ctrl+1"), true);
  await loader.reload();
  const extension = loader.getExtensions().extensions[0];
  assert.equal(extension.shortcuts.has("ctrl+1"), false);
  assert.equal(extension.shortcuts.has("ctrl+2"), true);
  assert.equal(extension.entryRenderers.has("entry-1"), false);
  assert.equal(extension.entryRenderers.has("entry-2"), true);
});

test("invalid event handlers fail closed and host-created runtime stays isolated", async () => {
  const runtime = jsCreateExtensionRuntime();
  await assert.rejects(
    jsLoadExtensionFromFactory(pi => pi.events.on("x", null), runtime, "<bad-event>", undefined),
    /Invalid event handler/,
  );
  await assert.rejects(
    jsLoadExtensionFromFactory(pi => pi.registerFlag("safe-mode", { type: "boolean", default: "false" }), runtime, "<bad-flag>", undefined),
    /Invalid default for flag "safe-mode": expected boolean, got string/,
  );
  assert.equal(runtime.flagValues.has("safe-mode"), false);
});
