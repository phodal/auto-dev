import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { loadModelsConfig } from "../coding-agent/js/model-config.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

const workspace = fileURLToPath(new URL("../../build/catalog-directory-tests", import.meta.url));

function fixture(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(workspace, "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

test("absolute directory modelsPath is an unavailable catalog with diagnostic", async t => {
  const dir = fixture(t);
  writeFileSync(join(dir, "models.json"), JSON.stringify({
    providers: { hidden: { models: [{ id: "secret", api: "memory" }] } },
  }));
  const started = Date.now();
  await assert.rejects(() => loadModelsConfig(dir), /regular file/);
  assert.equal(Date.now() - started < 2000, true);

  const runtime = await ModelRuntime.create({ modelsPath: dir, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  assert.match(runtime.getError(), /Failed to load models\.json/);
  assert.match(runtime.getError(), /directory/);
  assert.ok(runtime.getError().includes(dir));
  assert.equal(runtime.getModel("hidden", "secret"), undefined);
});

test("directory catalogs keep existing path protections", async t => {
  const dir = fixture(t);
  await assert.rejects(() => loadModelsConfig("models.json"), /absolute/);
  await assert.rejects(() => loadModelsConfig(`${dir}/../secret.json`), /traversal/);
  await assert.rejects(() => loadModelsConfig(join(dir, "auth.json")), /credential/);
  await assert.rejects(() => loadModelsConfig(join(dir, ".env.json")), /credential/);
  writeFileSync(join(dir, "notes.txt"), "{}");
  await assert.rejects(() => loadModelsConfig(join(dir, "notes.txt")), /JSON/);
  const missing = await loadModelsConfig(join(dir, "missing.json"));
  assert.equal(missing.getError(), undefined);
  assert.deepEqual(missing.getProviderIds(), []);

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

  const huge = join(dir, "huge.json");
  writeFileSync(huge, `{"providers":{},"pad":"${"x".repeat(1_048_576)}"}`);
  await assert.rejects(() => loadModelsConfig(huge), /size limit/);

  const parsed = await loadModelsConfig(target);
  assert.equal(parsed.getError(), undefined);
});
