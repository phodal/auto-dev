import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { setImmediate } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { ExtensionRunner, createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import {
  JsModelRuntime, jsSessionInMemory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

const extensionActions = {
  sendMessage() {}, sendUserMessage() {}, appendEntry() {}, appendUsage() {},
  setSessionName() {}, getSessionName() { return undefined; }, setLabel() {},
  getActiveTools() { return []; }, getAllTools() { return []; }, getSettings() { return {}; },
  setActiveTools() {}, refreshTools() {}, getCommands() { return []; },
  async setModel() { return false; }, getThinkingLevel() { return "off"; }, setThinkingLevel() {},
};

const extensionContextActions = {
  getModel() { return undefined; }, isIdle() { return true; }, isProjectTrusted() { return true; },
  getSignal() { return undefined; }, abort() {}, hasPendingMessages() { return false; },
  shutdown() {}, getContextUsage() { return undefined; }, compact() {},
  getSystemPrompt() { return ""; }, getScopedModels() { return []; },
};

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-runner-no-ui-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function openRunner(t, factories = []) {
  if (typeof ExtensionRunner !== "function") {
    throw new Error("ExtensionRunner must be a thin adapter over compiled Kotlin JsRunnerContext");
  }
  const cwd = await fixture(t);
  const loader = await createExtensionResourceLoader({ cwd, factories });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  const sessionManager = jsSessionInMemory(cwd);
  const modelRegistry = new JsModelRuntime({});
  await modelRegistry.startup();
  const runner = new ExtensionRunner(result.extensions, result.runtime, cwd, sessionManager, modelRegistry);
  t.after(() => runner.dispose?.() ?? runner.invalidate?.());
  runner.bindCore(extensionActions, extensionContextActions);
  return { cwd, loader, result, runner };
}

function dialogHost(answer) {
  const seen = [];
  const host = {
    marker: "host-ui",
    seen,
    select(title, options, opts) {
      seen.push(["select", title, options, opts, this.marker]);
      return settleDialog(opts, answer.select ?? options[0]);
    },
    confirm(title, message, opts) {
      seen.push(["confirm", title, message, opts, this.marker]);
      return settleDialog(opts, answer.confirm ?? true);
    },
    input(title, placeholder, opts) {
      seen.push(["input", title, placeholder, opts, this.marker]);
      return settleDialog(opts, answer.input ?? "typed");
    },
    notify(message) { seen.push(["notify", message, this.marker]); },
  };
  return host;
}

function settleDialog(opts, value) {
  if (opts?.signal?.aborted) return Promise.resolve(defaultDialog(value));
  return new Promise(resolve => {
    let timer;
    const finish = result => {
      if (timer) clearTimeout(timer);
      opts?.signal?.removeEventListener("abort", onAbort);
      resolve(result);
    };
    const onAbort = () => finish(defaultDialog(value));
    opts?.signal?.addEventListener("abort", onAbort, { once: true });
    if (opts?.timeout) timer = setTimeout(() => finish(defaultDialog(value)), opts.timeout);
    else if (!opts?.hang) finish(value);
  });
}

function defaultDialog(value) {
  return typeof value === "boolean" ? false : undefined;
}

test("unbound runner exposes Pi empty UI defaults and hasUI false", async t => {
  const { runner } = await openRunner(t);
  const ctx = runner.createContext();
  assert.equal(ctx.mode, "print");
  assert.equal(ctx.hasUI, false);
  assert.equal(runner.hasUI(), false);
  assert.equal(typeof ctx.ui.select, "function");
  assert.equal(await ctx.ui.select("Pick", ["a", "b"], { timeout: 5 }), undefined);
  assert.equal(await ctx.ui.confirm("Ok?", "now", { timeout: 5 }), false);
  assert.equal(await ctx.ui.input("Name", "here", { timeout: 5 }), undefined);
  ctx.ui.notify("ignored");
  assert.equal(ctx.ui.getEditorText(), "");
  assert.deepEqual(ctx.ui.setTheme("dark"), { success: false, error: "UI not available" });
  assert.equal(runner.getUIContext(), ctx.ui);
});

test("bound UI wraps prompts, keeps host receiver, and forwards abort and timeout", async t => {
  const events = [];
  const { runner } = await openRunner(t, [
    pi => {
      pi.on("ui_prompt_start", event => events.push(["start", event.kind, event.title, event.reason]));
      pi.on("ui_prompt_end", event => events.push(["end", event.kind, event.title, event.reason]));
    },
  ]);
  const host = dialogHost({ select: "b", confirm: true, input: "typed" });
  runner.setUIContext(host, "rpc");
  const ctx = runner.createContext();
  assert.equal(ctx.mode, "rpc");
  assert.equal(ctx.hasUI, true);
  assert.equal(runner.hasUI(), true);
  assert.notEqual(runner.getUIContext(), host);

  assert.equal(await ctx.ui.select("Pick", ["a", "b"]), "b");
  assert.equal(await ctx.ui.confirm("Ok?", "now"), true);
  assert.equal(await ctx.ui.input("Name", "here"), "typed");
  ctx.ui.notify("ready");
  assert.deepEqual(host.seen.map(item => item[0]), ["select", "confirm", "input", "notify"]);
  assert.equal(host.seen[0][4], "host-ui");
  assert.equal(host.seen[3][2], "host-ui");

  const aborted = new AbortController();
  aborted.abort();
  assert.equal(await ctx.ui.select("Pick", ["a"], { signal: aborted.signal, hang: true }), undefined);
  assert.equal(host.seen.at(-1)[3].signal, aborted.signal);

  const live = new AbortController();
  const pending = ctx.ui.confirm("Ok?", "wait", { signal: live.signal, hang: true });
  live.abort();
  assert.equal(await pending, false);

  assert.equal(await ctx.ui.input("Name", "wait", { timeout: 20, hang: true }), undefined);
  assert.equal(host.seen.at(-1)[3].timeout, 20);

  await setImmediate();
  assert.deepEqual(events.filter(item => item[1] === "select" || item[1] === "confirm" || item[1] === "input"), [
    ["start", "select", "Pick", "ui_prompt"],
    ["end", "select", "Pick", "ui_prompt"],
    ["start", "confirm", "Ok?", "ui_prompt"],
    ["end", "confirm", "Ok?", "ui_prompt"],
    ["start", "input", "Name", "ui_prompt"],
    ["end", "input", "Name", "ui_prompt"],
    ["start", "select", "Pick", "ui_prompt"],
    ["end", "select", "Pick", "ui_prompt"],
    ["start", "confirm", "Ok?", "ui_prompt"],
    ["end", "confirm", "Ok?", "ui_prompt"],
    ["start", "input", "Name", "ui_prompt"],
    ["end", "input", "Name", "ui_prompt"],
  ]);
});

test("nested prompts share one outer start and end, then unbind restores empty UI", async t => {
  const events = [];
  const { runner } = await openRunner(t, [
    pi => {
      pi.on("ui_prompt_start", event => events.push(["start", event.kind, event.title]));
      pi.on("ui_prompt_end", event => events.push(["end", event.kind, event.title]));
    },
  ]);
  const host = {
    async select() {
      assert.equal(await runner.createContext().ui.confirm("Inner", "nested"), true);
      return "outer";
    },
    async confirm() { return true; },
    async input() { return undefined; },
    notify() {},
  };
  runner.setUIContext(host, "tui");
  assert.equal(await runner.createContext().ui.select("Outer", ["x"]), "outer");
  await setImmediate();
  assert.deepEqual(events, [
    ["start", "select", "Outer"],
    ["end", "select", "Outer"],
  ]);

  runner.setUIContext();
  const ctx = runner.createContext();
  assert.equal(ctx.hasUI, false);
  assert.equal(ctx.mode, "print");
  assert.equal(await ctx.ui.select("Pick", ["a"]), undefined);
  assert.equal(await ctx.ui.confirm("Ok?", "now"), false);
});

test("dispose makes live and captured UI calls stale", async t => {
  const { runner } = await openRunner(t);
  runner.setUIContext(dialogHost({}), "rpc");
  const ctx = runner.createContext();
  const ui = ctx.ui;
  runner.dispose();
  assert.throws(() => ctx.ui, /stale/);
  assert.throws(() => ctx.hasUI, /stale/);
  await assert.rejects(() => ui.select("Pick", ["a"]), /stale/);
  assert.throws(() => runner.getUIContext(), /stale|disposed/);
});
