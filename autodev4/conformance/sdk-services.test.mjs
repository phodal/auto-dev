import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { createAgentSessionFromServices, createAgentSessionServices } from "../coding-agent/js/runtime.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";
import {
  createAgentSession, createAgentSessionFromServices as trustedFromServices,
} from "../coding-agent/js/trusted-local.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", reasoning: false, contextWindow: 4096 };

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-services-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function streamOf(text) {
  const message = { role: "assistant", content: [{ type: "text", text }], stopReason: "stop" };
  return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; }, result: async () => message };
}

test("factory builds offline services instead of returning empty placeholders", async t => {
  const cwd = await fixture(t);
  const services = await createAgentSessionServices({ cwd, agentDir: cwd });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(services.cwd, cwd);
  assert.equal(services.agentDir, cwd);
  assert.equal(typeof services.modelRuntime.registerProvider, "function");
  assert.equal(typeof services.settingsManager.getDefaultTools, "function");
  assert.equal(typeof services.resourceLoader.getExtensions, "function");
  assert.deepEqual(services.modelRuntime.getModels(), []);
  assert.deepEqual(services.diagnostics, []);
  const missing = await ModelRuntime.create({ modelsPath: join(cwd, "models.json") });
  t.after(() => missing.dispose());
  assert.deepEqual(missing.getModels(), []);
});

test("explicit injections keep caller ownership and skip replacement constructors", async t => {
  const cwd = await fixture(t);
  const modelRuntime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  const settingsManager = SettingsManager.inMemory({ defaultTools: ["ls"] });
  const resourceLoader = {
    disposed: false,
    getExtensions: () => ({ extensions: [], errors: [], runtime: { pendingProviderRegistrations: [],
      pendingNativeProviderRegistrations: [], pendingVirtualModelRegistrations: [], flagValues: new Map() } }),
    dispose() { this.disposed = true; },
  };
  let disposed = 0;
  const close = modelRuntime.dispose.bind(modelRuntime);
  modelRuntime.dispose = () => { disposed += 1; return close(); };
  const services = await createAgentSessionServices({ cwd, agentDir: cwd, modelRuntime, settingsManager, resourceLoader });
  assert.equal(services.modelRuntime, modelRuntime);
  assert.equal(services.settingsManager, settingsManager);
  assert.equal(services.resourceLoader, resourceLoader);
  assert.equal(disposed, 0);
  assert.equal(resourceLoader.disposed, false);
  t.after(() => close());
});

test("later-step failure rejects and leaves an injected runtime owned by the caller", async t => {
  const cwd = await fixture(t);
  const modelRuntime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  let disposed = 0;
  const close = modelRuntime.dispose.bind(modelRuntime);
  modelRuntime.dispose = () => { disposed += 1; return close(); };
  t.after(() => close());
  const settingsManager = SettingsManager.inMemory();
  settingsManager.reload = async () => { throw new Error("settings reload failed"); };
  await assert.rejects(
    () => createAgentSessionServices({ cwd, agentDir: cwd, modelRuntime, settingsManager }),
    /settings reload failed/,
  );
  assert.equal(disposed, 0);
  assert.equal(modelRuntime.getModels().length, 0);
});

test("defaultTools and noTools builtin travel through service-based session creation", async t => {
  const cwd = await fixture(t);
  const settingsManager = SettingsManager.inMemory({ defaultTools: ["ls"] });
  const services = await createAgentSessionServices({ cwd, agentDir: cwd, settingsManager });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  for (const [options, expected] of [[{}, ["ls"]], [{ noTools: "builtin" }, []], [{ tools: ["read"] }, ["read"]]]) {
    const { session } = await trustedFromServices({
      services, sessionManager: SessionManager.inMemory(cwd), model, ...options,
    });
    t.after(() => session.dispose());
    assert.deepEqual(session.getActiveToolNames(), expected);
  }
});

test("extension factories register providers and unknown flags become diagnostics", async t => {
  const cwd = await fixture(t);
  const services = await createAgentSessionServices({
    cwd,
    agentDir: cwd,
    extensionFlagValues: new Map([["missing", true], ["needs-value", true]]),
    resourceLoaderOptions: {
      extensionFactories: [pi => {
        pi.registerFlag("needs-value", { type: "string" });
        pi.registerProvider("local", {
          api: "memory", apiKey: "local-key",
          models: [{ id: "demo", name: "demo" }],
          streamSimple: () => streamOf("ok"),
        });
      }],
    },
  });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(services.modelRuntime.getModel("local", "demo").id, "demo");
  assert.deepEqual(services.resourceLoader.getExtensions().runtime.pendingProviderRegistrations, []);
  assert.deepEqual(services.diagnostics.map(item => item.message), [
    'Extension flag "--needs-value" requires a value',
    "Unknown option: --missing",
  ]);
});

test("portable from-services keeps resolved cwd and does not invent a builtin catalog", async t => {
  const cwd = await fixture(t);
  const services = await createAgentSessionServices({
    cwd, agentDir: cwd, settingsManager: SettingsManager.inMemory({ defaultTools: ["read"] }),
  });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  const { session } = await createAgentSessionFromServices({
    services, sessionManager: SessionManager.inMemory(cwd), model,
  });
  t.after(() => session.dispose());
  assert.equal(session.cwd, cwd);
  assert.deepEqual(session.getActiveToolNames(), []);
});

test("factory settings read agentDir settings.json for trusted default tools", async t => {
  const cwd = await fixture(t);
  await writeFile(join(cwd, "settings.json"), JSON.stringify({ defaultTools: ["grep"] }));
  const services = await createAgentSessionServices({ cwd, agentDir: cwd });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.deepEqual(services.settingsManager.getDefaultTools(), ["grep"]);
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, model, settingsManager: services.settingsManager,
    sessionManager: SessionManager.inMemory(cwd), resourceLoader: services.resourceLoader,
  });
  t.after(() => session.dispose());
  assert.deepEqual(session.getActiveToolNames(), ["grep"]);
});
