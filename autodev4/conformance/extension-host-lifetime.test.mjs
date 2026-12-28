import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { ExtensionHost } from "../host/js/index.mjs";

const id = "router";
const toolName = "echo";
const virtual = { provider: "router", id: "auto", api: "pi-virtual" };
const physical = { id: "fixture", provider: "local", api: "memory", type: "chat" };
const small = { id: "small", provider: "offline", api: "memory", type: "chat" };
const large = { id: "large", provider: "offline", api: "memory", type: "chat" };
const secret = "target-secret";
const leaked = "top-secret";
const grant = {
  id, observeEvents: true, tools: { [toolName]: "read" }, commands: ["ping"],
  virtualModels: [{ provider: "router", id: "auto" }],
};
const text = value => ({ type: "text", text: value });
const limit = { timeout: 8_000 };
const scratch = fileURLToPath(new URL("../../build/extension-host-lifetime/", import.meta.url));
const choice = modelId => ({ model: { provider: "offline", id: modelId } });
const reply = run => run.messages.find(message => message.role === "assistant");
const parameters = { type: "object", properties: { text: { type: "string" } }, required: ["text"] };

function hide(value) {
  const dumped = typeof value === "string" ? value : JSON.stringify(value);
  assert.equal(dumped.includes(secret) || dumped.includes(leaked), false, dumped);
}

function stream(log) {
  return (model, _context, options) => {
    log.push({ id: model.id, apiKey: options?.apiKey, signal: options?.signal });
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      content: [text(model.id)], stopReason: "stop",
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; }, result: async () => message };
  };
}

function toolStream(log) {
  return (model, context, options) => {
    log.push({ id: model.id, signal: options?.signal });
    const done = context.messages.at(-1).role === "toolResult";
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
      stopReason: done ? "stop" : "toolUse",
      content: done ? [text("finished")] : [{
        type: "toolCall", id: "call", name: toolName, arguments: { text: "ping" },
      }],
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; }, result: async () => message };
  };
}

async function hang(start, entered) {
  const pending = start();
  const winner = await Promise.race([
    entered.promise.then(() => "entered"),
    pending.then(() => "done", error => { throw error; }),
  ]);
  assert.equal(winner, "entered", "Host did not suspend");
  return { pending };
}

async function fixture(t, name) {
  await mkdir(scratch, { recursive: true });
  const dir = await mkdtemp(join(scratch, name));
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

function routerSource(target = "small") {
  return `export default api => api.registerVirtualModel({
    provider: "router", id: "auto",
    route: () => ({ model: { provider: "offline", id: "${target}" } }),
  });`;
}

test("prompt users share one attempt AbortSignal and a later prompt gets a fresh one", limit, async t => {
  const log = [];
  const signals = [];
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model: virtual, pluginGrants: [grant],
    authorize: () => true,
    streamFn() { throw new Error("top-level stream"); },
    getApiKey: () => leaked,
    modelTargets: [{ model: small, streamFn: toolStream(log), getApiKey: () => secret }],
  });
  t.after(() => { try { host.close(); } catch { /* stop paths close after abort */ } });
  await host.reload([{ id, version: "1", factory: api => {
    api.registerVirtualModel({
      provider: "router", id: "auto",
      route(request) {
        signals.push(["route", request.signal]);
        return choice("small");
      },
    });
    api.registerTool({
      name: toolName, description: toolName, parameters,
      execute(_id, _args, signal) {
        signals.push(["tool", signal]);
        return { content: [text("ok")] };
      },
    });
    api.registerCommand("ping", { handler(_args, ctx) { signals.push(["command", ctx.signal]); return "pong"; } });
    api.on("agent_start", (_event, context) => { signals.push(["start", context.signal]); });
  } }]);
  const first = await host.prompt("one");
  hide(first);
  assert.equal(first.aborted, false);
  const promptSignals = signals.filter(([kind]) => kind !== "command").map(([, signal]) => signal);
  assert.equal(promptSignals.length >= 4, true);
  assert.equal(promptSignals.every(signal => signal instanceof AbortSignal && signal === promptSignals[0]), true);
  assert.equal(log[0].signal, promptSignals[0]);
  const previous = promptSignals[0];
  signals.length = 0;
  log.length = 0;
  await host.invokeCommand("ping");
  const commandSignal = signals.find(([kind]) => kind === "command")[1];
  assert.ok(commandSignal instanceof AbortSignal);
  assert.notEqual(commandSignal, previous);
  signals.length = 0;
  const second = await host.prompt("two");
  hide(second);
  const next = signals.find(([kind]) => kind === "route")[1];
  assert.notEqual(next, previous);
  assert.equal(previous.aborted, false);
  assert.equal(next.aborted, false);
  assert.equal(log[0].signal, next);
});

test("stop releases a hung routed getApiKey and a late key never starts the stream", limit, async t => {
  const log = [];
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model: virtual, pluginGrants: [grant],
    streamFn() { log.push({ top: true }); throw new Error("top-level stream"); },
    getApiKey: () => leaked,
    modelTargets: [{
      model: small, streamFn: stream(log),
      getApiKey: async () => { entered.resolve(); await release.promise; return secret; },
    }],
  });
  t.after(() => { try { host.close(); } catch { /* stop paths close after abort */ } });
  await host.reload([{ id, version: "1", factory: api => api.registerVirtualModel({
    provider: "router", id: "auto", route: () => choice("small"),
  }) }]);
  const { pending } = await hang(() => host.prompt("hang"), entered);
  try {
    assert.equal(await host.stop("stale"), false);
    assert.equal(await host.stop(host.attemptId), true);
    const run = await Promise.race([
      pending,
      new Promise((_, reject) => setTimeout(() => reject(new Error("prompt did not settle after stop")), 1500)),
    ]);
    hide(run);
    hide(host.lastPluginError ?? "");
    assert.equal(run.aborted, true);
    assert.equal(log.length, 0);
    host.close();
    release.resolve();
    await Promise.resolve();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(log.length, 0);
  } finally {
    release.resolve();
  }
});

test("stop releases a hung physical getApiKey without calling stream", limit, async t => {
  const log = [];
  const entered = Promise.withResolvers();
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model: physical,
    streamFn: stream(log),
    getApiKey: () => { entered.resolve(); return new Promise(() => {}); },
  });
  t.after(() => { try { host.close(); } catch { /* stop paths close after abort */ } });
  const { pending } = await hang(() => host.prompt("hang"), entered);
  assert.equal(await host.stop(host.attemptId), true);
  const run = await Promise.race([
    pending,
    new Promise((_, reject) => setTimeout(() => reject(new Error("prompt did not settle after stop")), 1500)),
  ]);
  hide(run);
  assert.equal(run.aborted, true);
  assert.equal(log.length, 0);
  host.close();
  const next = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model: physical,
    streamFn: stream(log), getApiKey: () => secret,
  });
  t.after(() => next.close());
  const finished = await next.prompt("again");
  hide(finished);
  assert.equal(finished.aborted, false);
  assert.equal(reply(finished).model, "fixture");
});

test("a rejected getApiKey does not call stream or leak credentials", limit, async t => {
  const log = [];
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: "/test", model: virtual, pluginGrants: [grant],
    streamFn() { log.push({ top: true }); throw new Error("top-level stream"); },
    getApiKey: () => leaked,
    modelTargets: [{
      model: small, streamFn: stream(log),
      getApiKey: () => { throw new Error("missing credential"); },
    }],
  });
  t.after(() => host.close());
  await host.reload([{ id, version: "1", factory: api => api.registerVirtualModel({
    provider: "router", id: "auto", route: () => choice("small"),
  }) }]);
  try {
    const run = await host.prompt("fail");
    hide(run);
    hide(host.lastPluginError ?? "");
    const message = reply(run);
    assert.equal(Boolean(run.aborted || message?.stopReason === "error" || message?.stopReason === "aborted"), true);
  } catch (error) {
    hide(String(error?.stack ?? error));
  }
  assert.equal(log.some(item => item.top), false);
  assert.equal(log.length, 0);
});

test("relative ESM paths and file URLs resolve against host cwd", limit, async t => {
  const hostDir = await fixture(t, "host-");
  const procDir = await fixture(t, "proc-");
  await writeFile(join(hostDir, "router.mjs"), routerSource("small"));
  await writeFile(join(procDir, "router.mjs"), routerSource("large"));
  const previous = process.cwd();
  process.chdir(procDir);
  const log = [];
  const host = new ExtensionHost({
    principal: "operator", target: "local", cwd: hostDir, model: virtual, pluginGrants: [grant],
    streamFn() { throw new Error("top-level stream"); },
    modelTargets: [small, large].map(model => ({ model, streamFn: stream(log) })),
  });
  t.after(() => {
    process.chdir(previous);
    host.close();
  });
  try {
    await host.reload([{ id, version: "1", path: "router.mjs" }]);
    const relative = await host.prompt("relative");
    hide(relative);
    assert.equal(reply(relative).model, "small");
    await host.reload([{ id, version: "2", path: "./router.mjs" }]);
    assert.equal(reply(await host.prompt("dot")).model, "small");
    await host.reload([{ id, version: "3", path: pathToFileURL(join(hostDir, "router.mjs")) }]);
    assert.equal(reply(await host.prompt("url")).model, "small");
    await rm(join(hostDir, "router.mjs"));
    await assert.rejects(host.reload([{ id, version: "4", path: "router.mjs" }]), /ENOENT|Failed to import|no such file/i);
    assert.equal(reply(await host.prompt("keep")).model, "small");
    assert.deepEqual(log.map(item => item.id), ["small", "small", "small", "small"]);
  } finally {
    process.chdir(previous);
  }
});
