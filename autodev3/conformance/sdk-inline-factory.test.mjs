import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  createExtensionResourceLoader, createExtensionRuntime, loadExtensionFromFactory,
} from "../coding-agent/js/extensions.mjs";
import {
  DefaultResourceLoader, loadExtensionFromFactory as loadSharedFactory,
} from "./extension-loader.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const provider = { baseUrl: "https://provider.test/v1" };

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-inline-factory-"));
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
  };
}

test("inline factories keep Pi names and hidden state without scanning the workspace", async t => {
  const cwd = await fixture(t);
  await mkdir(join(cwd, "extensions"));
  await writeFile(join(cwd, "extensions", "discovered.mjs"), "export default () => {};\n");
  const loader = new DefaultResourceLoader({
    cwd, agentDir: cwd, noSkills: true, noPromptTemplates: true, noThemes: true,
    extensionFactories: [() => {}, { name: "named-ext", factory: () => {}, hidden: true }, () => {}],
  });
  await loader.reload();
  const result = loader.getExtensions();
  assert.deepEqual(result.extensions.map(item => item.path), ["<inline:1>", "<inline:named-ext>", "<inline:3>"]);
  assert.equal(result.extensions[1].hidden, true);
  const empty = await createExtensionResourceLoader({ cwd });
  assert.deepEqual(empty.getExtensions().extensions, []);
});

test("shared runtime keeps earlier providers when a later factory fails", async () => {
  const runtime = createExtensionRuntime();
  const eventBus = bus();
  let captured;
  let calls = 0;
  await loadExtensionFromFactory(
    pi => pi.registerProvider("working-provider", provider),
    { runtime, eventBus, extensionPath: "<working>" },
  );
  await assert.rejects(loadExtensionFromFactory(pi => {
    captured = pi;
    pi.events.on("factory-failure", () => { calls++; });
    pi.registerFlag("failed-flag", { type: "boolean", default: true });
    pi.unregisterProvider("working-provider");
    pi.registerProvider("failed-provider", provider);
    throw new Error("factory failed");
  }, { runtime, eventBus, extensionPath: "<failing>" }), /factory failed/);
  eventBus.emit("factory-failure", undefined);
  assert.equal(runtime.flagValues.has("failed-flag"), false);
  assert.deepEqual(runtime.pendingProviderRegistrations.map(item => item.name), ["working-provider"]);
  assert.equal(calls, 0);
  assert.throws(() => captured.registerFlag("late-flag", { type: "boolean", default: true }), /no longer active/);
});

test("a concurrent factory failure does not drop another factory registration", async () => {
  const runtime = createExtensionRuntime();
  const eventBus = bus();
  let release;
  const wait = new Promise(resolve => { release = resolve; });
  const failing = loadSharedFactory(async pi => {
    pi.registerProvider("failed-provider", provider);
    await wait;
    throw new Error("factory failed");
  }, ".", eventBus, runtime, "<failing>");
  await loadSharedFactory(
    pi => pi.registerProvider("working-provider", provider),
    ".", eventBus, runtime, "<working>",
  );
  release();
  await assert.rejects(failing, /factory failed/);
  assert.deepEqual(runtime.pendingProviderRegistrations.map(item => item.name), ["working-provider"]);
});

test("an unknown runtime fails instead of creating a private copy", async () => {
  await assert.rejects(
    loadExtensionFromFactory(() => {}, { runtime: { flagValues: new Map() } }),
    /Unknown extension runtime/,
  );
});
