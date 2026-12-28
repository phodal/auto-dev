import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultPackageManager } from "../coding-agent/js/package-manager.mjs";
import { DefaultResourceLoader } from "../coding-agent/js/trusted-resources.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof kotlin.JsDefaultPackageManager !== "function" || typeof kotlin.JsDefaultResourceLoader !== "function") {
  throw new Error("Compiled Kotlin package manager and resource loader are required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK = process.platform === "win32" ? "junction" : "dir";

async function fixture(t, prefix = "sdk-package-cache-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  const homeDir = join(root, "home");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  await mkdir(homeDir, { recursive: true });
  return { root, cwd, agentDir, homeDir };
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

async function writeSkill(dir, name) {
  const skillDir = join(dir, name);
  await mkdir(skillDir, { recursive: true });
  await writeFile(join(skillDir, "SKILL.md"), `---\nname: ${name}\ndescription: ${name}\n---\n${name}\n`);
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

test("npm range loads a landed cache and mismatch stays missing", async t => {
  const { cwd, agentDir } = await fixture(t);
  const matched = join(cwd, ".pi", "npm", "node_modules", "example");
  const matchedFile = await writePackage(matched, "example", "1.2.0", "range-ok");
  const settings = layeredSettings({ project: ["npm:example@^1.0.0"] });
  const spy = hostSpy();
  const pm = manager(cwd, agentDir, settings, spy.host);
  const resolved = await pm.resolve();
  assert.equal(extensionPaths(resolved).includes(matchedFile), true);
  assert.deepEqual(resolved.installFailures, []);
  assert.equal(spy.calls.length, 0);

  await writePackage(matched, "example", "2.0.0", "range-ok");
  const mismatched = await pm.resolve();
  assert.equal(extensionPaths(mismatched).includes(matchedFile), false);
  assert.equal(mismatched.installFailures.some(item => item.source === "npm:example@^1.0.0"), true);
  assert.equal(spy.calls.length, 0);
});

test("landed git checkout loads and a symlink cannot leave the install root", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const checkout = join(agentDir, "git", "github.com", "user", "repo");
  const loaded = await writePackage(checkout, "repo", "1.0.0", "git-ok");
  const settings = layeredSettings({ global: ["https://github.com/user/repo"] });
  const spy = hostSpy();
  const pm = manager(cwd, agentDir, settings, spy.host);
  const resolved = await pm.resolve();
  assert.equal(extensionPaths(resolved).includes(loaded), true);
  assert.equal(spy.calls.length, 0);

  const outside = join(root, "outside-git");
  await writePackage(outside, "repo", "1.0.0", "escaped");
  await writeSkill(outside, "leaked-skill");
  await rm(checkout, { recursive: true, force: true });
  await mkdir(join(agentDir, "git", "github.com", "user"), { recursive: true });
  await symlink(outside, checkout, DIRECTORY_LINK);
  const escaped = await pm.resolve();
  assert.equal(extensionPaths(escaped).some(path => path.includes("escaped") || path.startsWith(outside)), false);
  assert.equal(escaped.skills.some(item => item.path.startsWith(outside)), false);
  assert.equal(escaped.installFailures.some(item => item.source === "https://github.com/user/repo"), true);
  assert.equal(spy.calls.length, 0);
});

test("untrusted projects do not read project npm or git caches", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  const projectNpm = join(cwd, ".pi", "npm", "node_modules", "secret-npm");
  const projectGit = join(cwd, ".pi", "git", "github.com", "user", "secret");
  await writePackage(projectNpm, "secret-npm", "1.0.0", "project-npm");
  await writePackage(projectGit, "secret", "1.0.0", "project-git");
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await writeFile(join(cwd, ".pi", "settings.json"), JSON.stringify({
    packages: ["npm:secret-npm", "https://github.com/user/secret"],
  }));
  const userNpm = join(agentDir, "npm", "node_modules", "user-npm");
  const userFile = await writePackage(userNpm, "user-npm", "1.0.0", "user-npm");
  await writeFile(join(agentDir, "settings.json"), JSON.stringify({ packages: ["npm:user-npm"] }));
  const loader = new DefaultResourceLoader({
    cwd, agentDir, homeDir, noThemes: true, noContextFiles: true, noPromptTemplates: true,
    settingsManager: SettingsManager.create(cwd, agentDir, {
      projectTrusted: false, projectDirName: ".pi",
    }),
  });
  t.after(() => loader.dispose());
  await loader.reload();
  const commands = loader.getExtensions().extensions.map(item => item.path);
  assert.equal(commands.includes(userFile), true);
  assert.equal(commands.some(path => path.includes("project-npm") || path.includes("project-git")), false);
});

test("missing remote without a host stays in installFailures", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = layeredSettings({ project: ["npm:missing-package"] });
  const pm = manager(cwd, agentDir, settings);
  const resolved = await pm.resolve();
  assert.equal(resolved.installFailures.some(item => item.source === "npm:missing-package"), true);
  assert.equal(resolved.extensions.some(item => item.metadata?.origin === "package"), false);
});

test("explicit host installs only after cache miss and onMissing install", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const installed = join(root, "hosted-pkg");
  const hostedFile = await writePackage(installed, "hosted-pkg", "1.0.0", "hosted");
  const settings = layeredSettings({ project: ["npm:hosted-pkg"] });
  const spy = hostSpy(async () => installed);
  const pm = manager(cwd, agentDir, settings, spy.host);
  const resolved = await pm.resolve(async () => "install");
  assert.equal(spy.calls.length, 1);
  assert.equal(spy.calls[0].source, "npm:hosted-pkg");
  assert.equal(extensionPaths(resolved).includes(hostedFile), true);
});

test("onMissing skip does not install and error reports the missing source", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = layeredSettings({ project: ["npm:missing-package"] });
  const spy = hostSpy();
  const pm = manager(cwd, agentDir, settings, spy.host);
  const skipped = await pm.resolve(async () => "skip");
  assert.deepEqual(skipped.installFailures, []);
  assert.equal(spy.calls.length, 0);
  await assert.rejects(() => pm.resolve(async () => "error"), /Missing source: npm:missing-package/);
  assert.equal(spy.calls.length, 0);
});
