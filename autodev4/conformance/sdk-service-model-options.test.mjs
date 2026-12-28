import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  jsCreateAgentSessionServices, JsModelRuntime, JsSessionResourceLoader,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { ConfigValues } from "../coding-agent/js/config-values.mjs";
import { ModelRegistry, clearApiKeyCache } from "../coding-agent/js/model-registry.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { resolvePath } from "../coding-agent/js/paths.mjs";
import { loadPromptTemplates, loadSkills } from "../coding-agent/js/resources.mjs";
import { createAgentSessionServices } from "../coding-agent/js/runtime.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof jsCreateAgentSessionServices !== "function" || typeof JsModelRuntime !== "function" ||
    typeof JsSessionResourceLoader !== "function") {
  throw new Error("Compiled Kotlin session services and ModelRuntime are required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-service-model-options-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

test("session-scoped catalog capabilities are lazy, survive reload, and cannot leak to another session", async t => {
  const cwd = await fixture(t);
  const modelsPath = join(cwd, "models.json");
  const catalog = key => JSON.stringify({ providers: { local: {
    baseUrl: "https://local.test", api: "openai-completions",
    apiKey: key, authHeader: true, headers: { "x-v": "scope-$NAME" },
    models: [{ id: "small", headers: { "x-project": "${NAME}-project" } }],
  } } });
  await writeFile(modelsPath, catalog("!token"));
  const commands = [];
  const configValues = new ConfigValues({
    environment: name => name === "NAME" ? "local" : undefined,
    execute(command) {
      commands.push(command);
      return command === "token" ? "key-" + commands.length : undefined;
    },
  });
  const services = await createAgentSessionServices({ cwd, agentDir: cwd, modelsPath, configValues });
  t.after(() => services.resourceLoader.dispose());
  t.after(() => services.modelRuntime.dispose());
  const registry = new ModelRegistry(services.modelRuntime);
  const untrusted = await ModelRuntime.create({ modelsPath });
  t.after(() => untrusted.dispose());
  assert.match(untrusted.getError(), /command values are not supported/);
  await assert.rejects(ModelRuntime.create({ modelsPath, configValues: { allowsCommands: true } }), /ConfigValues/);
  await registry.refresh();
  assert.deepEqual(registry.getProviderAuthStatus("local"), { configured: true, source: "models_json_command" });
  assert.equal(registry.getAvailable()[0].id, "small");
  assert.deepEqual(commands, []);
  const model = registry.find("local", "small");
  const auth = await registry.getApiKeyAndHeaders(model);
  assert.equal(auth.apiKey, "key-1");
  assert.deepEqual(auth.headers, { "x-v": "scope-local", "x-project": "local-project", Authorization: "Bearer key-1" });
  assert.equal((await registry.getApiKeyAndHeaders(model)).apiKey, "key-2");
  const override = await services.modelRuntime.getAuth(model, { apiKey: "override", env: { NAME: "override" } });
  assert.equal(override.auth.headers.Authorization, "Bearer override");
  assert.equal(override.auth.headers["x-v"], "scope-override");
  assert.equal(override.auth.headers["x-project"], "override-project");
  assert.deepEqual(commands, ["token", "token"]);
  await writeFile(modelsPath, catalog("!private-command"));
  await registry.refresh();
  assert.equal(commands.length, 2);
  const failure = await registry.getApiKeyAndHeaders(registry.find("local", "small"));
  assert.equal(failure.ok, false);
  assert.match(failure.error, /shell command/);
  assert.doesNotMatch(failure.error, /private-command/);
  assert.equal(commands.length, 3);
  assert.equal(configValues.resolveConfigValue("!token"), "key-4");
  assert.equal(configValues.resolveConfigValue("!token"), "key-4");
  clearApiKeyCache(configValues);
  assert.equal(configValues.resolveConfigValue("!token"), "key-5");
});

function memoryStore(initial = {}) {
  const data = { ...initial };
  return {
    async read(providerId) { return data[providerId]; },
    async list() {
      return Object.entries(data).map(([providerId, credential]) => ({ providerId, type: credential.type }));
    },
    async modify(providerId, update) {
      const next = await update(data[providerId]);
      if (next) data[providerId] = next;
      return data[providerId];
    },
    async delete(providerId) { delete data[providerId]; },
    data,
  };
}

function modelsStore() {
  const data = new Map();
  return {
    async read(providerId) { return data.get(providerId); },
    async write(providerId, entry) { data.set(providerId, entry); },
    async delete(providerId) { data.delete(providerId); },
    data,
  };
}

function catalog(modelsPath, id) {
  return writeFile(modelsPath, JSON.stringify({
    providers: {
      local: {
        baseUrl: "https://local.test/v1",
        api: "openai-completions",
        apiKey: "catalog-key",
        models: [{ id, name: id }],
      },
    },
  }));
}

function nativeProvider(id) {
  return {
    id,
    auth: {
      apiKey: {
        name: "API key",
        login: async () => ({ type: "api_key", key: `${id}-login-key` }),
        resolve: async ({ credential }) =>
          credential ? { auth: { apiKey: credential.key }, source: "stored" } : undefined,
      },
    },
    getModels: () => [{
      id: "chat", name: "chat", api: "openai-completions", provider: id, input: ["text"],
      baseUrl: "https://local.test/v1", contextWindow: 1000, maxTokens: 100,
    }],
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  };
}

function host(overrides = {}) {
  const seen = { runtime: [], loader: [] };
  return {
    seen,
    resolvePath: (value, base) => resolvePath(value, base ?? "."),
    createModelRuntime: createOptions => {
      seen.runtime.push(createOptions);
      return (overrides.createModelRuntime ?? (options => ModelRuntime.create(options)))(createOptions);
    },
    createSettingsManager: (cwd, agentDir) => SettingsManager.create(cwd, agentDir, { projectDirName: ".pi" }),
    createMemorySettings: initial => SettingsManager.inMemory(initial ?? {}),
    loadSkills: request => loadSkills({ ...request, homeDir: request.agentDir }),
    loadPromptTemplates: request => loadPromptTemplates({ ...request, homeDir: request.agentDir }),
    createResourceLoader: loaderOptions => {
      seen.loader.push(loaderOptions);
      return createExtensionResourceLoader(loaderOptions);
    },
    ...overrides.host,
  };
}

async function createWithHost(options, overrides) {
  const adapter = host(overrides);
  const services = await jsCreateAgentSessionServices(options, adapter);
  return { services, seen: adapter.seen };
}

function publicKeys(services) {
  return Object.keys(services).sort();
}

test("omitted model options stay offline and do not load project or agent catalogs", async t => {
  const cwd = await fixture(t);
  const agentDir = join(cwd, "agent");
  await mkdir(agentDir, { recursive: true });
  await catalog(join(cwd, "models.json"), "project-model");
  await catalog(join(agentDir, "models.json"), "agent-model");
  const { services, seen } = await createWithHost({ cwd, agentDir });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(seen.runtime.length, 1);
  assert.equal(seen.runtime[0].modelsPath, null);
  assert.equal(seen.runtime[0].allowModelNetwork, false);
  assert.equal(seen.runtime[0].credentials, undefined);
  assert.equal(seen.runtime[0].modelsStore, undefined);
  assert.equal(seen.runtime[0].apiProviders, undefined);
  assert.equal(seen.runtime[0].authPath, undefined);
  assert.equal(seen.runtime[0].modelsStorePath, undefined);
  assert.deepEqual(services.modelRuntime.getModels(), []);
  assert.equal(services.modelRuntime.getModel("local", "project-model"), undefined);
  assert.equal(services.modelRuntime.getModel("local", "agent-model"), undefined);
});

test("host-supplied credentials, modelsPath, modelsStore, apiProviders and signal reach only the runtime factory", async t => {
  const cwd = await fixture(t);
  const modelsPath = join(cwd, "models.json");
  await catalog(modelsPath, "catalog-model");
  const credentials = memoryStore();
  const store = modelsStore();
  const apiProviders = [{ id: "injected-api" }];
  const signal = new AbortController().signal;
  let loaderSawCredentials = false;
  const { services, seen } = await createWithHost({
    cwd,
    agentDir: cwd,
    credentials,
    modelsPath,
    modelsStore: store,
    apiProviders,
    modelRuntimeSignal: signal,
    resourceLoaderOptions: {
      extensionFactories: [pi => {
        loaderSawCredentials = Object.hasOwn(pi, "credentials") || pi.credentials != null;
      }],
    },
  });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(seen.runtime[0].credentials, credentials);
  assert.equal(seen.runtime[0].modelsPath, modelsPath);
  assert.equal(seen.runtime[0].modelsStore, store);
  assert.equal(seen.runtime[0].apiProviders, apiProviders);
  assert.equal(seen.runtime[0].signal, signal);
  assert.equal(seen.runtime[0].allowModelNetwork, false);
  assert.equal(seen.loader[0].credentials, undefined);
  assert.equal(loaderSawCredentials, false);
  assert.deepEqual(publicKeys(services), [
    "agentDir", "cwd", "diagnostics", "modelRuntime", "resourceLoader", "settingsManager",
  ]);
  assert.equal(services.credentials, undefined);
  assert.equal(services.modelsStore, undefined);
  assert.equal(services.apiProviders, undefined);
  assert.equal(services.modelRuntime.getModel("local", "catalog-model").id, "catalog-model");
  services.modelRuntime.registerNativeProvider(nativeProvider("login-target"));
  await services.modelRuntime.login("login-target", "api_key", { prompt: async () => "unused", notify() {} });
  assert.deepEqual(await credentials.read("login-target"), { type: "api_key", key: "login-target-login-key" });
});

test("plain signal is forwarded when modelRuntimeSignal is omitted", async t => {
  const cwd = await fixture(t);
  const signal = new AbortController().signal;
  const { services, seen } = await createWithHost({ cwd, agentDir: cwd, signal });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(seen.runtime[0].signal, signal);
});

test("relative, traversal and credential catalog paths are rejected before factory create", async t => {
  const cwd = await fixture(t);
  await catalog(join(cwd, "models.json"), "silent-model");
  const adapter = host();
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, modelsPath: "models.json" }, adapter),
    /absolute/,
  );
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, modelsPath: `${cwd}/../models.json` }, adapter),
    /traversal/,
  );
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, modelsPath: join(cwd, "auth.json") }, adapter),
    /credential/,
  );
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, modelsPath: join(cwd, ".env.json") }, adapter),
    /credential/,
  );
  assert.equal(adapter.seen.runtime.length, 0);
});

test("disk credential, disk store and network options stay strictly rejected", async t => {
  const cwd = await fixture(t);
  const adapter = host();
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, authPath: join(cwd, "auth.json") }, adapter),
    /Disk credential storage is not supported/,
  );
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, modelsStorePath: join(cwd, "models-store.json") }, adapter),
    /Disk model store is not supported/,
  );
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, catalogBaseUrl: "https://catalog.test" }, adapter),
    /Remote catalog lookup is not supported/,
  );
  await assert.rejects(
    () => jsCreateAgentSessionServices({ cwd, agentDir: cwd, allowModelNetwork: true }, adapter),
    /Network model discovery is not supported/,
  );
  assert.equal(adapter.seen.runtime.length, 0);
});

test("injected runtime keeps caller ownership and ignores extra create options", async t => {
  const cwd = await fixture(t);
  const modelRuntime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  let disposed = 0;
  const close = modelRuntime.dispose.bind(modelRuntime);
  modelRuntime.dispose = () => { disposed += 1; return close(); };
  t.after(() => close());
  const credentials = memoryStore({ local: { type: "api_key", key: "unused-key" } });
  const { services, seen } = await createWithHost({
    cwd,
    agentDir: cwd,
    modelRuntime,
    credentials,
    modelsPath: join(cwd, "models.json"),
    modelsStore: modelsStore(),
    apiProviders: [{ id: "ignored" }],
  });
  assert.equal(services.modelRuntime, modelRuntime);
  assert.equal(seen.runtime.length, 0);
  assert.equal(disposed, 0);
  services.modelRuntime.registerNativeProvider(nativeProvider("local"));
  await assert.rejects(
    () => services.modelRuntime.login("local", "api_key", { prompt: async () => "unused", notify() {} }),
    /login is not supported/,
  );
  assert.deepEqual(await credentials.read("local"), { type: "api_key", key: "unused-key" });
});

test("later-step failure disposes a created runtime and leaves injected credentials caller-owned", async t => {
  const cwd = await fixture(t);
  const credentials = memoryStore();
  let disposed = 0;
  const settingsManager = SettingsManager.inMemory();
  settingsManager.reload = async () => { throw new Error("settings reload failed"); };
  await assert.rejects(
    () => createWithHost({ cwd, agentDir: cwd, credentials, settingsManager }, {
      createModelRuntime: async options => {
        const runtime = await ModelRuntime.create(options);
        const close = runtime.dispose.bind(runtime);
        runtime.dispose = () => { disposed += 1; return close(); };
        return runtime;
      },
    }),
    /settings reload failed/,
  );
  assert.equal(disposed, 1);
  await credentials.modify("local", async () => ({ type: "api_key", key: "after-failure" }));
  assert.deepEqual(await credentials.read("local"), { type: "api_key", key: "after-failure" });
});

test("aborted modelRuntimeSignal rejects and does not keep a created runtime", async t => {
  const cwd = await fixture(t);
  const controller = new AbortController();
  controller.abort();
  let created = 0;
  let disposed = 0;
  await assert.rejects(
    () => createWithHost({ cwd, agentDir: cwd, modelRuntimeSignal: controller.signal }, {
      createModelRuntime: async options => {
        created += 1;
        const runtime = await ModelRuntime.create(options);
        const close = runtime.dispose.bind(runtime);
        runtime.dispose = () => { disposed += 1; return close(); };
        return runtime;
      },
    }),
  );
  assert.equal(created, 0);
  assert.equal(disposed, 0);
});

test("explicit invalid models.json becomes a warning diagnostic", async t => {
  const cwd = await fixture(t);
  const modelsPath = join(cwd, "models.json");
  await writeFile(modelsPath, "{");
  const services = await createAgentSessionServices({ cwd, agentDir: cwd, modelsPath });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  const warnings = services.diagnostics.filter(item => item.message.startsWith("models.json error:"));
  assert.equal(warnings.length, 1);
  assert.equal(warnings[0].type, "warning");
});

test("public factory still requires compiled Kotlin and does not invent a catalog", async t => {
  const cwd = await fixture(t);
  const services = await createAgentSessionServices({ cwd, agentDir: cwd });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.equal(typeof services.modelRuntime.registerProvider, "function");
  assert.deepEqual(services.modelRuntime.getModels(), []);
  await assert.rejects(() => services.modelRuntime.login("local", "api_key", {}), /login is not supported/);
  assert.equal(resolve(cwd), services.cwd);
});
