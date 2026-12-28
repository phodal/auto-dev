import assert from "node:assert/strict";
import childProcess from "node:child_process";
import * as fs from "node:fs";
import { mkdir, mkdtemp, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { createRequire, syncBuiltinESMExports } from "node:module";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultPackageManager } from "../coding-agent/js/package-manager.mjs";
import { readLooseGitObject } from "../coding-agent/js/loose-git-object.mjs";
import { DefaultResourceLoader } from "../coding-agent/js/trusted-resources.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof kotlin.JsDefaultPackageManager !== "function") {
  throw new Error("Compiled Kotlin JsDefaultPackageManager is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK = process.platform === "win32" ? "junction" : "dir";
const V1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const V2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

async function fixture(t, prefix = "sdk-package-cache-validation-") {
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

async function writeRawManifest(dir, contents, marker) {
  await mkdir(join(dir, "extensions"), { recursive: true });
  await writeFile(join(dir, "package.json"), contents);
  await writeFile(join(dir, "extensions", `${marker}.ts`), "export default function() {}\n");
  return join(dir, "extensions", `${marker}.ts`);
}

async function writeGitMeta(dir, { head, tags = {}, branches = {}, packedRefs } = {}) {
  await mkdir(join(dir, ".git", "refs", "tags"), { recursive: true });
  await mkdir(join(dir, ".git", "refs", "heads"), { recursive: true });
  await writeFile(join(dir, ".git", "HEAD"), `${head}\n`);
  for (const [name, sha] of Object.entries(tags)) {
    await writeFile(join(dir, ".git", "refs", "tags", name), `${sha}\n`);
  }
  for (const [name, sha] of Object.entries(branches)) {
    await writeFile(join(dir, ".git", "refs", "heads", name), `${sha}\n`);
  }
  if (packedRefs) await writeFile(join(dir, ".git", "packed-refs"), packedRefs);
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

function watchExternalCommands() {
  const calls = [];
  const names = ["spawn", "spawnSync", "exec", "execSync", "execFile", "execFileSync", "fork"];
  const originals = Object.fromEntries(names.map(name => [name, childProcess[name]]));
  for (const name of names) {
    childProcess[name] = (...args) => {
      calls.push({ name, command: args[0] });
      return originals[name](...args);
    };
  }
  syncBuiltinESMExports();
  return {
    calls,
    restore() {
      for (const name of names) childProcess[name] = originals[name];
      syncBuiltinESMExports();
    },
  };
}

test("pinned git @v2 does not reuse a cache still on v1 or without git metadata", async t => {
  const { cwd, agentDir } = await fixture(t);
  const stale = join(agentDir, "git", "github.com", "user", "repo");
  const staleFile = await writePackage(stale, "repo", "1.0.0", "still-v1");
  await writeGitMeta(stale, { head: "ref: refs/tags/v1", tags: { v1: V1, v2: V2 } });

  const unknown = join(agentDir, "git", "github.com", "user", "unknown");
  const unknownFile = await writePackage(unknown, "unknown", "1.0.0", "unknown-git");

  const spy = hostSpy();
  const stalePm = manager(cwd, agentDir, layeredSettings({
    global: ["git:github.com/user/repo@v2"],
  }), spy.host);
  const staleResolved = await stalePm.resolve();
  assert.equal(extensionPaths(staleResolved).includes(staleFile), false);
  assert.equal(staleResolved.installFailures.some(item => item.source === "git:github.com/user/repo@v2"), true);

  const unknownPm = manager(cwd, agentDir, layeredSettings({
    global: ["git:github.com/user/unknown@v2"],
  }), spy.host);
  const unknownResolved = await unknownPm.resolve();
  assert.equal(extensionPaths(unknownResolved).includes(unknownFile), false);
  assert.equal(unknownResolved.installFailures.some(item => item.source === "git:github.com/user/unknown@v2"), true);
  assert.equal(spy.calls.length, 0);
});

test("pinned git cache matches detached HEAD, symbolic tag and packed refs without spawning git", async t => {
  const { cwd, agentDir } = await fixture(t);
  const detached = join(agentDir, "git", "github.com", "user", "detached");
  const detachedFile = await writePackage(detached, "detached", "2.0.0", "detached-v2");
  await writeGitMeta(detached, { head: V2, tags: { v2: V2 } });

  const symbolic = join(agentDir, "git", "github.com", "user", "symbolic");
  const symbolicFile = await writePackage(symbolic, "symbolic", "2.0.0", "symbolic-v2");
  await writeGitMeta(symbolic, { head: "ref: refs/tags/v2", tags: { v2: V2 } });

  const packed = join(agentDir, "git", "github.com", "user", "packed");
  const packedFile = await writePackage(packed, "packed", "2.0.0", "packed-v2");
  await writeGitMeta(packed, {
    head: V2,
    packedRefs: `# pack-refs with: peeled fully-peeled sorted\n${V2} refs/tags/v2\n`,
  });

  const hashed = join(agentDir, "git", "github.com", "user", "hashed");
  const hashedFile = await writePackage(hashed, "hashed", "2.0.0", "hashed-v2");
  await writeGitMeta(hashed, { head: V2, tags: { v2: V2 } });

  const unpinned = join(agentDir, "git", "github.com", "user", "plain");
  const unpinnedFile = await writePackage(unpinned, "plain", "1.0.0", "unpinned-git");

  const watch = watchExternalCommands();
  t.after(() => watch.restore());
  const settings = layeredSettings({
    global: [
      "git:github.com/user/detached@v2",
      "git:github.com/user/symbolic@v2",
      "git:github.com/user/packed@v2",
      `git:github.com/user/hashed@${V2.slice(0, 12)}`,
      "git:github.com/user/plain",
    ],
  });
  const resolved = await manager(cwd, agentDir, settings).resolve();
  const paths = extensionPaths(resolved);
  assert.equal(paths.includes(detachedFile), true);
  assert.equal(paths.includes(symbolicFile), true);
  assert.equal(paths.includes(packedFile), true);
  assert.equal(paths.includes(hashedFile), true);
  assert.equal(paths.includes(unpinnedFile), true);
  assert.deepEqual(resolved.installFailures, []);
  assert.equal(watch.calls.some(call => String(call.command).includes("git")), false);
});

test("pinned git cache ignores out-of-bounds .git pointers and symlink escapes", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const outside = join(root, "outside-gitdir");
  await mkdir(join(outside, "refs", "tags"), { recursive: true });
  await writeFile(join(outside, "HEAD"), "ref: refs/tags/v2\n");
  await writeFile(join(outside, "refs", "tags", "v2"), `${V2}\n`);

  const pointed = join(agentDir, "git", "github.com", "user", "pointed");
  const pointedFile = await writePackage(pointed, "pointed", "2.0.0", "pointed-v2");
  await writeFile(join(pointed, ".git"), `gitdir: ${outside}\n`);

  const linked = join(agentDir, "git", "github.com", "user", "linked");
  const linkedFile = await writePackage(linked, "linked", "2.0.0", "linked-v2");
  await symlink(outside, join(linked, ".git"), DIRECTORY_LINK);

  const resolved = await manager(cwd, agentDir, layeredSettings({
    global: ["git:github.com/user/pointed@v2", "git:github.com/user/linked@v2"],
  })).resolve();
  assert.equal(extensionPaths(resolved).includes(pointedFile), false);
  assert.equal(extensionPaths(resolved).includes(linkedFile), false);
  assert.equal(resolved.installFailures.some(item => item.source === "git:github.com/user/pointed@v2"), true);
  assert.equal(resolved.installFailures.some(item => item.source === "git:github.com/user/linked@v2"), true);
});

test("a host-selected Git directory still needs to match the requested ref", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const custom = join(root, "external-checkout");
  const file = await writePackage(custom, "repo", "2.0.0", "external");
  const source = "git:github.com/user/repo@v2";
  const spy = hostSpy(async () => custom);
  const pm = manager(cwd, agentDir, layeredSettings({ global: [source] }), spy.host);
  await assert.rejects(pm.install(source), /does not match/);
  await writeGitMeta(custom, { head: V1, tags: { v2: V2 } });
  const stale = await pm.resolve(async () => "install");
  assert.deepEqual(extensionPaths(stale), []);
  assert.match(stale.installFailures[0]?.message, /does not match/);
  await writeGitMeta(custom, { head: V2, tags: { v2: V2 } });
  await pm.install(source);
  assert.deepEqual(extensionPaths(await pm.resolve()), [file]);
  await writeGitMeta(custom, { head: V1, tags: { v2: V2 } });
  assert.deepEqual(extensionPaths(await pm.resolve()), []);
});

test("npm cache accepts the same UTF-8 BOM as the resource loader", async t => {
  const { cwd, agentDir } = await fixture(t);
  const dir = join(agentDir, "npm", "node_modules", "example");
  const file = await writeRawManifest(dir, '\uFEFF{"name":"example","version":"1.3.0"}', "bom");
  const pm = manager(cwd, agentDir, layeredSettings({ global: ["npm:example@^1"] }));
  const resolved = await pm.resolve();
  assert.deepEqual(extensionPaths(resolved), [file]);
  assert.deepEqual(resolved.installFailures, []);
});

test("npm package.json that is null or not an object does not throw", async t => {
  const { cwd, agentDir } = await fixture(t);
  const cases = [
    ["null-pkg", "null"],
    ["array-pkg", "[]"],
    ["string-pkg", "\"example\""],
    ["number-pkg", "1"],
  ];
  const sources = [];
  for (const [name, contents] of cases) {
    const dir = join(cwd, ".pi", "npm", "node_modules", name);
    await writeRawManifest(dir, contents, name);
    sources.push(`npm:${name}`);
  }
  const resolved = await manager(cwd, agentDir, layeredSettings({ project: sources })).resolve();
  assert.equal(resolved.extensions.some(item => item.metadata?.origin === "package"), false);
  for (const source of sources) {
    assert.equal(resolved.installFailures.some(item => item.source === source), true);
  }
});

test("npm range and pinned metadata agree with the semver used by Pi", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pm = manager(cwd, agentDir, layeredSettings({}));
  const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
  const semver = require("semver");
  for (const version of [
    "1.2.3", "^1.2.3", "^1.2.3-beta", "<=1.x", "v1.2.3", "1.2.3+build", "latest",
    "01.2.3", "1.2", "=1.2.3", "~2", "1.2.3 - 2.3.4", "1.0.0-9007199254740992",
  ]) {
    const parsed = pm.parseSource(`npm:@scope/pkg@${version}`);
    assert.equal(parsed.version, version);
    assert.equal(parsed.range, semver.validRange(version) ?? undefined, version);
    assert.equal(parsed.pinned, semver.valid(version) !== null, version);
  }
});

test("prerelease ranges and unrecognized ranges cannot accept an unrelated 99.0.0", async t => {
  const { cwd, agentDir } = await fixture(t);
  const installed = join(cwd, ".pi", "npm", "node_modules", "example");
  const tooNew = await writePackage(installed, "example", "99.0.0", "too-new");

  const betaPm = manager(cwd, agentDir, layeredSettings({ project: ["npm:example@^1.2.3-beta"] }));
  const betaMiss = await betaPm.resolve();
  assert.equal(extensionPaths(betaMiss).includes(tooNew), false);
  assert.equal(betaMiss.installFailures.some(item => item.source === "npm:example@^1.2.3-beta"), true);

  const unknownPm = manager(cwd, agentDir, layeredSettings({ project: ["npm:example@^not-a-version"] }));
  const unknownMiss = await unknownPm.resolve();
  assert.equal(extensionPaths(unknownMiss).includes(tooNew), false);
  assert.equal(unknownMiss.installFailures.some(item => item.source === "npm:example@^not-a-version"), true);

  const prerelease = await writePackage(installed, "example", "1.2.3-beta.1", "prerelease-ok");
  const betaHit = await betaPm.resolve();
  assert.equal(extensionPaths(betaHit).includes(prerelease), true);
  assert.deepEqual(betaHit.installFailures, []);

  const tagged = join(cwd, ".pi", "npm", "node_modules", "tagged");
  const taggedFile = await writePackage(tagged, "tagged", "3.1.4", "dist-tag");
  const taggedResolved = await manager(cwd, agentDir, layeredSettings({
    project: ["npm:tagged@latest"],
  })).resolve();
  assert.equal(extensionPaths(taggedResolved).includes(taggedFile), true);
});

for (const storage of ["loose", "packed"]) {
  test(`a real Git cache with ${storage} tags changes pins only after an explicit checkout`, async t => {
    await verifyTagSwitch(t, storage);
  });
}

async function verifyTagSwitch(t, storage) {
  const { root, cwd, agentDir } = await fixture(t);
  const checkout = join(agentDir, "git", "github.com", "user", "repo");
  const git = (...args) => childProcess.execFileSync("git", [
    "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", ...args,
  ], {
    cwd: checkout, stdio: "pipe",
    env: { PATH: process.env.PATH, HOME: root, GIT_CONFIG_NOSYSTEM: "1",
      ...(process.platform === "win32" ? { SystemRoot: process.env.SystemRoot } : {}) },
  });
  const v1 = await writePackage(checkout, "repo", "1.0.0", "v1");
  git("init", "-q");
  git("add", ".");
  git("commit", "-qm", "first");
  git("tag", "v1");
  await rm(v1);
  const v2 = await writePackage(checkout, "repo", "2.0.0", "v2");
  git("add", "-A");
  git("commit", "-qm", "second");
  git("tag", "-a", "inner", "-m", "release \u00e9");
  git("tag", "-a", "v2", "-m", "outer", "inner");
  if (storage === "packed") git("pack-refs", "--all");
  git("checkout", "-q", "--detach", "v1");

  const source = "git:github.com/user/repo@v2";
  const spy = hostSpy(async request => {
    assert.equal(request.source, source);
    git("checkout", "-q", "--detach", "v2");
    return checkout;
  });
  const pm = manager(cwd, agentDir, layeredSettings({ global: [source] }), spy.host);
  assert.deepEqual(extensionPaths(await pm.resolve()), []);
  assert.equal(spy.calls.length, 0);
  const resolved = await pm.resolve(async () => "install");
  assert.equal(spy.calls.length, 1);
  assert.deepEqual(extensionPaths(resolved), [v2]);
  assert.deepEqual(resolved.installFailures, []);
  const watch = watchExternalCommands();
  try {
    assert.deepEqual(extensionPaths(await pm.resolve()), [v2]);
    assert.equal(watch.calls.length, 0);
  } finally {
    watch.restore();
  }
  if (storage === "loose") {
    const custom = { fs: { ...fs } };
    const settings = layeredSettings({ global: [source] });
    assert.deepEqual(extensionPaths(await manager(cwd, agentDir, settings, custom).resolve()), []);
    custom.readLooseGitObject = readLooseGitObject;
    assert.deepEqual(extensionPaths(await manager(cwd, agentDir, settings, custom).resolve()), [v2]);
    const longMessage = join(root, "message.txt");
    await writeFile(longMessage, "x".repeat(66_000));
    git("tag", "-a", "oversize", "-F", longMessage);
    const huge = layeredSettings({ global: ["git:github.com/user/repo@oversize"] });
    assert.deepEqual(extensionPaths(await manager(cwd, agentDir, huge).resolve()), []);
    await writeFile(join(agentDir, "settings.json"), JSON.stringify({ packages: [source] }));
    const loader = new DefaultResourceLoader({
      cwd, agentDir, homeDir: root, noThemes: true, noContextFiles: true, noPromptTemplates: true,
      settingsManager: SettingsManager.create(cwd, agentDir, { projectTrusted: false, projectDirName: ".pi" }),
    });
    t.after(() => loader.dispose());
    await loader.reload();
    assert.ok(loader.getExtensions().extensions.some(item => item.path === v2));
    await pm.install(source);
  }
  git("checkout", "-q", "--detach", "v1");
  assert.deepEqual(extensionPaths(await pm.resolve()), []);
  assert.equal(spy.calls.length, storage === "loose" ? 2 : 1);
  if (storage === "loose") {
    // A different valid tag object under the pinned id must not authenticate a stale checkout.
    git("tag", "-a", "forged", "-m", "wrong commit");
    const objectFile = id => join(checkout, ".git", "objects", id.slice(0, 2), id.slice(2));
    const path = objectFile(git("rev-parse", "v2").toString().trim());
    const outside = join(root, "outside-tag");
    await writeFile(outside, await readFile(path));
    await rm(path);
    await writeFile(path, await readFile(objectFile(git("rev-parse", "forged").toString().trim())));
    assert.deepEqual(extensionPaths(await pm.resolve()), []);
    git("checkout", "-q", "--detach", "inner");
    await rm(path);
    await symlink(outside, path);
    assert.deepEqual(extensionPaths(await pm.resolve()), []);
  }
}

test("a dangling symbolic HEAD or malformed object id never authenticates a pin", async t => {
  const { cwd, agentDir } = await fixture(t);
  const checkout = join(agentDir, "git", "github.com", "user", "repo");
  await writePackage(checkout, "repo", "1.0.0", "stale");
  const source = "git:github.com/user/repo@v2";
  const pm = manager(cwd, agentDir, layeredSettings({ global: [source] }));
  await writeGitMeta(checkout, { head: "ref: refs/heads/v2" });
  assert.deepEqual(extensionPaths(await pm.resolve()), []);
  await writeGitMeta(checkout, { head: V2 + "b", tags: { v2: V2 } });
  assert.deepEqual(extensionPaths(await pm.resolve()), []);
});
