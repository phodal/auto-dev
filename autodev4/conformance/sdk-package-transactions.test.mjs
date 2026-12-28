import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultPackageManager } from "../coding-agent/js/package-manager.mjs";
import {
  FileSettingsStorage, InMemorySettingsStorage, SettingsManager,
} from "../coding-agent/js/settings.mjs";

if (typeof kotlin.JsDefaultPackageManager !== "function" || typeof kotlin.JsSettingsManager !== "function") {
  throw new Error("Compiled Kotlin package manager and settings manager are required");
}
if (typeof kotlin.JsSettingsManager.prototype.editPackages !== "function") {
  throw new Error("Compiled Kotlin JsSettingsManager.editPackages is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t, prefix = "sdk-package-transactions-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  return { root, cwd, agentDir };
}

async function writePackage(dir, name, version, marker) {
  await mkdir(join(dir, "extensions"), { recursive: true });
  await writeFile(join(dir, "package.json"), JSON.stringify({ name, version }));
  await writeFile(join(dir, "extensions", `${marker}.ts`), "export default function() {}\n");
  return join(dir, "extensions", `${marker}.ts`);
}

function manager(cwd, agentDir, settingsManager, host = {}) {
  return new DefaultPackageManager({ cwd, agentDir, settingsManager }, host);
}

function persistedPackages(storage) {
  return SettingsManager.fromStorage(storage, { projectTrusted: true }).getGlobalSettings().packages ?? [];
}

test("two settings instances apply package edits against the locked latest list", async t => {
  const { cwd, agentDir } = await fixture(t);
  const storage = new FileSettingsStorage(cwd, agentDir, ".pi");
  const first = SettingsManager.fromStorage(storage, { projectTrusted: true });
  const second = SettingsManager.fromStorage(storage, { projectTrusted: true });
  const host = { installPackage: async () => {}, removePackage: async () => {}, updatePackage: async () => {} };
  assert.equal(manager(cwd, agentDir, first, host).addSourceToSettings("npm:a"), true);
  assert.equal(manager(cwd, agentDir, second, host).addSourceToSettings("npm:b"), true);
  assert.deepEqual(persistedPackages(storage).slice().sort(), ["npm:a", "npm:b"]);

  const memory = new InMemorySettingsStorage();
  memory.withLock("global", () => JSON.stringify({ packages: [] }));
  const left = SettingsManager.fromStorage(memory, { projectTrusted: true });
  const right = SettingsManager.fromStorage(memory, { projectTrusted: true });
  assert.equal(manager(cwd, agentDir, left, host).addSourceToSettings("npm:a"), true);
  assert.equal(manager(cwd, agentDir, right, host).addSourceToSettings("npm:b"), true);
  await left.reload();
  await right.reload();
  assert.deepEqual((left.getPackages() ?? []).slice().sort(), ["npm:a", "npm:b"]);
  assert.deepEqual((right.getPackages() ?? []).slice().sort(), ["npm:a", "npm:b"]);
});

test("failed settings writes throw and do not report a successful package edit", async t => {
  const { cwd, agentDir } = await fixture(t);
  const storage = {
    current: JSON.stringify({ theme: "dark", packages: ["npm:keep"] }),
    read() { return this.current; },
    path() { return join(agentDir, "settings.json"); },
    withLock(_scope, transform) {
      const next = transform(this.current);
      if (next !== undefined) throw new Error("simulated settings write failure");
    },
  };
  const settings = SettingsManager.fromStorage(storage, { projectTrusted: true });
  settings.setTheme("light");
  assert.equal(settings.getTheme(), "dark");
  assert.equal(settings.drainErrors().some(item => /simulated settings write failure/.test(item.error.message)), true);

  const pm = manager(cwd, agentDir, settings, { installPackage: async () => {} });
  assert.throws(() => pm.addSourceToSettings("npm:new"), /simulated settings write failure|Settings write failed/);
  assert.deepEqual(settings.getPackages(), ["npm:keep"]);
  await assert.rejects(() => pm.installAndPersist("npm:new"), /simulated settings write failure|Settings write failed/);
  assert.deepEqual(JSON.parse(storage.current).packages, ["npm:keep"]);
});

test("removing a missing package does not populate an absent package list", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = SettingsManager.inMemory({ theme: "dark" }, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings);
  assert.equal(pm.removeSourceFromSettings("npm:missing"), false);
  assert.deepEqual(settings.getGlobalSettings(), { theme: "dark" });
});

test("a storage adapter can explicitly reject a synchronous edit", async t => {
  const { cwd, agentDir } = await fixture(t);
  for (const writer of [
    { editPackages(_scope, edit) { edit([]); return false; } },
    { setPackages() { return false; } },
  ]) {
    const pm = manager(cwd, agentDir, { getGlobalSettings: () => ({}), ...writer });
    assert.throws(() => pm.addSourceToSettings("npm:example"), /Settings write failed/);
  }
});

test("installAndPersist keeps a verified custom directory for the next resolve", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const custom = join(root, "custom-hosted");
  const marker = await writePackage(custom, "hosted-pkg", "1.0.0", "hosted");
  const settings = SettingsManager.inMemory({}, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async () => custom,
    removePackage: async () => {},
    updatePackage: async () => {},
  });
  await pm.installAndPersist("npm:hosted-pkg");
  assert.equal(pm.getInstalledPath("npm:hosted-pkg", "user"), custom);
  assert.equal(pm.listConfiguredPackages()[0]?.installedPath, custom);
  const resolved = await pm.resolve();
  assert.equal(resolved.extensions.some(item => item.path === marker), true);
  assert.equal(resolved.extensions.some(item => item.metadata?.source === "npm:hosted-pkg"), true);
  assert.deepEqual(resolved.installFailures, []);
});

test("an explicit host root wins over a pre-existing managed installation", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const custom = join(root, "selected");
  const source = "npm:hosted-pkg@^1";
  const old = join(agentDir, "npm", "node_modules", "hosted-pkg");
  const oldFile = await writePackage(old, "hosted-pkg", "1.0.0", "old");
  const chosen = await writePackage(custom, "hosted-pkg", "1.1.0", "chosen");
  const settings = SettingsManager.inMemory({}, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, { installPackage: async () => custom });
  await pm.installAndPersist(source);
  assert.equal(pm.getInstalledPath(source, "user"), custom);
  assert.deepEqual((await pm.resolve()).extensions.map(e => e.path), [chosen]);
  await rm(custom, { recursive: true });
  assert.equal(pm.getInstalledPath(source, "user"), old);
  assert.deepEqual((await pm.resolve()).extensions.map(e => e.path), [oldFile]);
});

test("remembered installs stay isolated by scope, source and version", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const userDir = join(root, "user-hosted");
  const projectDir = join(root, "project-hosted");
  const otherDir = join(root, "other-hosted");
  const userFile = await writePackage(userDir, "hosted-pkg", "1.0.0", "user-hosted");
  const projectFile = await writePackage(projectDir, "hosted-pkg", "1.0.0", "project-hosted");
  await writePackage(otherDir, "other-pkg", "1.0.0", "other-hosted");
  const settings = SettingsManager.inMemory({}, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async request => {
      if (request.source.startsWith("npm:other-pkg")) return otherDir;
      return request.scope === "project" ? projectDir : userDir;
    },
    removePackage: async () => {},
    updatePackage: async () => {},
  });
  await pm.installAndPersist("npm:hosted-pkg@1.0.0");
  await pm.installAndPersist("npm:hosted-pkg@1.0.0", { local: true });
  await pm.installAndPersist("npm:other-pkg");
  const resolved = await pm.resolve();
  assert.equal(resolved.extensions.some(item => item.path === projectFile), true);
  assert.equal(resolved.extensions.some(item => item.path === userFile), false);
  assert.equal(resolved.extensions.some(item => item.metadata?.source === "npm:other-pkg"), true);
  assert.equal(pm.getInstalledPath("npm:hosted-pkg@1.0.0", "user"), userDir);
  assert.equal(pm.getInstalledPath("npm:hosted-pkg@1.0.0", "project"), projectDir);

  settings.setProjectPackages([]);
  settings.setPackages(["npm:hosted-pkg@2.0.0"]);
  const mismatched = await pm.resolve();
  assert.equal(mismatched.extensions.some(item => item.path === userFile), false);
  assert.equal(mismatched.installFailures.some(item => item.source === "npm:hosted-pkg@2.0.0"), true);
});

test("remove, update and missing directories drop remembered installs", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const first = join(root, "first-hosted");
  const second = join(root, "second-hosted");
  const firstFile = await writePackage(first, "hosted-pkg", "1.0.0", "first");
  const secondFile = await writePackage(second, "hosted-pkg", "1.1.0", "second");
  let current = first;
  const settings = SettingsManager.inMemory({}, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async () => current,
    removePackage: async () => { current = join(root, "removed-hosted"); },
    updatePackage: async () => second,
  });
  await pm.installAndPersist("npm:hosted-pkg");
  assert.equal((await pm.resolve()).extensions.some(item => item.path === firstFile), true);

  await pm.update("npm:hosted-pkg");
  const updated = await pm.resolve();
  assert.equal(updated.extensions.some(item => item.path === secondFile), true);
  assert.equal(updated.extensions.some(item => item.path === firstFile), false);
  assert.equal(pm.getInstalledPath("npm:hosted-pkg", "user"), second);

  await rm(second, { recursive: true, force: true });
  const missing = await pm.resolve();
  assert.equal(missing.extensions.some(item => item.path === secondFile), false);
  assert.equal(missing.installFailures.some(item => item.source === "npm:hosted-pkg"), true);
  assert.equal(pm.getInstalledPath("npm:hosted-pkg", "user"), undefined);

  current = first;
  await writePackage(first, "hosted-pkg", "1.0.0", "first");
  await pm.installAndPersist("npm:hosted-pkg");
  assert.equal(await pm.removeAndPersist("npm:hosted-pkg"), true);
  const removed = await pm.resolve();
  assert.equal(removed.extensions.some(item => item.path === firstFile), false);
  assert.deepEqual(settings.getPackages(), []);
});

test("unverified host directories are not remembered", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const wrong = join(root, "wrong-hosted");
  await writePackage(wrong, "other-name", "1.0.0", "wrong");
  const settings = SettingsManager.inMemory({}, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async () => wrong,
  });
  await assert.rejects(() => pm.installAndPersist("npm:hosted-pkg"), /installed directory|does not match/);
  assert.deepEqual(settings.getPackages(), []);
  const resolved = await pm.resolve();
  assert.equal(resolved.extensions.some(item => item.path.includes("wrong")), false);
});

test("remembered custom installs keep PackageSource filters and original metadata", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const custom = join(root, "filtered-hosted");
  await mkdir(join(custom, "extensions"), { recursive: true });
  await writeFile(join(custom, "package.json"), JSON.stringify({ name: "hosted-pkg", version: "1.0.0" }));
  await writeFile(join(custom, "extensions", "keep.ts"), "export default function() {}\n");
  await writeFile(join(custom, "extensions", "skip.ts"), "export default function() {}\n");
  const settings = SettingsManager.inMemory({
    packages: [{
      source: "npm:hosted-pkg",
      extensions: ["extensions/keep.ts"],
      skills: [],
      prompts: [],
      themes: [],
    }],
  }, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async () => custom,
    removePackage: async () => {},
    updatePackage: async () => {},
  });
  await pm.install("npm:hosted-pkg");
  const resolved = await pm.resolve();
  const kept = resolved.extensions.find(item => item.path === join(custom, "extensions", "keep.ts"));
  const skipped = resolved.extensions.find(item => item.path === join(custom, "extensions", "skip.ts"));
  assert.equal(kept?.enabled, true);
  assert.equal(kept?.metadata?.source, "npm:hosted-pkg");
  assert.equal(skipped?.enabled, false);
  assert.equal(pm.listConfiguredPackages()[0]?.filtered, true);
  assert.equal(pm.listConfiguredPackages()[0]?.installedPath, custom);
});
