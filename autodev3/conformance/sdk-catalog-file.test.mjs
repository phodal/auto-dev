import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { loadModelsConfig } from "../coding-agent/js/model-config.mjs";
import { composeModelProvider } from "../coding-agent/js/provider-composer.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

const workspace = fileURLToPath(new URL("../../build/catalog-file-tests", import.meta.url));

function fixture(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(workspace, "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function write(dir, name, contents) {
  const path = join(dir, name);
  writeFileSync(path, contents);
  return path;
}

test("create without modelsPath does not read a catalog file", async () => {
  const runtime = await ModelRuntime.create({});
  assert.deepEqual(runtime.getModels(), []);
  assert.deepEqual(runtime.getRegisteredProviderIds(), []);
});

test("explicit models.json merges custom models onto a later native provider", async t => {
  const dir = fixture(t);
  const modelsPath = write(dir, "merge.json", JSON.stringify({
    providers: {
      native: {
        baseUrl: "http://127.0.0.1:9/v1",
        models: [{ id: "local", api: "openai-completions" }],
        modelOverrides: { account: { contextWindow: 4242 } },
      },
    },
  }));
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });
  runtime.registerNativeProvider({
    id: "native",
    auth: { apiKey: { name: "Key", resolve: async () => ({ auth: {}, source: "test" }) } },
    getModels: () => [{
      id: "account", name: "Account", api: "openai-completions", provider: "native",
      baseUrl: "https://native.test/v1", input: ["text"], contextWindow: 1000, maxTokens: 100,
    }],
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  });
  assert.equal(runtime.getModel("native", "account").contextWindow, 4242);
  assert.equal(runtime.getModel("native", "local").baseUrl, "http://127.0.0.1:9/v1");
  runtime.registerProvider("native", {
    models: [{ id: "extension-only", api: "openai-completions", baseUrl: "https://ext.test/v1" }],
  });
  assert.equal(runtime.getModel("native", "account"), undefined);
  assert.equal(runtime.getModel("native", "local"), undefined);
  assert.equal(runtime.getModel("native", "extension-only").id, "extension-only");
  await runtime.dispose();
});

test("catalog loader rejects unsafe paths and command values", async t => {
  const dir = fixture(t);
  await assert.rejects(() => loadModelsConfig("models.json"), /absolute/);
  await assert.rejects(() => loadModelsConfig(`${dir}/../secret.json`), /traversal/);
  await assert.rejects(() => loadModelsConfig(join(dir, "ok.json") + "\0"), /traversal/);
  if (process.platform !== "win32") {
    await assert.rejects(() => loadModelsConfig("C:/Windows/models.json"), /absolute/);
    await assert.rejects(() => loadModelsConfig("C:\\Windows\\models.json"), /absolute/);
  }
  await assert.rejects(() => loadModelsConfig(write(dir, "auth.json", "{}")), /credential/);
  await assert.rejects(() => loadModelsConfig(write(dir, "Auth.json", "{}")), /credential/);
  await assert.rejects(() => loadModelsConfig(write(dir, ".env.json", "{}")), /credential/);
  await assert.rejects(() => loadModelsConfig(write(dir, ".ENV.json", "{}")), /credential/);
  await assert.rejects(() => loadModelsConfig(write(dir, "notes.txt", "{}")), /JSON/);
  const target = write(dir, "real.json", JSON.stringify({ providers: {} }));
  const link = join(dir, "link.json");
  try { symlinkSync(target, link); } catch { /* already exists */ }
  await assert.rejects(() => loadModelsConfig(link), /symbolic link/);
  const commanded = await loadModelsConfig(write(dir, "command.json", JSON.stringify({
    providers: { local: { apiKey: "!echo secret", baseUrl: "https://local.test/v1", models: [{ id: "chat" }] } },
  })));
  assert.match(commanded.getError(), /command values are not supported/);
  const parsed = await loadModelsConfig(write(dir, "ok.json", JSON.stringify({
    providers: { local: { baseUrl: "https://local.test/v1", api: "memory", models: [{ id: "chat" }] } },
  })));
  assert.equal(parsed.getError(), undefined);
  assert.equal(parsed.getProvider("local").models[0].id, "chat");
});

test("catalog loader rejects directories without listing entries", async t => {
  const dir = fixture(t);
  const catalogDir = join(dir, "folder.json");
  mkdirSync(catalogDir);
  for (let index = 0; index < 32; index++) writeFileSync(join(catalogDir, `${index}.txt`), "x");
  const started = Date.now();
  await assert.rejects(() => loadModelsConfig(catalogDir), /regular file/);
  assert.equal(Date.now() - started < 2000, true);
});

test("composeModelProvider uses Kotlin overlay and keeps catalog merge under extension replace", async t => {
  const dir = fixture(t);
  const catalog = await loadModelsConfig(write(dir, "compose.json", JSON.stringify({
    providers: {
      native: { baseUrl: "https://catalog.test/v1", models: [{ id: "local", api: "memory" }] },
    },
  })));
  const native = {
    id: "native",
    getModels: () => [{ id: "account", api: "memory", provider: "native", baseUrl: "https://native.test/v1" }],
  };
  const merged = composeModelProvider("native", native, catalog, undefined);
  assert.deepEqual(merged.getModels().map(model => model.id).sort(), ["account", "local"]);
  const replaced = composeModelProvider("native", native, catalog, {
    models: [{ id: "extension-only", api: "memory", baseUrl: "https://ext.test/v1" }],
  });
  assert.deepEqual(replaced.getModels().map(model => model.id), ["extension-only"]);
});
