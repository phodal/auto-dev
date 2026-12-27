import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultPackageManager } from "../coding-agent/js/package-manager.mjs";

if (typeof kotlin.JsDefaultPackageManager !== "function") {
  throw new Error("Compiled Kotlin JsDefaultPackageManager is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK = process.platform === "win32" ? "junction" : "dir";

async function fixture(t, prefix = "sdk-package-missing-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  return { root, cwd, agentDir };
}

function layeredSettings({ global = [], project = [], trusted = true } = {}) {
  const layers = { global: { packages: global }, project: { packages: project } };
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

function manager(cwd, agentDir, settingsManager, host) {
  return new DefaultPackageManager({ cwd, agentDir, settingsManager, homeDir: undefined }, host);
}

async function writePackage(dir, name, version, marker) {
  await mkdir(join(dir, "extensions"), { recursive: true });
  await writeFile(join(dir, "package.json"), JSON.stringify({ name, version }));
  await writeFile(join(dir, "extensions", `${marker}.ts`), "export default function() {}\n");
  return join(dir, "extensions", `${marker}.ts`);
}

function extensionPaths(resolved) {
  return resolved.extensions.map(item => item.path);
}

function hostSpy(install) {
  const calls = [];
  return {
    calls,
    host: {
      async installPackage(request) {
        calls.push(request);
        if (typeof install !== "function") throw new Error("unexpected install");
        return install(request);
      },
    },
  };
}

test("authorized install emits progress and keeps a host-specified package root", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const installed = join(root, "hosted-pkg");
  const hostedFile = await writePackage(installed, "hosted-pkg", "1.0.0", "hosted");
  const settings = layeredSettings({ project: ["npm:hosted-pkg"] });
  const spy = hostSpy(async () => installed);
  const pm = manager(cwd, agentDir, settings, spy.host);
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  const resolved = await pm.resolve(async () => "install");
  assert.equal(spy.calls.length, 1);
  assert.equal(spy.calls[0].source, "npm:hosted-pkg");
  assert.equal(extensionPaths(resolved).includes(hostedFile), true);
  assert.deepEqual(resolved.installFailures, []);
  assert.deepEqual(events, [
    { type: "start", action: "install", source: "npm:hosted-pkg", message: "Installing npm:hosted-pkg..." },
    { type: "complete", action: "install", source: "npm:hosted-pkg" },
  ]);
});

test("authorized install failure emits error progress and reports the host message", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = layeredSettings({ project: ["npm:broken-package"] });
  const spy = hostSpy(async () => {
    throw new Error("npm install broken-package failed with code 1");
  });
  const pm = manager(cwd, agentDir, settings, spy.host);
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  const resolved = await pm.resolve(async () => "install");
  assert.equal(spy.calls.length, 1);
  assert.deepEqual(resolved.installFailures, [{
    source: "npm:broken-package",
    scope: "project",
    message: "npm install broken-package failed with code 1",
  }]);
  assert.equal(resolved.extensions.some(item => item.metadata?.origin === "package"), false);
  assert.deepEqual(events, [
    { type: "start", action: "install", source: "npm:broken-package", message: "Installing npm:broken-package..." },
    {
      type: "error", action: "install", source: "npm:broken-package",
      message: "npm install broken-package failed with code 1",
    },
  ]);
});

test("resolve without onMissing does not install or emit progress", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = layeredSettings({ project: ["npm:missing-package"] });
  const spy = hostSpy();
  const pm = manager(cwd, agentDir, settings, spy.host);
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  const resolved = await pm.resolve();
  assert.equal(spy.calls.length, 0);
  assert.equal(events.length, 0);
  assert.equal(resolved.installFailures.some(item => item.source === "npm:missing-package"), true);
});

test("onMissing skip and error keep Pi missing-source behavior", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = layeredSettings({ project: ["npm:missing-package"] });
  const spy = hostSpy();
  const pm = manager(cwd, agentDir, settings, spy.host);
  const events = [];
  pm.setProgressCallback(event => events.push(event));
  const skipped = await pm.resolve(async () => "skip");
  assert.deepEqual(skipped.installFailures, []);
  assert.equal(spy.calls.length, 0);
  await assert.rejects(() => pm.resolve(async () => "error"), /Missing source: npm:missing-package/);
  assert.equal(spy.calls.length, 0);
  assert.equal(events.length, 0);
});

test("npm leaf and package.json symlink escapes stay unloaded", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const outsideLeaf = join(root, "outside-leaf");
  await writePackage(outsideLeaf, "escaped-leaf", "1.0.0", "escaped-leaf");
  await mkdir(join(cwd, ".pi", "npm", "node_modules"), { recursive: true });
  await symlink(outsideLeaf, join(cwd, ".pi", "npm", "node_modules", "escaped-leaf"), DIRECTORY_LINK);

  const manifestPkg = join(cwd, ".pi", "npm", "node_modules", "escaped-manifest");
  const outsideManifest = join(root, "outside-manifest.json");
  await mkdir(join(manifestPkg, "extensions"), { recursive: true });
  await writeFile(join(manifestPkg, "extensions", "escaped-manifest.ts"), "export default function() {}\n");
  await writeFile(outsideManifest, JSON.stringify({ name: "escaped-manifest", version: "1.0.0" }));
  await symlink(outsideManifest, join(manifestPkg, "package.json"));

  const settings = layeredSettings({ project: ["npm:escaped-leaf", "npm:escaped-manifest"] });
  const spy = hostSpy();
  const pm = manager(cwd, agentDir, settings, spy.host);
  const resolved = await pm.resolve();
  assert.equal(extensionPaths(resolved).some(path => path.includes("escaped-leaf") || path.includes("escaped-manifest")), false);
  assert.equal(resolved.installFailures.some(item => item.source === "npm:escaped-leaf"), true);
  assert.equal(resolved.installFailures.some(item => item.source === "npm:escaped-manifest"), true);
  assert.equal(spy.calls.length, 0);
});

test("installed npm name, range and package.json bounds are verified", async t => {
  const { root, cwd, agentDir } = await fixture(t);

  const wrong = join(root, "wrong-name");
  await writePackage(wrong, "other-name", "1.0.0", "wrong");
  const wrongSpy = hostSpy(async () => wrong);
  const wrongPm = manager(cwd, agentDir, layeredSettings({ project: ["npm:wanted-name"] }), wrongSpy.host);
  const wrongResolved = await wrongPm.resolve(async () => "install");
  assert.equal(wrongSpy.calls.length, 1);
  assert.equal(extensionPaths(wrongResolved).some(path => path.includes("wrong")), false);
  assert.equal(wrongResolved.installFailures.some(item => item.source === "npm:wanted-name"), true);

  const ranged = join(root, "ranged-pkg");
  await writePackage(ranged, "ranged-pkg", "2.0.0", "ranged");
  const rangeSpy = hostSpy(async () => ranged);
  const rangePm = manager(cwd, agentDir, layeredSettings({ project: ["npm:ranged-pkg@^1.0.0"] }), rangeSpy.host);
  const rangeResolved = await rangePm.resolve(async () => "install");
  assert.equal(rangeSpy.calls.length, 1);
  assert.equal(extensionPaths(rangeResolved).some(path => path.includes("ranged")), false);
  assert.equal(rangeResolved.installFailures.some(item => item.source === "npm:ranged-pkg@^1.0.0"), true);

  const escaped = join(root, "escaped-install");
  const outsideManifest = join(root, "escaped-install.json");
  await mkdir(join(escaped, "extensions"), { recursive: true });
  await writeFile(join(escaped, "extensions", "escaped-install.ts"), "export default function() {}\n");
  await writeFile(outsideManifest, JSON.stringify({ name: "escaped-install", version: "1.0.0" }));
  await symlink(outsideManifest, join(escaped, "package.json"));
  const escapeSpy = hostSpy(async () => escaped);
  const escapePm = manager(cwd, agentDir, layeredSettings({ project: ["npm:escaped-install"] }), escapeSpy.host);
  const escapeResolved = await escapePm.resolve(async () => "install");
  assert.equal(escapeSpy.calls.length, 1);
  assert.equal(extensionPaths(escapeResolved).some(path => path.includes("escaped-install")), false);
  assert.equal(escapeResolved.installFailures.some(item => item.source === "npm:escaped-install"), true);

  const matched = join(root, "matched-pkg");
  const matchedFile = await writePackage(matched, "matched-pkg", "1.2.0", "matched");
  const matchSpy = hostSpy(async () => matched);
  const matchPm = manager(cwd, agentDir, layeredSettings({ project: ["npm:matched-pkg@^1.0.0"] }), matchSpy.host);
  const matchResolved = await matchPm.resolve(async () => "install");
  assert.equal(extensionPaths(matchResolved).includes(matchedFile), true);
  assert.deepEqual(matchResolved.installFailures, []);
});

test("managed npm install rejects a leaf symlink that leaves the install root", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const outside = join(root, "outside-managed");
  await writePackage(outside, "managed-pkg", "1.0.0", "managed-escape");
  const leaf = join(cwd, ".pi", "npm", "node_modules", "managed-pkg");
  await mkdir(join(cwd, ".pi", "npm", "node_modules"), { recursive: true });
  const spy = hostSpy(async () => {
    await symlink(outside, leaf, DIRECTORY_LINK);
    return leaf;
  });
  const pm = manager(cwd, agentDir, layeredSettings({ project: ["npm:managed-pkg"] }), spy.host);
  const resolved = await pm.resolve(async () => "install");
  assert.equal(spy.calls.length, 1);
  assert.equal(extensionPaths(resolved).some(path => path.includes("managed-escape") || path.startsWith(outside)), false);
  assert.equal(resolved.installFailures.some(item => item.source === "npm:managed-pkg"), true);
});
