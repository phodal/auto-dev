import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { pathToFileURL, fileURLToPath } from "node:url";
import {
  clearExtensionCache, discoverAndLoadExtensions, loadExtensions, loadExtensionsCached,
} from "../coding-agent/js/trusted-extensions.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK_TYPE = process.platform === "win32" ? "junction" : "dir";

async function fixture(t, prefix = "sdk-import-reload-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  return { root, cwd, agentDir };
}

function commandExt(name) {
  return `export default pi => pi.registerCommand(${JSON.stringify(name)}, { handler: async () => {} });\n`;
}

test("regression #8092 loads a pnpm TypeScript extension and its store dependency", async t => {
  const { root } = await fixture(t, "sdk-import-8092-");
  const storePkgDir = join(root, "node_modules", ".pnpm", "@test+ext@1.0.0", "node_modules", "@test");
  const extDir = join(storePkgDir, "ext");
  const depDir = join(storePkgDir, "dep");
  await mkdir(extDir, { recursive: true });
  await mkdir(depDir, { recursive: true });
  await writeFile(join(depDir, "index.js"), "export const value = 42;\n");
  await writeFile(join(extDir, "helper.ts"), "export const extra: number = 1;\n");
  await writeFile(join(extDir, "index.ts"), `
    import { value } from "@test/dep";
    import { extra } from "./helper.ts";
    const total: number = value + extra;
    export default pi => {
      if (value !== 42) throw new Error("dep mismatch: " + value);
      pi.registerCommand("pnpm-ts-" + total, { handler: async () => {} });
    };
  `);
  const topLevel = join(root, "node_modules", "@test");
  await mkdir(topLevel, { recursive: true });
  await symlink(join(storePkgDir, "ext"), join(topLevel, "ext"), DIRECTORY_LINK_TYPE);
  const entry = join(topLevel, "ext", "index.ts");
  const result = await loadExtensions([entry], root);
  t.after(() => result.dispose());
  assert.deepEqual(result.errors, []);
  assert.equal(result.extensions.length, 1);
  assert.equal(result.extensions[0].commands.has("pnpm-ts-43"), true);
  await writeFile(join(extDir, "helper.ts"), "export const extra: number = 2;\n");
  await result.reload();
  assert.deepEqual(result.errors, []);
  assert.equal(result.extensions[0].commands.has("pnpm-ts-44"), true);
  assert.equal(result.extensions[0].commands.has("pnpm-ts-43"), false);
});

test("compiled mjs and js entries still load beside TypeScript", async t => {
  const { cwd } = await fixture(t);
  const mjs = join(cwd, "entry.mjs");
  const js = join(cwd, "entry.js");
  await writeFile(join(cwd, "package.json"), JSON.stringify({ type: "module" }));
  await writeFile(mjs, commandExt("from-mjs"));
  await writeFile(js, commandExt("from-js"));
  const loaded = await loadExtensions([mjs, js], cwd);
  t.after(() => loaded.dispose());
  assert.deepEqual(loaded.errors, []);
  assert.equal(loaded.extensions[0].commands.has("from-mjs"), true);
  assert.equal(loaded.extensions[1].commands.has("from-js"), true);
});

test("reload reevaluates a relative helper for the same loader generation", async t => {
  const { cwd } = await fixture(t);
  await writeFile(join(cwd, "helper.mjs"), "export const value = 1;\n");
  await writeFile(join(cwd, "entry.mjs"), `
    import { value } from "./helper.mjs";
    export default pi => pi.registerCommand("v" + value, { handler: async () => {} });
  `);
  const loaded = await loadExtensions([join(cwd, "entry.mjs")], cwd);
  t.after(() => loaded.dispose());
  assert.equal(loaded.extensions[0].commands.has("v1"), true);
  await writeFile(join(cwd, "helper.mjs"), "export const value = 2;\n");
  await loaded.reload();
  assert.deepEqual(loaded.errors, []);
  assert.equal(loaded.extensions[0].commands.has("v2"), true);
  assert.equal(loaded.extensions[0].commands.has("v1"), false);
});

test("import hooks are removed after load and do not strip unrelated modules", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "sdk.mjs"), `
    import { getAgentDir } from "@earendil-works/pi-coding-agent";
    export default pi => {
      if (getAgentDir() !== ${JSON.stringify(agentDir)}) throw new Error("agentDir");
      pi.registerCommand("sdk", { handler: async () => {} });
    };
  `);
  const loaded = await discoverAndLoadExtensions([], cwd, agentDir, { sdkImport: true });
  t.after(() => loaded.dispose());
  assert.equal(loaded.errors.length, 0);
  await assert.rejects(import("@earendil-works/pi-coding-agent"), /Cannot find|ERR_MODULE_NOT_FOUND/);

  const stray = join(root, "node_modules", "stray", "index.ts");
  await mkdir(join(root, "node_modules", "stray"), { recursive: true });
  await writeFile(stray, "export const n: number = 1;\n");
  await assert.rejects(import(pathToFileURL(stray).href), /node_modules|Stripping types/);
});

test("concurrent sdkImport sessions keep distinct agentDir bindings", async t => {
  const first = await fixture(t, "sdk-import-reload-a-");
  const second = await fixture(t, "sdk-import-reload-b-");
  const source = agentDir => `
    import { getAgentDir } from "@earendil-works/pi-coding-agent";
    await new Promise(resolve => setTimeout(resolve, 40));
    if (getAgentDir() !== ${JSON.stringify(agentDir)}) throw new Error("agentDir " + getAgentDir());
    export default pi => pi.registerCommand("bound", { handler: async () => {} });
  `;
  await writeFile(join(first.agentDir, "extensions", "one.mjs"), source(first.agentDir));
  await writeFile(join(second.agentDir, "extensions", "two.mjs"), source(second.agentDir));
  const [left, right] = await Promise.all([
    discoverAndLoadExtensions([], first.cwd, first.agentDir, { sdkImport: true }),
    discoverAndLoadExtensions([], second.cwd, second.agentDir, { sdkImport: true }),
  ]);
  t.after(() => left.dispose());
  t.after(() => right.dispose());
  assert.deepEqual(left.errors, []);
  assert.deepEqual(right.errors, []);
  assert.equal(left.extensions[0].commands.has("bound"), true);
  assert.equal(right.extensions[0].commands.has("bound"), true);
});

test("physical ancestor package still wins over the opt-in SDK alias", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const dependencyDir = join(root, "node_modules", "@earendil-works", "pi-coding-agent");
  await mkdir(dependencyDir, { recursive: true });
  await writeFile(join(root, "package.json"), JSON.stringify({
    name: "application", type: "module",
    dependencies: { "@earendil-works/pi-coding-agent": "1.0.0" },
  }));
  await writeFile(join(dependencyDir, "package.json"), JSON.stringify({
    name: "@earendil-works/pi-coding-agent", type: "module", exports: "./index.js",
  }));
  await writeFile(join(dependencyDir, "index.js"), "export const physicalDependency = true;");
  await writeFile(join(cwd, ".pi", "extensions", "compiled-esm-extension.js"), `
    import { physicalDependency } from "@earendil-works/pi-coding-agent";
    export default pi => {
      if (physicalDependency) pi.registerCommand("physical-dependency", { handler: async () => {} });
    };
  `);
  await writeFile(join(cwd, "package.json"), JSON.stringify({ type: "module" }));
  const loaded = await discoverAndLoadExtensions([], cwd, agentDir, { sdkImport: true });
  t.after(() => loaded.dispose());
  assert.deepEqual(loaded.errors, []);
  assert.equal(loaded.extensions[0].commands.has("physical-dependency"), true);
});

test("discoverAndLoadExtensions reload picks up added and removed files", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "keep.mjs"), commandExt("keep"));
  const loaded = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => loaded.dispose());
  assert.deepEqual(loaded.extensions.map(item => item.commands.has("keep")), [true]);
  await writeFile(join(agentDir, "extensions", "added.mjs"), commandExt("added"));
  await rm(join(agentDir, "extensions", "keep.mjs"));
  await loaded.reload();
  assert.deepEqual(loaded.errors, []);
  assert.equal(loaded.extensions.length, 1);
  assert.equal(loaded.extensions[0].commands.has("added"), true);
  assert.equal(loaded.extensions[0].commands.has("keep"), false);
});

test("explicit loadExtensions reload keeps the original path list", async t => {
  const { cwd, agentDir } = await fixture(t);
  const explicit = join(cwd, "explicit.mjs");
  await writeFile(explicit, commandExt("explicit"));
  const loaded = await loadExtensions([explicit], cwd);
  t.after(() => loaded.dispose());
  await writeFile(join(agentDir, "extensions", "discovered.mjs"), commandExt("discovered"));
  await loaded.reload();
  assert.equal(loaded.extensions.length, 1);
  assert.equal(loaded.extensions[0].commands.has("explicit"), true);
  assert.equal(loaded.extensions[0].commands.has("discovered"), false);
});

const CACHE_STATE = "__sdkImportReloadFactoryCache";

function cacheState() {
  globalThis[CACHE_STATE] ??= { moduleLoads: 0, factoryRuns: 0 };
  return globalThis[CACHE_STATE];
}

function resetCacheState() {
  delete globalThis[CACHE_STATE];
}

async function writeCountingExtension(filePath) {
  await writeFile(filePath, `
    const state = (globalThis.${CACHE_STATE} ??= {});
    state.moduleLoads = (state.moduleLoads ?? 0) + 1;
    export default function () {
      state.factoryRuns = (state.factoryRuns ?? 0) + 1;
    }
  `);
}

test("cached same-cwd loads reuse modules and rerun factories", async t => {
  const { root, cwd } = await fixture(t, "sdk-import-cache-same-");
  clearExtensionCache();
  resetCacheState();
  t.after(() => { clearExtensionCache(); resetCacheState(); });
  const extensionPath = join(root, "counting.mjs");
  await writeCountingExtension(extensionPath);
  const first = await loadExtensionsCached([extensionPath], cwd);
  const second = await loadExtensionsCached([extensionPath], cwd);
  t.after(() => first.dispose());
  t.after(() => second.dispose());
  assert.deepEqual(cacheState(), { moduleLoads: 1, factoryRuns: 2 });
  assert.notEqual(first.extensions[0], second.extensions[0]);
  assert.notEqual(first.runtime, second.runtime);
});

test("direct loadExtensions calls skip the factory cache", async t => {
  const { root, cwd } = await fixture(t, "sdk-import-cache-direct-");
  clearExtensionCache();
  resetCacheState();
  t.after(() => { clearExtensionCache(); resetCacheState(); });
  const extensionPath = join(root, "counting.mjs");
  await writeCountingExtension(extensionPath);
  const first = await loadExtensions([extensionPath], cwd);
  const second = await loadExtensions([extensionPath], cwd);
  t.after(() => first.dispose());
  t.after(() => second.dispose());
  assert.deepEqual(cacheState(), { moduleLoads: 2, factoryRuns: 2 });
});

test("factory cache stays scoped to one cwd and bumps generation on clear", async t => {
  const { root } = await fixture(t, "sdk-import-cache-cwd-");
  clearExtensionCache();
  resetCacheState();
  t.after(() => { clearExtensionCache(); resetCacheState(); });
  const firstCwd = join(root, "first");
  const secondCwd = join(root, "second");
  await mkdir(firstCwd, { recursive: true });
  await mkdir(secondCwd, { recursive: true });
  const extensionPath = join(root, "counting.mjs");
  await writeCountingExtension(extensionPath);
  const first = await loadExtensionsCached([extensionPath], firstCwd);
  const second = await loadExtensionsCached([extensionPath], secondCwd);
  const third = await loadExtensionsCached([extensionPath], secondCwd);
  t.after(() => first.dispose());
  t.after(() => second.dispose());
  t.after(() => third.dispose());
  assert.deepEqual(cacheState(), { moduleLoads: 2, factoryRuns: 3 });
  clearExtensionCache();
  const fourth = await loadExtensionsCached([extensionPath], secondCwd);
  t.after(() => fourth.dispose());
  assert.deepEqual(cacheState(), { moduleLoads: 3, factoryRuns: 4 });
});

test("clearExtensionCache during import does not republish the stale factory", async t => {
  const { root, cwd } = await fixture(t, "sdk-import-cache-clear-");
  clearExtensionCache();
  t.after(() => clearExtensionCache());
  const extensionPath = join(root, "version.mjs");
  await writeFile(extensionPath, "export default pi => pi.registerCommand(\"v1\", { handler: async () => {} });\n");
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  let started;
  const began = new Promise(resolve => { started = resolve; });
  let loads = 0;
  const importer = async source => {
    loads += 1;
    const current = loads;
    const loaded = await import(pathToFileURL(source).href + "?cache-clear=" + current);
    if (current === 1) {
      started();
      await gate;
    }
    return loaded;
  };
  const pendingOld = loadExtensionsCached([extensionPath], cwd, { importer });
  await began;
  await writeFile(extensionPath, "export default pi => pi.registerCommand(\"v2\", { handler: async () => {} });\n");
  clearExtensionCache();
  const pendingNew = loadExtensionsCached([extensionPath], cwd, { importer });
  release();
  const [oldLoad, newLoad] = await Promise.all([pendingOld, pendingNew]);
  t.after(() => oldLoad.dispose());
  t.after(() => newLoad.dispose());
  assert.deepEqual(oldLoad.errors, []);
  assert.deepEqual(newLoad.errors, []);
  assert.equal(oldLoad.extensions[0].commands.has("v1"), true);
  assert.equal(newLoad.extensions[0].commands.has("v2"), true);
  const reused = await loadExtensionsCached([extensionPath], cwd, { importer });
  t.after(() => reused.dispose());
  assert.equal(loads, 2);
  assert.equal(reused.extensions[0].commands.has("v2"), true);
  assert.equal(reused.extensions[0].commands.has("v1"), false);
});

test("concurrent cached loaders keep importer and agentDir scopes apart", async t => {
  const { root, cwd } = await fixture(t, "sdk-import-cache-scope-");
  clearExtensionCache();
  t.after(() => clearExtensionCache());
  const extensionPath = join(root, "shared.mjs");
  await writeFile(extensionPath, commandExt("shared"));
  let leftLoads = 0;
  let rightLoads = 0;
  const leftImporter = async source => {
    leftLoads += 1;
    await new Promise(resolve => setTimeout(resolve, 30));
    return import(pathToFileURL(source).href + "?left=" + leftLoads);
  };
  const rightImporter = async source => {
    rightLoads += 1;
    await new Promise(resolve => setTimeout(resolve, 30));
    return import(pathToFileURL(source).href + "?right=" + rightLoads);
  };
  const [left, right] = await Promise.all([
    loadExtensionsCached([extensionPath], cwd, { importer: leftImporter }),
    loadExtensionsCached([extensionPath], cwd, { importer: rightImporter }),
  ]);
  t.after(() => left.dispose());
  t.after(() => right.dispose());
  assert.deepEqual(left.errors, []);
  assert.deepEqual(right.errors, []);
  assert.equal(leftLoads, 1);
  assert.equal(rightLoads, 1);

  const agentA = join(root, "agent-a");
  const agentB = join(root, "agent-b");
  await mkdir(agentA, { recursive: true });
  await mkdir(agentB, { recursive: true });
  const bound = join(root, "bound.mjs");
  await writeFile(bound, `
    import { getAgentDir } from "@earendil-works/pi-coding-agent";
    await new Promise(resolve => setTimeout(resolve, 40));
    export default pi => pi.registerCommand("dir-" + getAgentDir().split("/").pop(), { handler: async () => {} });
  `);
  const [boundA, boundB] = await Promise.all([
    loadExtensionsCached([bound], cwd, { sdkImport: true, agentDir: agentA }),
    loadExtensionsCached([bound], cwd, { sdkImport: true, agentDir: agentB }),
  ]);
  t.after(() => boundA.dispose());
  t.after(() => boundB.dispose());
  assert.deepEqual(boundA.errors, []);
  assert.deepEqual(boundB.errors, []);
  assert.equal(boundA.extensions[0].commands.has("dir-agent-a"), true);
  assert.equal(boundB.extensions[0].commands.has("dir-agent-b"), true);
  const reuseA = await loadExtensionsCached([bound], cwd, { sdkImport: true, agentDir: agentA });
  const reuseA2 = await loadExtensionsCached([bound], cwd, { sdkImport: true, agentDir: agentA });
  t.after(() => reuseA.dispose());
  t.after(() => reuseA2.dispose());
  assert.equal(reuseA.extensions[0].commands.has("dir-agent-a"), true);
  assert.equal(reuseA2.extensions[0].commands.has("dir-agent-a"), true);
  assert.notEqual(reuseA.extensions[0], reuseA2.extensions[0]);
});

test("same host reuses one cache generation until clearExtensionCache", async t => {
  const { root, cwd } = await fixture(t, "sdk-import-cache-host-");
  clearExtensionCache();
  resetCacheState();
  t.after(() => { clearExtensionCache(); resetCacheState(); });
  const extensionPath = join(root, "counting.mjs");
  await writeCountingExtension(extensionPath);
  let loads = 0;
  const importer = async source => {
    loads += 1;
    return import(pathToFileURL(source).href + "?host=" + loads);
  };
  const first = await loadExtensionsCached([extensionPath], cwd, { importer });
  const second = await loadExtensionsCached([extensionPath], cwd, { importer });
  t.after(() => first.dispose());
  t.after(() => second.dispose());
  assert.equal(loads, 1);
  assert.deepEqual(cacheState(), { moduleLoads: 1, factoryRuns: 2 });
  clearExtensionCache();
  const third = await loadExtensionsCached([extensionPath], cwd, { importer });
  t.after(() => third.dispose());
  assert.equal(loads, 2);
  assert.deepEqual(cacheState(), { moduleLoads: 2, factoryRuns: 3 });
});
