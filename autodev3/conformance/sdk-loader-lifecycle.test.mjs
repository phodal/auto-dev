import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { setImmediate } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { JsExtensionLoader } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-loader-lifecycle-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function tool(name) {
  return {
    name, label: name, description: name, parameters: { type: "object", properties: {} },
    async execute() { return { content: [{ type: "text", text: name }] }; },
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

async function loadKotlin(options) {
  const loader = new JsExtensionLoader(options);
  await loader.reload();
  return loader;
}

test("failed activation runs onDispose and does not leak tools, flags or providers", async t => {
  const cwd = await fixture(t);
  const life = [];
  let captured;
  let active;
  const loader = await loadKotlin({
    cwd,
    factories: [
      pi => pi.registerProvider("working-provider", { baseUrl: "https://provider.test/v1" }),
      pi => {
        captured = pi;
        pi.onDispose(() => life.push("rollback"));
        pi.registerTool(tool("lost"));
        pi.registerFlag("failed-flag", { type: "boolean", default: true });
        pi.events.on("factory-failure", () => life.push("event"));
        pi.unregisterProvider("working-provider");
        pi.registerProvider("failed-provider", { baseUrl: "https://provider.test/v1" });
        throw new Error("factory failed");
      },
      pi => { active = pi; pi.registerTool(tool("kept")); },
    ],
  });
  const result = loader.getExtensions();
  assert.deepEqual(life, ["rollback"]);
  assert.deepEqual(result.errors.map(item => [item.path, item.error]), [["<inline:2>", "factory failed"]]);
  assert.deepEqual(result.extensions.map(item => item.path), ["<inline:1>", "<inline:3>"]);
  assert.equal(result.runtime.flagValues.has("failed-flag"), false);
  assert.deepEqual(result.runtime.pendingProviderRegistrations.map(item => item.name), ["working-provider"]);
  assert.throws(() => captured.events.emit("factory-failure", undefined), /no longer active/);
  active.events.emit("factory-failure", undefined);
  assert.deepEqual(life, ["rollback"]);
  assert.throws(() => captured.registerTool(tool("late")), /no longer active/);
  assert.throws(() => captured.registerProvider("late-provider", { baseUrl: "https://provider.test/v1" }), /no longer active/);
  const session = await open(t, loader, { cwd });
  assert.equal(session.getToolDefinition("lost"), undefined);
  assert.equal(session.getToolDefinition("kept").name, "kept");
});

test("session invalidate releases disposers and event listeners after reload and dispose", async t => {
  const cwd = await fixture(t);
  const life = [];
  let first;
  let current;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      current = pi;
      first ??= pi;
      pi.onDispose(() => life.push("dispose:" + life.filter(item => item.startsWith("dispose:")).length));
      pi.events.on("reload:test", () => life.push("event"));
    }],
  });
  const session = await open(t, loader, { cwd });
  await session.bindExtensions({});
  current.events.emit("reload:test", undefined);
  assert.deepEqual(life, ["event"]);
  await session.reload();
  assert.throws(() => first.getCommands(), /stale/);
  assert.throws(() => first.events.emit("reload:test", undefined), /stale/);
  current.events.emit("reload:test", undefined);
  assert.deepEqual(life, ["event", "dispose:0", "event"]);
  session.dispose();
  assert.throws(() => current.events.emit("reload:test", undefined), /stale/);
  assert.deepEqual(life, ["event", "dispose:0", "event", "dispose:1"]);
});

test("async observer rejection is reported and dropped after the session is disposed", async t => {
  const cwd = await fixture(t);
  let api;
  let release = () => {};
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      api = pi;
      pi.events.on("test:boom", () => { throw new Error("handler failed"); });
      pi.events.on("test:late", async () => {
        await new Promise(resolve => { release = resolve; });
        throw new Error("late failure");
      });
    }],
  });
  const session = await open(t, loader, { cwd });
  const errors = [];
  const leaked = [];
  const onUnhandled = reason => leaked.push(reason);
  process.on("unhandledRejection", onUnhandled);
  t.after(() => process.off("unhandledRejection", onUnhandled));
  await session.bindExtensions({ onError: event => errors.push(event) });
  api.events.emit("test:boom", undefined);
  await setImmediate();
  assert.deepEqual(errors.map(item => [item.extensionPath, item.event, item.error]), [
    ["<inline:1>", "events:test:boom", "handler failed"],
  ]);
  api.events.emit("test:late", undefined);
  await setImmediate();
  session.dispose();
  release();
  await setImmediate();
  await setImmediate();
  assert.deepEqual(errors.map(item => item.error), ["handler failed"]);
  assert.deepEqual(leaked, []);
});

test("event subscribers can unsubscribe during emit without skipping neighbors", async t => {
  const cwd = await fixture(t);
  const calls = [];
  let api;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      api = pi;
      const stop = pi.events.on("race", () => {
        calls.push("A");
        stop();
      });
      pi.events.on("race", () => calls.push("B"));
    }],
  });
  api.events.emit("race", undefined);
  api.events.emit("race", undefined);
  assert.deepEqual(calls, ["A", "B", "B"]);
  await loader.dispose();
});

test("stale callbacks cannot restore tools or providers after reload", async t => {
  const cwd = await fixture(t);
  let captured;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      captured ??= pi;
      pi.registerTool(tool("live"));
      pi.registerProvider("live-provider", { baseUrl: "https://provider.test/v1" });
    }],
  });
  const session = await open(t, loader, { cwd });
  await session.bindExtensions({});
  assert.equal(session.getToolDefinition("live").name, "live");
  await session.reload();
  assert.throws(() => captured.registerTool(tool("stale")), /stale/);
  assert.throws(() => captured.registerProvider("stale-provider", { baseUrl: "https://provider.test/v1" }), /stale/);
  assert.equal(session.getToolDefinition("stale"), undefined);
  assert.equal(loader.getExtensions().runtime.pendingProviderRegistrations.some(item => item.name === "stale-provider"), false);
});

test("pending flags stay isolated and a failed path import still runs onDispose", async t => {
  const cwd = await fixture(t);
  const life = [];
  let flagDuringLoad;
  const ok = join(cwd, "ok.mjs");
  const bad = join(cwd, "bad.mjs");
  await writeFile(ok, `
    export default pi => {
      pi.registerFlag("ready", { type: "boolean", default: true });
      pi.registerTool({
        name: "from_path", label: "from_path", description: "from_path",
        parameters: { type: "object", properties: {} },
        execute: async () => ({ content: [] }),
      });
    };
  `);
  await writeFile(bad, `
    export default pi => {
      pi.onDispose(() => {});
      pi.registerTool({
        name: "path_lost", label: "path_lost", description: "path_lost",
        parameters: { type: "object", properties: {} },
        execute: async () => ({ content: [] }),
      });
      throw new Error("path failed");
    };
  `);
  const loader = await createExtensionResourceLoader({
    cwd,
    paths: ["ok.mjs", "bad.mjs"],
    factories: [pi => {
      pi.registerFlag("pending", { type: "string", default: "yes" });
      flagDuringLoad = pi.getFlag("pending");
      throw new Error("flag factory failed");
    }],
  });
  const result = loader.getExtensions();
  assert.equal(flagDuringLoad, "yes");
  assert.equal(result.runtime.flagValues.has("pending"), false);
  assert.equal(result.runtime.flagValues.get("ready"), true);
  assert.equal(result.extensions[0].path, "ok.mjs");
  assert.equal(result.extensions[0].resolvedPath, ok);
  assert.equal(result.extensions[0].tools.has("from_path"), true);
  assert.match(result.errors.find(item => item.path === "bad.mjs").error, /Failed to load extension: path failed/);
  const session = await open(t, loader, { cwd });
  assert.equal(session.getToolDefinition("from_path").name, "from_path");
  assert.equal(session.getToolDefinition("path_lost"), undefined);

  const failing = await createExtensionResourceLoader({
    cwd, paths: ["broken"],
    importer: async () => ({
      default: pi => {
        pi.onDispose(() => life.push("path-rollback"));
        throw new Error("import factory failed");
      },
    }),
  });
  assert.deepEqual(life, ["path-rollback"]);
  assert.equal(failing.getExtensions().extensions.length, 0);
});

test("reload and dispose race does not resurrect a closed loader", async t => {
  const cwd = await fixture(t);
  const life = [];
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const loader = new JsExtensionLoader({
    cwd,
    factories: [async pi => {
      entered.resolve();
      await release.promise;
      pi.onDispose(() => life.push("dispose"));
      pi.registerTool(tool("raced"));
    }],
  });
  const pending = loader.reload();
  await entered.promise;
  const closing = loader.dispose();
  release.resolve();
  await pending;
  await closing;
  assert.deepEqual(life, ["dispose"]);
  assert.equal(loader.getExtensions().extensions.length, 0);
  assert.deepEqual(loader.getExtensions().errors, []);
  await assert.rejects(loader.reload(), /disposed/);
});

test("a throwing listener and reporter cannot interrupt reverse cleanup", async () => {
  const released = [];
  let events;
  const loader = await loadKotlin({ factories: [pi => {
    events = pi.events;
    pi.onDispose(() => released.push("first"));
    pi.onDispose(() => { released.push("second"); throw new Error("broken cleanup"); });
    pi.events.on("ping", async () => { throw new Error("broken listener"); });
  }] });
  const runtime = loader.getExtensions().runtime;
  runtime.reportError = () => { throw new Error("broken reporter"); };
  runtime.trackEventBusSubscription(() => { throw new Error("broken unsubscribe"); });
  events.emit("ping");
  await setImmediate();
  await loader.dispose();
  await loader.dispose();
  assert.deepEqual(released, ["second", "first"]);
});

test("async disposers are diagnosed and bound runtime actions work after the session starts", async t => {
  const cwd = await fixture(t);
  let api;
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => {
      api = pi;
      pi.onDispose(() => Promise.reject(new Error("async dispose")));
    }],
  });
  const session = await open(t, loader, { cwd });
  const errors = [];
  const leaked = [];
  const onUnhandled = reason => leaked.push(reason);
  process.on("unhandledRejection", onUnhandled);
  t.after(() => process.off("unhandledRejection", onUnhandled));
  await session.bindExtensions({ onError: event => errors.push(event) });
  assert.equal(Array.isArray(api.getActiveTools()), true);
  await loader.dispose();
  await setImmediate();
  await setImmediate();
  assert.equal(errors.some(item => item.event === "dispose" && /synchronous/.test(item.error)), true);
  assert.equal(errors.some(item => item.event === "dispose" && item.error === "async dispose"), true);
  session.dispose();
  await setImmediate();
  assert.deepEqual(leaked, []);
});
