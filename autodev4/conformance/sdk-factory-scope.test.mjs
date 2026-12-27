import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import {
  createExtensionResourceLoader, createExtensionRuntime, loadExtensionFromFactory,
} from "../coding-agent/js/extensions.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const provider = { baseUrl: "https://provider.test/v1" };
const tool = name => ({
  name, label: name, description: name, parameters: { type: "object", properties: {} },
  async execute() { return { content: [{ type: "text", text: name }] }; },
});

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

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-factory-scope-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

test("compiled Kotlin owns factory load, runtime identity and path defaults", async () => {
  assert.equal(typeof JsExtensionLoader, "function");
  assert.equal(typeof jsCreateExtensionRuntime, "function");
  assert.equal(typeof jsLoadExtensionFromFactory, "function");
  const runtime = createExtensionRuntime();
  const extension = await loadExtensionFromFactory(pi => pi.registerTool(tool("solo")), {
    runtime, extensionPath: "",
  });
  assert.equal(extension.path, "<inline>");
  assert.equal(extension.resolvedPath, "<inline>");
  assert.equal(extension.tools.has("solo"), true);
  await assert.rejects(loadExtensionFromFactory(() => {}, { runtime: { flagValues: new Map() } }), /Unknown extension runtime/);
  runtime.invalidate();
  await assert.rejects(jsLoadExtensionFromFactory(() => {}, runtime, "<stale>", undefined), /stale/);
});

test("shared runtime discards a failed factory and keeps the earlier registration", async () => {
  const runtime = createExtensionRuntime();
  const eventBus = bus();
  const life = [];
  let captured;
  await loadExtensionFromFactory(pi => pi.registerProvider("working-provider", provider), {
    runtime, eventBus, extensionPath: "<working>",
  });
  await assert.rejects(loadExtensionFromFactory(pi => {
    captured = pi;
    pi.onDispose(() => life.push("rollback"));
    pi.events.on("factory-failure", () => life.push("event"));
    pi.registerFlag("failed-flag", { type: "boolean", default: true });
    pi.unregisterProvider("working-provider");
    pi.registerProvider("failed-provider", provider);
    throw new Error("factory failed");
  }, { runtime, eventBus, extensionPath: "<failing>" }), /factory failed/);
  eventBus.emit("factory-failure", undefined);
  assert.deepEqual(life, ["rollback"]);
  assert.equal(runtime.flagValues.has("failed-flag"), false);
  assert.deepEqual(runtime.pendingProviderRegistrations.map(item => item.name), ["working-provider"]);
  assert.equal(eventBus.count("factory-failure"), 0);
  assert.throws(() => captured.registerFlag("late-flag", { type: "boolean", default: true }), /no longer active/);
});

test("a concurrent factory failure does not drop another factory registration", async () => {
  const runtime = createExtensionRuntime();
  let release;
  const wait = new Promise(resolve => { release = resolve; });
  const failing = jsLoadExtensionFromFactory(async pi => {
    pi.registerProvider("failed-provider", provider);
    await wait;
    throw new Error("factory failed");
  }, runtime, "<failing>", undefined);
  await jsLoadExtensionFromFactory(
    pi => pi.registerProvider("working-provider", provider), runtime, "<working>", undefined,
  );
  release();
  await assert.rejects(failing, /factory failed/);
  assert.deepEqual(runtime.pendingProviderRegistrations.map(item => item.name), ["working-provider"]);
});

test("host runtime release owns successful factory disposers", async () => {
  const runtime = jsCreateExtensionRuntime();
  const life = [];
  let captured;
  const extension = await jsLoadExtensionFromFactory(pi => {
    captured = pi;
    pi.onDispose(() => life.push("dispose"));
    pi.registerTool(tool("kept"));
  }, runtime, "<ok>", undefined);
  assert.equal(extension.path, "<ok>");
  assert.deepEqual(life, []);
  runtime.invalidate();
  assert.deepEqual(life, ["dispose"]);
  assert.throws(() => captured.registerTool(tool("late")), /stale/);
  runtime.invalidate();
  assert.deepEqual(life, ["dispose"]);
});

test("invalidate during an async factory discards pending writes and still releases", async () => {
  const runtime = jsCreateExtensionRuntime();
  const life = [];
  let captured;
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const pending = jsLoadExtensionFromFactory(async pi => {
    captured = pi;
    pi.onDispose(() => life.push("dispose"));
    pi.registerProvider("late-provider", provider);
    entered.resolve();
    await release.promise;
    pi.registerTool(tool("late"));
  }, runtime, "<async>", undefined);
  await entered.promise;
  runtime.invalidate();
  release.resolve();
  await assert.rejects(pending, /stale/);
  assert.deepEqual(life, ["dispose"]);
  assert.deepEqual(runtime.pendingProviderRegistrations.map(item => item.name), []);
  assert.throws(() => captured.registerTool(tool("after")), /no longer active/);
});

test("onDispose after host invalidate still releases a factory that has not finished", async () => {
  const runtime = jsCreateExtensionRuntime();
  const life = [];
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const pending = jsLoadExtensionFromFactory(async pi => {
    entered.resolve();
    await release.promise;
    pi.onDispose(() => life.push("late-dispose"));
  }, runtime, "<late>", undefined);
  await entered.promise;
  runtime.invalidate();
  release.resolve();
  await assert.rejects(pending, /stale/);
  assert.deepEqual(life, ["late-dispose"]);
});

test("a throwing event-bus unsubscribe still rolls back and keeps the factory error", async () => {
  const runtime = jsCreateExtensionRuntime();
  const life = [];
  const errors = [];
  runtime.reportError = event => errors.push(event.error);
  const eventBus = {
    on() { return () => { throw new Error("bus unsubscribe failed"); }; },
    emit() {},
  };
  await assert.rejects(jsLoadExtensionFromFactory(pi => {
    pi.onDispose(() => life.push("rollback"));
    pi.events.on("x", () => {});
    throw new Error("factory failed");
  }, runtime, "<bus>", eventBus), /factory failed/);
  assert.deepEqual(life, ["rollback"]);
  assert.equal(errors.includes("bus unsubscribe failed"), true);
});

test("loader factory failure stays isolated and path loads keep a resolved file", async t => {
  const cwd = await fixture(t);
  const file = join(cwd, "ok.mjs");
  await writeFile(file, "export default pi => pi.registerTool({ name: 'from_path', label: 'from_path', description: 'from_path', parameters: { type: 'object', properties: {} }, execute: async () => ({ content: [] }) });\n");
  const life = [];
  const loader = await createExtensionResourceLoader({
    cwd,
    paths: ["ok.mjs"],
    factories: [
      pi => pi.registerProvider("working-provider", provider),
      pi => {
        pi.onDispose(() => life.push("rollback"));
        pi.registerTool(tool("lost"));
        throw new Error("factory failed");
      },
      pi => pi.registerTool(tool("kept")),
    ],
  });
  const result = loader.getExtensions();
  assert.deepEqual(life, ["rollback"]);
  assert.equal(result.extensions[0].path, "ok.mjs");
  assert.equal(result.extensions[0].resolvedPath, file);
  assert.deepEqual(result.extensions.slice(1).map(item => item.path), ["<inline:1>", "<inline:3>"]);
  assert.deepEqual(result.errors.map(item => [item.path, item.error]), [["<inline:2>", "factory failed"]]);
  assert.equal(result.runtime.pendingProviderRegistrations[0].name, "working-provider");
  await loader.dispose();
  assert.equal(loader.getExtensions().extensions.length, 0);
});
