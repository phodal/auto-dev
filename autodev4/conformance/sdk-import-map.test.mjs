import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { discoverAndLoadExtensions, loadExtensions } from "../coding-agent/js/trusted-extensions.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, "sdk-import-map-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  return { root, cwd, agentDir };
}

test("sdkImport stays off unless the host opts in", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "needs-sdk.mjs"), `
    import { getAgentDir } from "@earendil-works/pi-coding-agent";
    void getAgentDir;
    export default pi => pi.registerCommand("test", { handler: async () => {} });
  `);
  const denied = await discoverAndLoadExtensions([], cwd, agentDir);
  t.after(() => denied.dispose());
  assert.equal(denied.extensions.length, 0);
  assert.equal(denied.errors.length, 1);
  assert.match(denied.errors[0].error, /Failed to load extension/);
  assert.deepEqual(denied.warnings, []);
});

test("opt-in sdkImport binds getAgentDir to the host agentDir and exports SDK functions", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "extensions", "reads-sdk.mjs"), `
    import { getAgentDir, createExtensionRuntime, CONFIG_DIR_NAME } from "@earendil-works/pi-coding-agent";
    if (typeof createExtensionRuntime !== "function") throw new Error("missing SDK export");
    if (CONFIG_DIR_NAME !== ".pi") throw new Error("missing CONFIG_DIR_NAME");
    if (getAgentDir() !== ${JSON.stringify(agentDir)}) throw new Error("agentDir mismatch: " + getAgentDir());
    export default pi => pi.registerCommand("sdk", { handler: async () => {} });
  `);
  const loaded = await discoverAndLoadExtensions([], cwd, agentDir, { sdkImport: true });
  t.after(() => loaded.dispose());
  assert.equal(loaded.errors.length, 0);
  assert.equal(loaded.extensions.length, 1);
  assert.equal(loaded.extensions[0].commands.has("sdk"), true);
  assert.deepEqual(loaded.warnings, []);
});

test("physical ancestor package wins over the opt-in SDK alias", async t => {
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
  assert.equal(loaded.extensions.length, 1);
  assert.equal(loaded.extensions[0].commands.has("physical-dependency"), true);
  assert.deepEqual(loaded.warnings, []);
});

test("opt-in hook does not intercept pi-ai, subpaths, or nested parents", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeFile(join(agentDir, "helper.mjs"), `
    import { getAgentDir } from "@earendil-works/pi-coding-agent";
    export const dir = getAgentDir;
  `);
  await writeFile(join(agentDir, "extensions", "nested.mjs"), `
    import { dir } from "../helper.mjs";
    void dir;
    export default pi => pi.registerCommand("nested", { handler: async () => {} });
  `);
  await writeFile(join(agentDir, "extensions", "subpath.mjs"), `
    import "@earendil-works/pi-coding-agent/rpc-entry";
    export default pi => pi.registerCommand("subpath", { handler: async () => {} });
  `);
  const nested = await discoverAndLoadExtensions([], cwd, agentDir, { sdkImport: true });
  t.after(() => nested.dispose());
  assert.equal(nested.extensions.length, 0);
  assert.equal(nested.errors.length, 2);
  await assert.rejects(import("@earendil-works/pi-coding-agent"), /Cannot find|ERR_MODULE_NOT_FOUND/);
  await assert.rejects(import("@earendil-works/pi-ai/oauth"), /Cannot find|ERR_MODULE_NOT_FOUND/);
});

test("missing default factory uses the Pi error text", async t => {
  const { cwd, agentDir } = await fixture(t);
  const file = join(cwd, "no-default.mjs");
  await writeFile(file, "export function notDefault() {}\n");
  const loaded = await loadExtensions([file], cwd);
  t.after(() => loaded.dispose());
  assert.equal(loaded.errors.length, 1);
  assert.equal(loaded.errors[0].error, "Extension does not export a valid factory function: " + file);
  assert.deepEqual(loaded.warnings, []);
});
