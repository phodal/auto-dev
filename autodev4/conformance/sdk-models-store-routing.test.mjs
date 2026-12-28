import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsModelRuntime, jsCreateAgentSessionServices,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { resolvePath } from "../coding-agent/js/paths.mjs";
import { loadPromptTemplates, loadSkills } from "../coding-agent/js/resources.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof JsModelRuntime !== "function" || typeof jsCreateAgentSessionServices !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime and session services are required");
}

const workspace = fileURLToPath(new URL("../../build/sdk-models-store-routing", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "case-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function model(provider, id) {
  return {
    id, name: id, api: "memory", provider, baseUrl: "https://example.test/v1",
    reasoning: false, input: ["text"], contextWindow: 1000, maxTokens: 100,
  };
}

function memoryStore(seed = {}) {
  const data = new Map(Object.entries(seed).map(([id, entry]) => [id, structuredClone(entry)]));
  return {
    data,
    async read(providerId) { return data.get(providerId); },
    async write(providerId, entry) { data.set(providerId, structuredClone(entry)); },
    async delete(providerId) { data.delete(providerId); },
  };
}

function memoryHost() {
  const opened = [];
  const stores = new Map();
  return {
    opened,
    stores,
    openModelsStore(path) {
      opened.push(path);
      let store = stores.get(path);
      if (!store) {
        store = memoryStore();
        stores.set(path, store);
      }
      return store;
    },
  };
}

function nativeProvider(id, extras = {}) {
  return {
    id,
    auth: {
      apiKey: {
        name: "API key",
        check: async () => ({ type: "api_key", source: "registered" }),
        resolve: async () => ({ auth: {}, source: "registered" }),
      },
    },
    getModels: extras.getModels ?? (() => extras.models ?? []),
    refreshModels: extras.refreshModels,
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  };
}

function sessionHost(createModelRuntime, seen = { runtime: [], loader: [] }) {
  return {
    seen,
    resolvePath: (value, base) => resolvePath(value, base ?? "."),
    createModelRuntime: createOptions => {
      seen.runtime.push(createOptions);
      return createModelRuntime(createOptions);
    },
    createMemorySettings: initial => SettingsManager.inMemory(initial ?? {}),
    loadSkills: request => loadSkills({ ...request, homeDir: request.agentDir }),
    loadPromptTemplates: request => loadPromptTemplates({ ...request, homeDir: request.agentDir }),
    createResourceLoader: loaderOptions => {
      seen.loader.push(loaderOptions);
      return createExtensionResourceLoader(loaderOptions);
    },
  };
}

test("modelsStorePath without an injected opener stays rejected", async t => {
  const cwd = await fixture(t);
  await assert.rejects(
    () => ModelRuntime.create({ modelsStorePath: join(cwd, "models-store.json"), modelsPath: null }),
    /Disk model store is not supported/,
  );
  const adapter = sessionHost(options => ModelRuntime.create(options));
  await assert.rejects(
    () => jsCreateAgentSessionServices(
      { cwd, agentDir: cwd, modelsStorePath: join(cwd, "models-store.json") },
      adapter,
    ),
    /Disk model store is not supported/,
  );
  assert.equal(adapter.seen.runtime.length, 0);
});

test("modelsStorePath null and omitted paths keep the in-memory store", async t => {
  const host = memoryHost();
  const omitted = await ModelRuntime.create({ modelsPath: null, openModelsStore: host.openModelsStore });
  const nulled = await ModelRuntime.create({
    modelsPath: null, modelsStorePath: null, openModelsStore: host.openModelsStore,
  });
  t.after(() => omitted.dispose());
  t.after(() => nulled.dispose());
  assert.deepEqual(host.opened, []);
});

test("injected modelsStore wins over modelsStorePath and is not replaced", async t => {
  const host = memoryHost();
  const store = memoryStore({ dynamic: { models: [model("dynamic", "kept")], checkedAt: 1 } });
  const runtime = await ModelRuntime.create({
    modelsPath: null,
    modelsStore: store,
    modelsStorePath: "/tmp/ignored-models-store.json",
    openModelsStore: host.openModelsStore,
  });
  t.after(() => runtime.dispose());
  const seen = [];
  runtime.registerNativeProvider(nativeProvider("dynamic", {
    refreshModels: async context => { seen.push(context.stored?.models[0]?.id); },
  }));
  await runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  assert.deepEqual(host.opened, []);
  assert.deepEqual(seen, ["kept"]);
});

test("explicit modelsStorePath opens only through the injected memory host", async t => {
  const host = memoryHost();
  const path = "/tmp/explicit-models-store.json";
  await host.openModelsStore(path).write("dynamic", { models: [model("dynamic", "cached")], checkedAt: 1 });
  host.opened.length = 0;
  const runtime = await ModelRuntime.create({
    modelsPath: null,
    modelsStorePath: path,
    openModelsStore: host.openModelsStore.bind(host),
  });
  t.after(() => runtime.dispose());
  const seen = [];
  runtime.registerNativeProvider(nativeProvider("dynamic", {
    refreshModels: async context => {
      seen.push({
        stored: context.stored?.models[0]?.id,
        leaked: ["modelsStore", "modelsStorePath", "openModelsStore", "catalogLoader"]
          .filter(name => Object.hasOwn(context, name)),
      });
      await context.publish({ persist: { models: [model("dynamic", "fresh")], checkedAt: 2 } });
    },
  }));
  await runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  await runtime.refresh({ allowNetwork: false, providers: ["dynamic"] });
  assert.deepEqual(host.opened, [path]);
  assert.equal(seen[0].stored, "cached");
  assert.equal(seen.at(-1).stored, "fresh");
  assert.deepEqual(seen[0].leaked, []);
  assert.equal((await host.stores.get(path).read("dynamic")).models[0].id, "fresh");
});

test("session services forward modelsStorePath and opener only to the runtime factory", async t => {
  const cwd = await fixture(t);
  const host = memoryHost();
  const path = join(cwd, "models-store.json");
  const adapter = sessionHost(options => ModelRuntime.create(options));
  const services = await jsCreateAgentSessionServices({
    cwd,
    agentDir: cwd,
    modelsPath: null,
    modelsStorePath: path,
    openModelsStore: host.openModelsStore.bind(host),
  }, adapter);
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(adapter.seen.runtime[0].modelsStorePath, path);
  assert.equal(typeof adapter.seen.runtime[0].openModelsStore, "function");
  assert.equal(adapter.seen.runtime[0].modelsStore, undefined);
  assert.equal(adapter.seen.loader[0].modelsStorePath, undefined);
  assert.equal(adapter.seen.loader[0].openModelsStore, undefined);
  assert.equal(services.modelsStore, undefined);
  assert.deepEqual(host.opened, [path]);
});
