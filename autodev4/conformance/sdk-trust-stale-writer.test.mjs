import assert from "node:assert/strict";
import {
  existsSync, lstatSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync,
  rmSync, utimesSync, writeFileSync,
} from "node:fs";
import * as fs from "node:fs";
import { createRequire } from "node:module";
import path, { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ProjectTrustStore } from "../coding-agent/js/project-trust.mjs";

if (typeof kotlin.JsProjectTrustStore !== "function") {
  throw new Error("Compiled Kotlin JsProjectTrustStore is required");
}

const require = createRequire(new URL("../../build/pi-reference/node_modules/proper-lockfile/package.json", import.meta.url));
const lockfile = require("proper-lockfile");
const workspace = fileURLToPath(new URL("../../build/sdk-trust-stale-writer", import.meta.url));
const ownedStaging = /^\.autodev-trust-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.part$/i;

function tempDir(t) {
  mkdirSync(workspace, { recursive: true });
  const dir = mkdtempSync(join(realpathSync(workspace), "case-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function setup(t) {
  const temp = tempDir(t);
  const agentDir = join(temp, "agent");
  const cwd = join(temp, "project");
  mkdirSync(agentDir);
  mkdirSync(cwd);
  return {
    temp,
    agentDir,
    cwd,
    trustPath: join(agentDir, "trust.json"),
    lockPath: join(agentDir, "trust.json.lock"),
  };
}

function localLock() {
  const held = new Set();
  return {
    held,
    lockSync(file) {
      if (held.has(file)) {
        const error = new Error("locked");
        error.code = "ELOCKED";
        throw error;
      }
      held.add(file);
      return () => { held.delete(file); };
    },
  };
}

function storeOf(agentDir, extras = {}) {
  return new ProjectTrustStore(agentDir, { lockfile, ...extras });
}

function lockEntries(lockPath) {
  return existsSync(lockPath) && lstatSync(lockPath).isDirectory() ? readdirSync(lockPath).sort() : [];
}

function siblingParts(agentDir) {
  return readdirSync(agentDir).filter(name => name.endsWith(".part"));
}

function ageLock(lockPath) {
  const past = new Date(Date.now() - 15_000);
  utimesSync(lockPath, past, past);
}

function takeoverOccupiedLock(agentDir, lockPath, trustPath, cwd, decision) {
  ageLock(lockPath);
  const entries = lockEntries(lockPath);
  assert.equal(entries.length > 0, true, "paused writer must occupy the lock directory");
  assert.equal(entries.every(name => ownedStaging.test(name)), true, entries.join(","));
  for (const name of entries) fs.unlinkSync(join(lockPath, name));
  fs.rmdirSync(lockPath);
  mkdirSync(lockPath);
  const identity = lstatSync(lockPath);
  writeFileSync(trustPath, `${JSON.stringify({ [cwd]: decision }, null, 2)}\n`);
  return identity;
}

test("proper-lockfile stores decisions and leaves no lock directory", t => {
  const { agentDir, cwd, lockPath } = setup(t);
  const store = storeOf(agentDir);
  store.set(cwd, true);
  assert.equal(store.get(cwd), true);
  assert.equal(existsSync(lockPath), false);
  store.set(cwd, false);
  assert.equal(store.get(cwd), false);
});

for (const residue of [null, ".autodev-trust-claim", ".autodev-trust-00000000-0000-4000-8000-000000000000.part"]) {
  test("a strict lstatSync host supports " + (residue ?? "fresh acquisition"), t => {
    const { agentDir, cwd, lockPath } = setup(t);
    if (residue) {
      mkdirSync(lockPath);
      writeFileSync(join(lockPath, residue), "");
      ageLock(lockPath);
    }
    const seen = new Set();
    const strict = {
      ...fs,
      lstatSync(target, options) {
        assert.equal(options.throwIfNoEntry, false);
        seen.add(target);
        return fs.lstatSync(target, options);
      },
    };
    const store = storeOf(agentDir, { host: { fs: strict, path, platform: process.platform } });
    store.set(cwd, false);
    assert.equal(store.get(cwd), false);
    assert.ok(seen.has(lockPath));
    if (residue) assert.ok(seen.has(join(lockPath, residue)));
    assert.equal(existsSync(lockPath), false);
  });
}

for (const check of ["directory", "residue"]) {
  test("a strict host retries when the " + check + " vanishes during lock inspection", t => {
    const { agentDir, cwd, lockPath } = setup(t);
    const marker = join(lockPath, ".autodev-trust-claim");
    mkdirSync(lockPath);
    if (check === "residue") writeFileSync(marker, "");
    ageLock(lockPath);
    let removed = false;
    const strict = {
      ...fs,
      lstatSync(target, options) {
        assert.equal(options.throwIfNoEntry, false);
        if (!removed && target === (check === "directory" ? lockPath : marker)) {
          if (check === "residue") fs.unlinkSync(marker);
          fs.rmdirSync(lockPath);
          removed = true;
        }
        return fs.lstatSync(target, options);
      },
    };
    const store = storeOf(agentDir, { host: { fs: strict, path, platform: process.platform } });
    store.set(cwd, true);
    assert.ok(removed);
    assert.equal(store.get(cwd), true);
    assert.equal(existsSync(lockPath), false);
  });
}

test("a writer occupies the real lock directory before reading the previous store", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  writeFileSync(trustPath, `${JSON.stringify({ [cwd]: false }, null, 2)}\n`);
  let occupiedBeforeRead = false;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        openSync(target, flags, mode) {
          if (String(target) === trustPath) {
            const entries = lockEntries(lockPath);
            occupiedBeforeRead = entries.length === 1 && ownedStaging.test(entries[0]);
            assert.deepEqual(siblingParts(agentDir), []);
          }
          return fs.openSync(target, flags, mode);
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.equal(occupiedBeforeRead, true);
  assert.equal(existsSync(lockPath), false);
});

test("a paused writer cannot overwrite a takeover that removed its lock staging file", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  writeFileSync(trustPath, `${JSON.stringify({ [cwd]: false }, null, 2)}\n`);
  let replacement = null;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        renameSync(from, to) {
          replacement = takeoverOccupiedLock(agentDir, lockPath, trustPath, cwd, false);
          return fs.renameSync(from, to);
        },
      },
      path,
      platform: process.platform,
    },
  });
  assert.throws(() => store.set(cwd, true), /ENOENT|no such file|replaced|lock/i);
  assert.equal(JSON.parse(readFileSync(trustPath, "utf8"))[cwd], false);
  assert.equal(existsSync(lockPath), true);
  assert.equal(lstatSync(lockPath).ino, replacement.ino);
  assert.equal(lstatSync(lockPath).dev, replacement.dev);
});

test("release after commit does not delete a replacement lock or report a failed write", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  let replacement = null;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        renameSync(from, to) {
          fs.renameSync(from, to);
          ageLock(lockPath);
          if (existsSync(lockPath)) fs.rmdirSync(lockPath);
          mkdirSync(lockPath);
          replacement = lstatSync(lockPath);
          writeFileSync(trustPath, `${JSON.stringify({ [cwd]: false }, null, 2)}\n`);
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.equal(JSON.parse(readFileSync(trustPath, "utf8"))[cwd], false);
  assert.equal(existsSync(lockPath), true);
  assert.equal(lstatSync(lockPath).ino, replacement.ino);
});

test("stale lock directories with only owned staging files can be reclaimed", t => {
  const { agentDir, cwd, lockPath } = setup(t);
  mkdirSync(lockPath);
  writeFileSync(join(lockPath, ".autodev-trust-00000000-0000-4000-8000-000000000000.part"), "");
  ageLock(lockPath);
  const store = storeOf(agentDir);
  store.set(cwd, true);
  assert.equal(store.get(cwd), true);
  assert.equal(existsSync(lockPath), false);
});

test("unknown files in a stale lock directory are left untouched", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  mkdirSync(lockPath);
  writeFileSync(join(lockPath, "owner"), "foreign");
  ageLock(lockPath);
  const store = storeOf(agentDir);
  assert.throws(() => store.set(cwd, true), /ENOTEMPTY|not empty|ELOCKED|lock/i);
  assert.equal(readFileSync(join(lockPath, "owner"), "utf8"), "foreign");
  assert.equal(existsSync(trustPath), false);
});

test("multiple stage files and symbolic links prevent stale cleanup", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  const store = storeOf(agentDir);
  mkdirSync(lockPath);
  const stage = i => join(lockPath, `.autodev-trust-00000000-0000-4000-8000-00000000000${i}.part`);
  for (const i of [1, 2]) writeFileSync(stage(i), "foreign");
  ageLock(lockPath);
  assert.throws(() => store.set(cwd, true), /lock/i);
  for (const i of [1, 2]) assert.equal(readFileSync(stage(i), "utf8"), "foreign");
  if (process.platform !== "win32") {
    fs.unlinkSync(stage(1));
    fs.renameSync(stage(2), trustPath);
    fs.symlinkSync(trustPath, stage(1));
    ageLock(lockPath);
    assert.throws(() => store.set(cwd, true), /staging/i);
    assert.ok(lstatSync(stage(1)).isSymbolicLink());
    assert.equal(readFileSync(trustPath, "utf8"), "foreign");
  }
});

test("custom memory locks without a real directory still publish beside trust.json", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  const memory = localLock();
  const store = new ProjectTrustStore(agentDir, { lockfile: memory });
  store.set(cwd, true);
  assert.equal(store.get(cwd), true);
  assert.equal(existsSync(lockPath), false);
  assert.equal(existsSync(trustPath), true);
  assert.equal(memory.held.size, 0);
});

test("stale takeover keeps the original lock directory inode", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  writeFileSync(trustPath, `${JSON.stringify({ [cwd]: false })}\n`);
  const staleStage = ".autodev-trust-00000000-0000-4000-8000-000000000000.part";
  mkdirSync(lockPath);
  writeFileSync(join(lockPath, staleStage), "paused");
  ageLock(lockPath);
  const before = lstatSync(lockPath);
  let held = null;
  let reclaimRmdir = false;
  let writing = false;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        rmdirSync(target) {
          if (!writing && String(target) === lockPath && existsSync(lockPath) && lstatSync(lockPath).ino === before.ino) {
            reclaimRmdir = true;
          }
          return fs.rmdirSync(target);
        },
        openSync(target, flags, mode) {
          if (String(target) === trustPath && existsSync(lockPath)) {
            writing = true;
            held = { ino: lstatSync(lockPath).ino, entries: lockEntries(lockPath) };
          }
          return fs.openSync(target, flags, mode);
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.equal(reclaimRmdir, false);
  assert.equal(held?.ino, before.ino);
  assert.equal(held?.entries.length, 1);
  assert.equal(ownedStaging.test(held.entries[0]), true);
  assert.notEqual(held.entries[0], staleStage);
  assert.equal(store.get(cwd), true);
  assert.equal(existsSync(lockPath), false);
});

test("a losing contender's brief claim does not invalidate an adopted stage", t => {
  const { agentDir, cwd, lockPath } = setup(t);
  const claim = join(lockPath, ".autodev-trust-claim");
  mkdirSync(lockPath);
  ageLock(lockPath);
  let contended = false;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        renameSync(from, to) {
          fs.renameSync(from, to);
          if (from === claim) {
            writeFileSync(claim, "", { flag: "wx" });
            contended = true;
          }
        },
        utimesSync(target, atime, mtime) {
          if (target === lockPath && existsSync(claim)) fs.unlinkSync(claim);
          fs.utimesSync(target, atime, mtime);
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.equal(contended, true);
  assert.equal(existsSync(lockPath), false);
  assert.equal(store.get(cwd), true);
});

test("release retries when a losing reservation briefly blocks rmdir", t => {
  const { agentDir, cwd, lockPath } = setup(t);
  mkdirSync(lockPath);
  ageLock(lockPath);
  let attempts = 0;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        rmdirSync(target) {
          if (target !== lockPath || ++attempts !== 1) return fs.rmdirSync(target);
          const marker = join(lockPath, ".autodev-trust-claim");
          writeFileSync(marker, "", { flag: "wx" });
          try {
            fs.rmdirSync(target);
          } finally {
            fs.unlinkSync(marker);
          }
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.equal(attempts, 2);
  assert.equal(existsSync(lockPath), false);
  assert.equal(store.get(cwd), true);
});

test("stale reclaim does not remove a fresh replacement lock", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  mkdirSync(lockPath);
  writeFileSync(join(lockPath, ".autodev-trust-00000000-0000-4000-8000-000000000000.part"), "paused");
  ageLock(lockPath);
  let swapped = false;
  let fresh = null;
  let deletedFresh = false;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        readdirSync(target, options) {
          if (!swapped && String(target) === lockPath && existsSync(lockPath)) {
            swapped = true;
            for (const name of readdirSync(lockPath)) fs.unlinkSync(join(lockPath, name));
            fs.rmdirSync(lockPath);
            mkdirSync(lockPath);
            fresh = lstatSync(lockPath);
          }
          return fs.readdirSync(target, options);
        },
        rmdirSync(target) {
          if (fresh && String(target) === lockPath && existsSync(lockPath) && lstatSync(lockPath).ino === fresh.ino) {
            deletedFresh = true;
          }
          return fs.rmdirSync(target);
        },
      },
      path,
      platform: process.platform,
    },
  });
  assert.throws(() => store.set(cwd, true), /ELOCKED|lock|busy|replaced/i);
  assert.equal(swapped, true);
  assert.equal(deletedFresh, false);
  assert.equal(existsSync(lockPath), true);
  assert.equal(lstatSync(lockPath).ino, fresh.ino);
  assert.equal(lstatSync(lockPath).dev, fresh.dev);
  assert.deepEqual(lockEntries(lockPath), []);
  assert.equal(existsSync(trustPath), false);
});

test("a delayed claim that lands in a replacement leaves it intact and empty", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  mkdirSync(lockPath);
  ageLock(lockPath);
  let replacement = null;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        openSync(target, flags, mode) {
          if (!replacement && target === join(lockPath, ".autodev-trust-claim")) {
            fs.rmdirSync(lockPath);
            mkdirSync(lockPath);
            replacement = lstatSync(lockPath);
          }
          return fs.openSync(target, flags, mode);
        },
      },
      path,
      platform: process.platform,
    },
  });
  assert.throws(() => store.set(cwd, true), { code: "ELOCKED" });
  assert.ok(replacement);
  assert.equal(lstatSync(lockPath).ino, replacement.ino);
  assert.deepEqual(lockEntries(lockPath), []);
  assert.equal(existsSync(trustPath), false);
});

test("a delayed fresh stage only cleans up its own file in a replacement lock", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  let replacement;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        openSync(target, flags, mode) {
          if (!replacement && flags === "wx" && ownedStaging.test(path.basename(target))) {
            fs.rmdirSync(lockPath);
            mkdirSync(lockPath);
            replacement = lstatSync(lockPath);
            writeFileSync(join(lockPath, "owner"), "other");
          }
          return fs.openSync(target, flags, mode);
        },
      },
      path,
      platform: process.platform,
    },
  });
  assert.throws(() => store.set(cwd, true), /lock was replaced/);
  assert.ok(replacement);
  assert.equal(lstatSync(lockPath).ino, replacement.ino);
  assert.deepEqual(lockEntries(lockPath), ["owner"]);
  assert.equal(readFileSync(join(lockPath, "owner"), "utf8"), "other");
  assert.equal(existsSync(trustPath), false);
});

test("a delayed heartbeat cannot touch a replacement directory", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  const store = storeOf(agentDir, {
    lockfile: {
      lockSync(_dir, options) {
        options.fs.mkdirSync(lockPath);
        fs.rmdirSync(lockPath);
        mkdirSync(lockPath);
        const mark = new Date(123_000);
        utimesSync(lockPath, mark, mark);
        options.fs.utimesSync(lockPath, new Date(), new Date());
        throw new Error("heartbeat touched the replacement");
      },
    },
  });
  assert.throws(() => store.set(cwd, true), /lock was replaced/);
  assert.equal(lstatSync(lockPath).mtimeMs, 123_000);
  assert.deepEqual(lockEntries(lockPath), []);
  assert.equal(existsSync(trustPath), false);
});

test("a delayed loser can take over after a committed writer gives up releasing the directory", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  const other = join(agentDir, "other");
  const winner = join(lockPath, ".autodev-trust-10000000-0000-4000-8000-000000000001.part");
  const marker = join(lockPath, ".autodev-trust-claim");
  mkdirSync(lockPath);
  ageLock(lockPath);
  const directory = lstatSync(lockPath);
  let installed = false, committed = false;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        openSync(target, flags, mode) {
          if (target === marker && !installed) {
            writeFileSync(winner, JSON.stringify({ [other]: false }), { flag: "wx" });
            installed = true;
          }
          return fs.openSync(target, flags, mode);
        },
        unlinkSync(target) {
          if (target === marker && installed && !committed) {
            // The winner commits while the losing reservation is still present.
            fs.renameSync(winner, trustPath);
            assert.throws(() => fs.rmdirSync(lockPath), /ENOTEMPTY|EEXIST|not empty/i);
            committed = true;
          }
          return fs.unlinkSync(target);
        },
        renameSync(from, to) {
          if (to === trustPath) assert.equal(lstatSync(lockPath).ino, directory.ino);
          return fs.renameSync(from, to);
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.ok(installed && committed);
  assert.deepEqual(JSON.parse(readFileSync(trustPath, "utf8")), { [other]: false, [cwd]: true });
  assert.equal(existsSync(lockPath), false);
});

test("a replaced reservation is retried before the trust store is read", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  const marker = join(lockPath, ".autodev-trust-claim");
  const retired = join(agentDir, "retired");
  mkdirSync(lockPath);
  ageLock(lockPath);
  writeFileSync(trustPath, JSON.stringify({ [cwd]: false }));
  let swaps = 0, reads = 0;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        renameSync(from, to) {
          if (from === marker && swaps++ === 0) {
            fs.renameSync(marker, retired);
            writeFileSync(marker, "", { flag: "wx" });
          }
          return fs.renameSync(from, to);
        },
        openSync(target, flags, mode) {
          if (target === trustPath) {
            reads++;
            assert.ok(swaps >= 2, "a different reservation must not enter the critical section");
          }
          return fs.openSync(target, flags, mode);
        },
      },
      path,
      platform: process.platform,
    },
  });
  store.set(cwd, true);
  assert.equal(reads, 1);
  assert.equal(swaps, 2);
  assert.equal(JSON.parse(readFileSync(trustPath, "utf8"))[cwd], true);
  assert.equal(existsSync(retired), true);
  assert.equal(existsSync(lockPath), false);
});

test("a stale zero-byte crash reservation can be cleaned and reclaimed", t => {
  const { agentDir, cwd, lockPath } = setup(t);
  mkdirSync(lockPath);
  writeFileSync(join(lockPath, ".autodev-trust-claim"), "");
  ageLock(lockPath);
  const store = storeOf(agentDir);
  store.set(cwd, true);
  assert.equal(store.get(cwd), true);
  assert.equal(existsSync(lockPath), false);
});

test("a changed crash reservation is preserved even without a directory mtime change", t => {
  const { agentDir, cwd, lockPath, trustPath } = setup(t);
  mkdirSync(lockPath);
  const marker = join(lockPath, ".autodev-trust-claim");
  writeFileSync(marker, "");
  ageLock(lockPath);
  let changed = false;
  const store = storeOf(agentDir, {
    host: {
      fs: {
        ...fs,
        lstatSync(target, options) {
          const observed = fs.lstatSync(target, options);
          if (target === marker && !changed) {
            changed = true;
            writeFileSync(marker, "other");
          }
          return observed;
        },
      },
      path,
      platform: process.platform,
    },
  });
  assert.throws(() => store.set(cwd, true), /lock|reservation/i);
  assert.ok(changed);
  assert.equal(readFileSync(marker, "utf8"), "other");
  assert.equal(existsSync(trustPath), false);
});

test("a non-empty crash reservation is left untouched", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  mkdirSync(lockPath);
  writeFileSync(join(lockPath, ".autodev-trust-claim"), "foreign");
  ageLock(lockPath);
  const store = storeOf(agentDir);
  assert.throws(() => store.set(cwd, true), /lock|Unrecognized|reservation/i);
  assert.equal(readFileSync(join(lockPath, ".autodev-trust-claim"), "utf8"), "foreign");
  assert.equal(existsSync(trustPath), false);
});

test("a failed occupied publish keeps the previous store and removes only its staging file", t => {
  const { agentDir, cwd, trustPath, lockPath } = setup(t);
  const store = storeOf(agentDir);
  store.set(cwd, false);
  const broken = storeOf(agentDir, {
    host: {
      fs: { ...fs, renameSync() { throw new Error("failure on rename"); } },
      path,
      platform: process.platform,
    },
  });
  assert.throws(() => broken.set(cwd, true), /failure on rename/);
  assert.equal(store.get(cwd), false);
  assert.equal(readFileSync(trustPath, "utf8").includes("true"), false);
  assert.equal(existsSync(lockPath), false);
  assert.deepEqual(readdirSync(agentDir), ["trust.json"]);
});
