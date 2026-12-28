import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { loadModelsConfig } from "../coding-agent/js/model-config.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

const workspace = fileURLToPath(new URL("../../build/catalog-refresh-tests", import.meta.url));

function catalogDir(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(workspace, "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function writeCatalog(dir, baseUrl, ids, extra = {}) {
  const modelsPath = join(dir, "models.json");
  const gateway = {
    baseUrl, api: "openai-completions", apiKey: "test-key",
    models: ids.map(id => ({ id })), ...extra,
  };
  writeFileSync(modelsPath, JSON.stringify({ providers: { gateway } }));
  return modelsPath;
}

function nativeProvider(id, models) {
  return {
    id,
    auth: { apiKey: { name: "Key", resolve: async () => ({ auth: {}, source: "test" }) } },
    getModels: () => models.map(model => ({
      api: "openai-completions", provider: id, input: ["text"],
      baseUrl: "https://native.test/v1", contextWindow: 1000, maxTokens: 100, ...model,
    })),
    stream() { throw new Error("unused"); },
    streamSimple() { throw new Error("unused"); },
  };
}

test("cancelled scoped refresh keeps previously available IDs with current catalog definitions", async t => {
  const dir = catalogDir(t);
  const modelsPath = writeCatalog(dir, "https://old.example/v1", ["removed", "kept"]);
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });
  const available = () => runtime.getAvailableSnapshot().filter(model => model.provider === "gateway");
  assert.deepEqual(available().map(model => model.id), ["removed", "kept"]);
  assert.equal(runtime.getError(), undefined);

  writeCatalog(dir, "https://new.example/v1", ["kept", "added"]);
  const controller = new AbortController();
  const refresh = runtime.refresh({ providers: ["gateway"], allowNetwork: false, signal: controller.signal });
  controller.abort();
  assert.equal((await refresh).aborted, true);
  assert.deepEqual(runtime.getModels("gateway").map(model => model.id), ["kept", "added"]);
  assert.deepEqual(available().map(model => ({ id: model.id, baseUrl: model.baseUrl })), [
    { id: "kept", baseUrl: "https://new.example/v1" },
  ]);

  await runtime.refresh({ providers: ["gateway"], allowNetwork: false });
  assert.deepEqual(available().map(model => model.id), ["kept", "added"]);
  await runtime.dispose();
});

test("refresh reloads models.json and merges the new catalog onto an injected native provider", async t => {
  const dir = catalogDir(t);
  const modelsPath = join(dir, "models.json");
  writeFileSync(modelsPath, JSON.stringify({
    providers: { native: { modelOverrides: { account: { contextWindow: 1111 } } } },
  }));
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });
  runtime.registerNativeProvider(nativeProvider("native", [{ id: "account", name: "Account" }]));
  assert.equal(runtime.getModel("native", "account").contextWindow, 1111);

  writeFileSync(modelsPath, JSON.stringify({
    providers: {
      native: {
        baseUrl: "https://catalog.test/v1",
        models: [{ id: "local", api: "openai-completions" }],
        modelOverrides: { account: { contextWindow: 4242 } },
      },
    },
  }));
  await runtime.refresh({ allowNetwork: false });
  assert.equal(runtime.getModel("native", "account").contextWindow, 4242);
  assert.equal(runtime.getModel("native", "local").baseUrl, "https://catalog.test/v1");
  assert.equal(runtime.getRegisteredNativeProvider("native").id, "native");
  await runtime.dispose();
});

test("catalog parse errors surface on getError and clear after a successful reload", async t => {
  const dir = catalogDir(t);
  const modelsPath = join(dir, "models.json");
  writeFileSync(modelsPath, "{");
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });
  assert.match(runtime.getError(), /Failed to parse models.json/);
  writeCatalog(dir, "https://ok.example/v1", ["chat"]);
  await runtime.refresh({ allowNetwork: false });
  assert.equal(runtime.getError(), undefined);
  assert.equal(runtime.getModel("gateway", "chat").id, "chat");
  await runtime.dispose();
});

test("refresh rejects command values, credential files, symlinks and pipes", async t => {
  const dir = catalogDir(t);
  const modelsPath = writeCatalog(dir, "https://ok.example/v1", ["chat"]);
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });

  writeFileSync(modelsPath, JSON.stringify({
    providers: { gateway: { apiKey: "!echo secret", baseUrl: "https://local.test/v1", models: [{ id: "chat" }] } },
  }));
  await runtime.refresh({ allowNetwork: false });
  assert.match(runtime.getError(), /command values are not supported/);

  await assert.rejects(() => loadModelsConfig(join(dir, "auth.json")), /credential|JSON|absolute/);
  writeFileSync(join(dir, "auth.json"), "{}");
  await assert.rejects(() => loadModelsConfig(join(dir, "auth.json")), /credential/);
  writeFileSync(join(dir, ".env.json"), "{}");
  await assert.rejects(() => loadModelsConfig(join(dir, ".env.json")), /credential/);
  writeFileSync(join(dir, "Auth.json"), "{}");
  await assert.rejects(() => loadModelsConfig(join(dir, "Auth.json")), /credential/);

  const target = join(dir, "real.json");
  writeFileSync(target, JSON.stringify({ providers: {} }));
  const link = join(dir, "link.json");
  symlinkSync(target, link);
  await assert.rejects(() => loadModelsConfig(link), /symbolic link/);

  const pipe = join(dir, "pipe.json");
  assert.equal(spawnSync("mkfifo", [pipe]).status, 0);
  const started = Date.now();
  await assert.rejects(() => loadModelsConfig(pipe), /regular file/);
  assert.equal(Date.now() - started < 2000, true);
  await runtime.dispose();
});

test("overlapping refreshes keep the latest catalog and ignore a missing implicit path", async t => {
  const dir = catalogDir(t);
  const modelsPath = writeCatalog(dir, "https://one.example/v1", ["one"]);
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });
  writeCatalog(dir, "https://two.example/v1", ["two"]);
  const first = runtime.refresh({ allowNetwork: false });
  writeCatalog(dir, "https://three.example/v1", ["three"]);
  const second = runtime.refresh({ allowNetwork: false });
  await Promise.all([first, second]);
  assert.deepEqual(runtime.getModels("gateway").map(model => model.id), ["three"]);
  assert.equal(runtime.getModel("gateway", "three").baseUrl, "https://three.example/v1");

  const isolated = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  await isolated.refresh({ allowNetwork: false });
  assert.deepEqual(isolated.getModels(), []);
  await isolated.dispose();
  await runtime.dispose();
});

test("refresh keeps the catalog path captured at create", async t => {
  const dir = catalogDir(t);
  const first = join(dir, "first.json");
  const second = join(dir, "second.json");
  writeFileSync(first, JSON.stringify({
    providers: { gateway: { baseUrl: "https://one.example/v1", api: "openai-completions", models: [{ id: "one" }] } },
  }));
  writeFileSync(second, JSON.stringify({
    providers: { gateway: { baseUrl: "https://two.example/v1", api: "openai-completions", models: [{ id: "two" }] } },
  }));
  const options = { modelsPath: first, allowModelNetwork: false };
  const runtime = await ModelRuntime.create(options);
  options.modelsPath = second;
  await runtime.refresh({ allowNetwork: false });
  assert.deepEqual(runtime.getModels("gateway").map(model => model.id), ["one"]);
  assert.equal(runtime.getModel("gateway", "one").baseUrl, "https://one.example/v1");
  await runtime.dispose();
});

test("oversized catalogs fail the bounded read", async t => {
  const dir = catalogDir(t);
  const modelsPath = join(dir, "huge.json");
  writeFileSync(modelsPath, `{"providers":{},"pad":"${"x".repeat(1_048_576)}"}`);
  await assert.rejects(() => loadModelsConfig(modelsPath), /size limit/);
});
