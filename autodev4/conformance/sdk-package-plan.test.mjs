import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import fs from "node:fs";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { resolvePath } from "../coding-agent/js/paths.mjs";

if (typeof kotlin.JsDefaultPackageManager !== "function") {
  throw new Error("Compiled Kotlin JsDefaultPackageManager is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t, prefix = "sdk-package-plan-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  return { root, cwd, agentDir };
}

function join(...parts) {
  return path.join(...parts);
}

function piSettings(trusted = true) {
  const layers = { global: { packages: [] }, project: { packages: [] } };
  return {
    isProjectTrusted: () => trusted,
    getGlobalSettings: () => layers.global,
    getProjectSettings: () => trusted ? layers.project : {},
    setPackages(packages) { layers.global = { ...layers.global, packages }; },
    setProjectPackages(packages) {
      if (!trusted) throw new Error("Project is not trusted; refusing to write project settings");
      layers.project = { ...layers.project, packages };
    },
  };
}

function host(extra = {}) {
  return {
    fs,
    path,
    resolvePath,
    hashSha256: value => createHash("sha256").update(value).digest("hex"),
    ...extra,
  };
}

function manager(cwd, agentDir, settingsManager, extraHost = {}) {
  return new kotlin.JsDefaultPackageManager({ cwd, agentDir, settingsManager }, host(extraHost));
}

function stored(settings) {
  return settings.getGlobalSettings().packages ?? [];
}

test("settings writes use PackagePlan relative paths and keep filters", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pkgDir = join(cwd, "packages", "local-global-pkg");
  await mkdir(join(pkgDir, "extensions"), { recursive: true });
  await writeFile(join(pkgDir, "extensions", "index.ts"), "export default function() {}\n");
  const settings = piSettings();
  const pm = manager(cwd, agentDir, settings);
  assert.equal(pm.addSourceToSettings("./packages/local-global-pkg"), true);
  const expectedRel = path.relative(agentDir, pkgDir);
  assert.equal(stored(settings)[0], expectedRel.startsWith(".") ? expectedRel : `./${expectedRel}`);
  assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v1"), true);
  assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v1"), false);
  assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v2"), true);
  assert.equal(pm.removeSourceFromSettings(`${pkgDir}/`), true);
  settings.setPackages([{
    source: "git:github.com/user/repo@v1",
    extensions: ["extensions/main.ts"],
    skills: [],
  }]);
  assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v2"), true);
  assert.deepEqual(stored(settings), [{
    source: "git:github.com/user/repo@v2",
    extensions: ["extensions/main.ts"],
    skills: [],
  }]);
});

test("install, remove and update fail without an explicit host and leave settings unchanged", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings();
  settings.setPackages(["npm:example"]);
  const pm = manager(cwd, agentDir, settings);
  await assert.rejects(() => pm.install("npm:missing-package"), /explicit host/);
  await assert.rejects(() => pm.remove("npm:example"), /explicit host/);
  await assert.rejects(() => pm.update(), /explicit host/);
  await assert.rejects(() => pm.installAndPersist("npm:missing-package"), /explicit host/);
  assert.deepEqual(stored(settings), ["npm:example"]);
});

test("local install checks the path and local remove keeps the source directory", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pkgDir = join(cwd, "local-pkg");
  await mkdir(pkgDir, { recursive: true });
  const settings = piSettings();
  const calls = [];
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async request => { calls.push(["install", request]); },
    removePackage: async request => { calls.push(["remove", request]); },
  });
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  await pm.installAndPersist("./local-pkg");
  assert.equal(calls.length, 0);
  assert.equal(stored(settings).length, 1);
  assert.equal(events.some(event => event.type === "start" && event.action === "install"), true);
  assert.equal(events.some(event => event.type === "complete" && event.action === "install"), true);
  await assert.rejects(() => pm.install("./missing-local"), /Path does not exist/);
  assert.equal(await pm.removeAndPersist("./local-pkg"), true);
  assert.equal(existsSync(pkgDir), true);
  assert.deepEqual(stored(settings), []);
  assert.equal(calls.length, 0);
});

test("remote install persists only after the host succeeds", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings();
  const requests = [];
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async request => {
      requests.push(request);
      if (request.source === "npm:broken") throw new Error("simulated install failure");
    },
  });
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  await assert.rejects(() => pm.installAndPersist("npm:broken"), /simulated install failure/);
  assert.deepEqual(stored(settings), []);
  assert.equal(events.some(event => event.type === "start" && event.action === "install"), true);
  assert.equal(events.some(event => event.type === "error" && event.action === "install"), true);
  await pm.install("npm:tools", { local: true });
  assert.deepEqual(requests.at(-1), { source: "npm:tools", scope: "project" });
  assert.deepEqual(stored(settings), []);
  await pm.installAndPersist("npm:tools");
  assert.deepEqual(requests.at(-1), { source: "npm:tools", scope: "user" });
  assert.deepEqual(stored(settings), ["npm:tools"]);
});

test("removeAndPersist writes settings only after host removal", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings();
  settings.setPackages(["npm:tools"]);
  const pm = manager(cwd, agentDir, settings, {
    removePackage: async request => {
      if (request.source === "npm:tools" && request.scope === "user") throw new Error("simulated remove failure");
    },
  });
  await assert.rejects(() => pm.removeAndPersist("npm:tools"), /simulated remove failure/);
  assert.deepEqual(stored(settings), ["npm:tools"]);
  const ok = manager(cwd, agentDir, settings, {
    removePackage: async request => {
      assert.deepEqual(request, { source: "npm:tools", scope: "user" });
    },
  });
  assert.equal(await ok.removeAndPersist("npm:tools"), true);
  assert.deepEqual(stored(settings), []);
});

test("project install and remove require trust", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings(false);
  let called = false;
  const pm = manager(cwd, agentDir, settings, {
    installPackage: async () => { called = true; },
    removePackage: async () => { called = true; },
  });
  await assert.rejects(() => pm.install("npm:tools", { local: true }), /not trusted/);
  await assert.rejects(() => pm.remove("npm:tools", { local: true }), /not trusted/);
  assert.equal(called, false);
});

test("update uses PackagePlan lookup, skips pinned npm and autoload deltas", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings();
  settings.setProjectPackages(["npm:example"]);
  const lookup = manager(cwd, agentDir, settings);
  await assert.rejects(() => lookup.update("example"), /Did you mean npm:example/);
  settings.setProjectPackages(["git:github.com/example/repo"]);
  await assert.rejects(() => lookup.update("github.com/example/repo"), /Did you mean git:github.com\/example\/repo/);

  settings.setPackages(["npm:pinned@1.0.0", "./local-pkg"]);
  settings.setProjectPackages([]);
  await mkdir(join(cwd, "local-pkg"), { recursive: true });
  const idle = manager(cwd, agentDir, settings);
  await idle.update();

  const updates = [];
  settings.setPackages(["npm:pi-tools@1.0.0"]);
  settings.setProjectPackages([{ source: "npm:pi-tools", autoload: false, extensions: ["-extensions/foo.ts"] }]);
  const delta = manager(cwd, agentDir, settings, {
    updatePackage: async request => { updates.push(request); },
  });
  await delta.update();
  assert.deepEqual(updates, []);

  settings.setPackages([]);
  settings.setProjectPackages([{ source: "npm:pi-tools", autoload: false }]);
  await delta.update();
  assert.deepEqual(updates, [{ source: "npm:pi-tools", scope: "project" }]);
});

test("resolve forwards onMissing and local extension resolve emits no progress", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings();
  settings.setPackages(["npm:missing-package"]);
  const pm = manager(cwd, agentDir, settings);
  const skipped = await pm.resolve(async () => "skip");
  assert.deepEqual(skipped.installFailures, []);
  await assert.rejects(() => pm.resolve(async () => "error"), /Missing source: npm:missing-package/);
  const failed = await pm.resolve();
  assert.equal(failed.installFailures.some(item => item.source === "npm:missing-package"), true);

  const extPath = join(cwd, "ext.ts");
  await writeFile(extPath, "export default function() {}\n");
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  await pm.resolveExtensionSources([extPath]);
  assert.equal(events.length, 0);
});
