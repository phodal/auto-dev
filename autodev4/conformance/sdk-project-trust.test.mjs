import assert from "node:assert/strict";
import {
  existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync,
} from "node:fs";
import * as fs from "node:fs";
import path, { join } from "node:path";
import { test } from "node:test";
import { tmpdir } from "node:os";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import {
  ProjectTrustStore,
  getProjectTrustOptions,
  getProjectTrustParentPath,
  hasTrustRequiringProjectResources,
} from "../coding-agent/js/project-trust.mjs";

if (
  typeof kotlin.JsProjectTrustStore !== "function" ||
  typeof kotlin.jsHasTrustRequiringProjectResources !== "function"
) {
  throw new Error("Compiled Kotlin JsProjectTrustStore is required");
}

// Ancestor probes must run outside the developer checkout and profile.
const workspace = realpathSync(tmpdir());

function localLock() {
  const held = new Set();
  const calls = [];
  function acquire(file) {
    calls.push(file);
    if (held.has(file)) {
      const error = new Error("locked");
      error.code = "ELOCKED";
      throw error;
    }
    held.add(file);
    return () => { held.delete(file); };
  }
  return { calls, held, lockSync: acquire };
}

function tempDir(t) {
  const dir = mkdtempSync(join(workspace, "autodev-trust-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function setup(t) {
  const temp = tempDir(t);
  const agentDir = join(temp, "agent");
  const cwd = join(temp, "project");
  mkdirSync(agentDir, { recursive: true });
  mkdirSync(cwd, { recursive: true });
  return { temp, agentDir, cwd, lockfile: localLock() };
}

function storeOf(agentDir, lockfile, extras = {}) {
  return new ProjectTrustStore(agentDir, { lockfile, ...extras });
}

test("requires explicit agentDir and injected lockfile.lockSync", t => {
  const { agentDir } = setup(t);
  const lockfile = localLock();
  assert.throws(() => new ProjectTrustStore(), /agentDir|lockfile/i);
  assert.throws(() => new ProjectTrustStore(agentDir), /lockfile/i);
  assert.throws(() => new ProjectTrustStore("", { lockfile }), /agentDir/i);
  assert.equal(existsSync(join(agentDir, "trust.json")), false);
  assert.deepEqual(lockfile.calls, []);
});

test("stores decisions and inherits from parent directories", t => {
  const { temp, agentDir, lockfile } = setup(t);
  const store = storeOf(agentDir, lockfile);
  const parentDir = join(temp, "trusted-parent");
  const childDir = join(parentDir, "project");
  mkdirSync(childDir, { recursive: true });

  assert.equal(store.get(childDir), null);
  assert.equal(existsSync(join(agentDir, "trust.json")), false);
  store.set(parentDir, true);
  assert.equal(store.get(childDir), true);
  store.set(childDir, false);
  assert.equal(store.get(childDir), false);
  store.set(childDir, null);
  assert.equal(store.get(childDir), true);
  assert.equal(existsSync(join(agentDir, "trust.json")), true);
});

test("detects trust-requiring project resources from injected homeDir", t => {
  const { temp, cwd } = setup(t);
  mkdirSync(join(temp, ".pi", "agent"), { recursive: true });
  mkdirSync(join(temp, ".agents", "skills"), { recursive: true });
  const probe = dir => hasTrustRequiringProjectResources(dir, { homeDir: temp });

  assert.equal(probe(temp), false);
  assert.equal(probe(cwd), false);

  writeFileSync(join(temp, ".pi", "settings.json"), "{}");
  assert.equal(probe(temp), true);
  rmSync(join(temp, ".pi", "settings.json"), { force: true });

  mkdirSync(join(cwd, ".pi"), { recursive: true });
  writeFileSync(join(cwd, ".pi", "settings.json"), "{}");
  assert.equal(probe(cwd), true);

  rmSync(join(cwd, ".pi"), { recursive: true, force: true });
  mkdirSync(join(cwd, ".agents", "skills"), { recursive: true });
  assert.equal(probe(cwd), true);
});

test("ignores the user .agents/skills dir when HOME differs only by case on Windows", t => {
  const { temp } = setup(t);
  const mixedCaseHome = join(temp, "Home");
  const projectDir = join(mixedCaseHome, "project");
  mkdirSync(join(mixedCaseHome, ".agents", "skills"), { recursive: true });
  mkdirSync(projectDir, { recursive: true });
  assert.equal(
    hasTrustRequiringProjectResources(projectDir, {
      homeDir: mixedCaseHome.toLowerCase(),
      platform: "win32",
    }),
    false,
  );
});

test("matches saved decisions regardless of casing on Windows", t => {
  const { temp, agentDir, lockfile } = setup(t);
  const projectDir = join(temp, "Project-Mixed");
  mkdirSync(projectDir, { recursive: true });
  const store = storeOf(agentDir, lockfile, { platform: "win32" });
  store.set(projectDir, true);
  assert.equal(store.get(projectDir.toLowerCase()), true);
  store.set(projectDir.toLowerCase(), false);
  const saved = JSON.parse(readFileSync(join(agentDir, "trust.json"), "utf8"));
  assert.deepEqual(Object.values(saved), [false]);
  assert.equal(store.get(projectDir), false);
});

test("does not read a real home directory or create trust.json on missing reads", t => {
  const { temp, agentDir, cwd, lockfile } = setup(t);
  mkdirSync(join(temp, ".agents", "skills"), { recursive: true });
  const store = storeOf(agentDir, lockfile);
  assert.equal(store.get(cwd), null);
  assert.equal(store.getEntry(cwd), null);
  assert.equal(existsSync(join(agentDir, "trust.json")), false);
  assert.throws(() => hasTrustRequiringProjectResources(cwd, {}), /homeDir/i);
  assert.equal(
    hasTrustRequiringProjectResources(cwd, { homeDir: join(temp, "other-home") }),
    true,
  );
});

test("throws on a corrupt trust store and does not grant trust", t => {
  const { agentDir, cwd, lockfile } = setup(t);
  const trustPath = join(agentDir, "trust.json");
  writeFileSync(trustPath, "{");
  const store = storeOf(agentDir, lockfile);
  assert.throws(() => store.get(cwd), /trust store|JSON|Failed|Invalid/i);
  assert.equal(readFileSync(trustPath, "utf8"), "{");
});

test("refuses a held lock instead of reading or writing without it", t => {
  const { agentDir, cwd, lockfile } = setup(t);
  const store = storeOf(agentDir, lockfile);
  store.set(cwd, true);
  const release = lockfile.lockSync(path.resolve(agentDir));
  assert.throws(() => store.get(cwd), error => error.code === "ELOCKED");
  assert.throws(() => store.set(cwd, false), error => error.code === "ELOCKED");
  release();
  assert.equal(store.get(cwd), true);
});

test("exports parent trust options and keeps session-only choices unsaved", t => {
  const { temp } = setup(t);
  const cwd = join(temp, "work", "app");
  mkdirSync(cwd, { recursive: true });
  const realCwd = realpathSync(cwd);
  const realParent = realpathSync(join(temp, "work"));
  const options = getProjectTrustOptions(cwd);
  assert.deepEqual(options.map(option => option.label), [
    "Trust",
    `Trust parent folder (${realParent})`,
    "Do not trust",
  ]);
  assert.deepEqual(options[1].updates, [
    { path: realParent, decision: true },
    { path: realCwd, decision: null },
  ]);
  assert.equal(getProjectTrustParentPath("/"), undefined);
  assert.deepEqual(
    getProjectTrustOptions("/", { includeSessionOnly: true }).map(option => option.label),
    ["Trust", "Trust (this session only)", "Do not trust", "Do not trust (this session only)"],
  );
});

test("writes sorted trust.json only after set and uses the injected lock target", t => {
  const { agentDir, cwd, lockfile } = setup(t);
  const store = storeOf(agentDir, lockfile);
  store.set(join(cwd, "b"), false);
  store.set(cwd, true);
  const text = readFileSync(join(agentDir, "trust.json"), "utf8");
  assert.equal(text.endsWith("\n"), true);
  const saved = JSON.parse(text);
  assert.deepEqual(Object.keys(saved), Object.keys(saved).slice().sort());
  assert.equal(lockfile.calls.every(file => file === path.resolve(agentDir)), true);
});

test("rejects non-boolean decisions before writing and preserves the previous file", t => {
  const { agentDir, cwd, lockfile } = setup(t);
  const store = storeOf(agentDir, lockfile);
  store.set(cwd, false);
  for (const invalid of [1, "true", 0, {}, undefined]) {
    assert.throws(() => store.set(cwd, invalid), /decision/i);
    assert.equal(store.get(cwd), false);
  }
  if (process.platform !== "win32") {
    assert.equal(fs.statSync(join(agentDir, "trust.json")).mode & 0o077, 0);
  }
});

test("never reads through a trust.json link or changes its target", t => {
  const { temp, agentDir, cwd, lockfile } = setup(t);
  const target = join(temp, "elsewhere.json");
  const raw = JSON.stringify({ [cwd]: true });
  writeFileSync(target, raw);
  fs.symlinkSync(target, join(agentDir, "trust.json"));
  const store = storeOf(agentDir, lockfile);
  assert.throws(() => store.get(cwd), /regular file/);
  assert.throws(() => store.set(cwd, false), /regular file/);
  assert.equal(readFileSync(target, "utf8"), raw);
  assert.equal(lockfile.held.size, 0);
});

test("a failed publish preserves the previous store and removes only its own temporary file", t => {
  const { agentDir, cwd, lockfile } = setup(t);
  const store = storeOf(agentDir, lockfile);
  store.set(cwd, false);
  const broken = storeOf(agentDir, lockfile, {
    host: { fs: { ...fs, renameSync() { throw new Error("failure on rename"); } }, path, platform: process.platform },
  });
  assert.throws(() => broken.set(cwd, true), /failure on rename/);
  assert.equal(store.get(cwd), false);
  assert.deepEqual(fs.readdirSync(agentDir), ["trust.json"]);
  assert.equal(lockfile.held.size, 0);
});

test("direct Kotlin store also requires host lockfile.lockSync", t => {
  const { agentDir } = setup(t);
  assert.throws(
    () => new kotlin.JsProjectTrustStore(agentDir, { fs, path, platform: process.platform }),
    /lockfile/i,
  );
});
