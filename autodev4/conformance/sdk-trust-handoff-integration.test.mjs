import assert from "node:assert/strict";
import { spawn } from "node:child_process";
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

if (typeof kotlin.JsProjectTrustStore !== "function") throw new Error("Compiled Kotlin JsProjectTrustStore is required");

const require = createRequire(new URL("../../build/pi-reference/node_modules/proper-lockfile/package.json", import.meta.url));
const lockfile = require("proper-lockfile");
const self = fileURLToPath(import.meta.url);
const workspace = fileURLToPath(new URL("../../build/sdk-trust-handoff-integration", import.meta.url));
const CLAIM = ".autodev-trust-claim";
const ownedStage = /^\.autodev-trust-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.part$/i;

function waitFor(file) {
  const deadline = Date.now() + 5000;
  const slot = new Int32Array(new SharedArrayBuffer(4));
  while (!existsSync(file)) {
    if (Date.now() > deadline) throw new Error("timed out waiting for " + path.basename(file));
    Atomics.wait(slot, 0, 0, 10);
  }
}

function worker(role, root) {
  const agentDir = join(root, "agent");
  const lockPath = join(agentDir, "trust.json.lock");
  const trustPath = join(agentDir, "trust.json");
  const claim = join(lockPath, CLAIM);
  let heldClaim = false, rmdirs = 0;
  const hostFs = {
    ...fs,
    openSync(target, flags, mode) {
      if (role === "B" && !heldClaim && String(target) === claim) {
        heldClaim = true;
        writeFileSync(join(root, "b-delayed"), "");
        waitFor(join(root, "occupy"));
        const fd = fs.openSync(target, flags, mode);
        writeFileSync(join(root, "b-claimed"), String(lstatSync(lockPath).ino));
        waitFor(join(root, "resume"));
        return fd;
      }
      if (role === "B" && String(target) === trustPath && existsSync(lockPath)) {
        writeFileSync(join(root, "b-lock"), JSON.stringify({
          ino: lstatSync(lockPath).ino, dev: lstatSync(lockPath).dev, entries: readdirSync(lockPath).sort(),
        }));
      }
      return fs.openSync(target, flags, mode);
    },
    rmdirSync(target) {
      if (role === "A" && String(target) === lockPath) {
        if (rmdirs === 0) {
          writeFileSync(join(root, "a-published"), readFileSync(trustPath, "utf8"));
          waitFor(join(root, "b-claimed"));
        }
        writeFileSync(join(root, "a-rmdirs"), String(++rmdirs));
      }
      return fs.rmdirSync(target);
    },
  };
  new ProjectTrustStore(agentDir, { lockfile, host: { fs: hostFs, path, platform: process.platform } })
    .set(join(root, role === "A" ? "a" : "b"), role === "A");
}

if (process.argv[2] === "A" || process.argv[2] === "B") worker(process.argv[2], process.argv[3]);
else test("a delayed claim recovers the same lock after the winner exhausts rmdir retries", { timeout: 20000 }, async t => {
  mkdirSync(workspace, { recursive: true });
  const root = mkdtempSync(join(realpathSync(workspace), "case-"));
  const agentDir = join(root, "agent");
  const lockPath = join(agentDir, "trust.json.lock");
  const trustPath = join(agentDir, "trust.json");
  mkdirSync(agentDir); mkdirSync(join(root, "a")); mkdirSync(join(root, "b")); mkdirSync(lockPath);
  utimesSync(lockPath, new Date(Date.now() - 15_000), new Date(Date.now() - 15_000));
  const before = lstatSync(lockPath);
  const children = [];
  const start = role => {
    const child = spawn(process.execPath, [self, role, root], { stdio: ["ignore", "pipe", "pipe"], timeout: 8000 });
    let output = "";
    child.stdout.on("data", chunk => { output += chunk; });
    child.stderr.on("data", chunk => { output += chunk; });
    children.push(child);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => { child.kill("SIGKILL"); reject(new Error(role + " timed out " + output)); }, 8000);
      child.on("error", error => { clearTimeout(timer); reject(error); });
      child.on("exit", code => {
        clearTimeout(timer);
        if (code === 0) resolve();
        else reject(new Error(role + " failed: " + output));
      });
    });
  };
  t.after(() => rmSync(root, { recursive: true, force: true }));
  try {
    const bDone = start("B");
    bDone.catch(() => {}); // The parent checks this result after A exits.
    waitFor(join(root, "b-delayed"));
    const aDone = start("A");
    waitFor(join(root, "a-published"));
    assert.equal(JSON.parse(readFileSync(trustPath, "utf8"))[realpathSync(join(root, "a"))], true);
    writeFileSync(join(root, "occupy"), "");
    waitFor(join(root, "b-claimed"));
    assert.equal(Number(readFileSync(join(root, "b-claimed"), "utf8")), before.ino);
    assert.deepEqual(readdirSync(lockPath), [CLAIM]);
    await aDone;
    assert.equal(readFileSync(join(root, "a-rmdirs"), "utf8"), "8");
    assert.equal(lstatSync(lockPath).ino, before.ino);
    assert.deepEqual(readdirSync(lockPath), [CLAIM]);
    writeFileSync(join(root, "resume"), "");
    await bDone;
    const saved = JSON.parse(readFileSync(trustPath, "utf8"));
    assert.equal(saved[realpathSync(join(root, "a"))], true);
    assert.equal(saved[realpathSync(join(root, "b"))], false);
    const held = JSON.parse(readFileSync(join(root, "b-lock"), "utf8"));
    assert.equal(held.ino, before.ino);
    assert.equal(held.dev, before.dev);
    assert.equal(held.entries.length, 1);
    assert.equal(ownedStage.test(held.entries[0]), true);
    assert.equal(existsSync(lockPath), false);
  } finally {
    for (const child of children) if (child.exitCode === null) child.kill("SIGKILL");
  }
});
