import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import * as fs from "node:fs";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { delimiter, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { ProjectTrustStore } from "./trust-manager.mjs";
import { ProjectTrustStore as HostTrustStore } from "../coding-agent/js/project-trust.mjs";

const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
const lockfile = require("proper-lockfile");
const lib = fileURLToPath(new URL("../cli/build/install/autodev3/lib/", import.meta.url));

test("packaged JVM and Node stores coordinate trust decisions under the same directory lock", { timeout: 45000 }, async t => {
  const root = realpathSync(mkdtempSync(join(tmpdir(), "autodev-trust-")));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const dir = join(root, "agent");
  mkdirSync(dir);
  const lockfilePath = join(dir, "trust.json.lock");
  const state = join(dir, "trust.json");
  const store = new ProjectTrustStore(dir);
  const keys = Array.from({ length: 16 }, (_, i) => join(root, String(i)));
  for (const key of keys) mkdirSync(key);
  const source = join(root, "Writer.java");
  writeFileSync(source, `
    import cc.unitmesh.autodev.host.jvm.JvmProjectTrustStore;
    import java.nio.file.*;
    public class Writer {
      public static void main(String[] args) throws Exception {
        var store = new JvmProjectTrustStore(Path.of(args[0]), null);
        if (args.length == 3 && args[2].equals("pause")) {
          var paused = new JvmProjectTrustStore(Path.of(args[0]), null, (stage, target) -> {
            System.out.println("staged");
            try {
              if (System.in.read() < 0) throw new AssertionError("writer not released");
              Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
              return kotlin.Unit.INSTANCE;
            } catch (java.io.IOException revoked) {
              throw new java.io.UncheckedIOException(revoked);
            }
          });
          try {
            paused.set(Path.of(args[1]), true);
            throw new AssertionError("stale writer published");
          } catch (java.io.UncheckedIOException revoked) {
            if (!(revoked.getCause() instanceof NoSuchFileException)) throw revoked;
            System.out.println("revoked");
          }
          return;
        }
        if (args.length == 2) {
          store.set(Path.of(args[1]), false);
          return;
        }
        try {
          if (!Boolean.FALSE.equals(store.get(Path.of(args[1])))) throw new AssertionError("missing Node decision");
          System.out.println("ready");
          if (System.in.read() < 0) throw new AssertionError("writer not released");
          for (int i = 2; i < args.length; i += 2) store.set(Path.of(args[i]), true);
          System.out.println("written");
        } catch (Exception busy) {
          if (!(busy instanceof FileAlreadyExistsException)) throw busy;
          System.out.println("busy");
        }
      }
    }
  `);
  const cp = join(lib, "*");
  execFileSync("javac", ["-proc:none", "--release", "17", "-cp", cp, "-d", root, source], { timeout: 20000 });
  const java = ["-cp", root + delimiter + cp, "Writer", dir];
  const args = [...java, ...keys];
  store.set(keys[0], false);
  const original = readFileSync(state, "utf8");
  const release = lockfile.lockSync(dir, { realpath: false, lockfilePath });
  try {
    assert.equal(execFileSync("java", args, { timeout: 6000, encoding: "utf8" }).trim(), "busy");
    assert.equal(readFileSync(state, "utf8"), original);
    assert.ok(existsSync(lockfilePath));
  } finally {
    release();
  }

  const writer = spawn("java", args, { timeout: 10000 });
  let out = "", err = "";
  const ready = once(writer.stdout, "data");
  writer.stdout.setEncoding("utf8").on("data", chunk => { out += chunk; });
  writer.stderr.setEncoding("utf8").on("data", chunk => { err += chunk; });
  const done = once(writer, "close");
  try {
    await Promise.race([ready, done]);
    assert.equal(out.trim(), "ready", err || out);
    writer.stdin.end("go\n");
    for (let i = 0; i < keys.length; i += 2) store.set(keys[i], false);
    const [status] = await done;
    assert.equal(status, 0, err);
    assert.deepEqual(out.trim().split(/\r?\n/), ["ready", "written"]);
  } finally {
    if (writer.exitCode === null && writer.signalCode === null) writer.kill();
    await done;
  }
  assert.equal(Object.keys(JSON.parse(readFileSync(state, "utf8"))).length, keys.length);
  keys.forEach((key, i) => assert.equal(store.get(key), i % 2 === 1));
  assert.equal(existsSync(lockfilePath), false);

  await t.test("JVM takeover revokes a paused Node rename and preserves the newer denial", () => {
    let tookOver = false;
    const paused = new HostTrustStore(dir, {
      lockfile,
      host: { fs: { ...fs, renameSync(from, to) {
        assert.equal(to, state);
        const old = new Date(Date.now() - 30_000);
        fs.utimesSync(lockfilePath, old, old);
        execFileSync("java", [...java, keys[1]], { timeout: 6000 });
        tookOver = true;
        return fs.renameSync(from, to);
      } } },
    });
    assert.equal(store.get(keys[1]), true);
    assert.throws(() => paused.set(keys[2], true), { code: "ENOENT" });
    assert.ok(tookOver);
    assert.equal(store.get(keys[1]), false);
    assert.equal(store.get(keys[2]), false);
    assert.equal(Object.keys(JSON.parse(readFileSync(state, "utf8"))).length, keys.length);
    assert.equal(existsSync(lockfilePath), false);
  });

  await t.test("Node takeover revokes a paused JVM rename and preserves the newer denial", async () => {
    const paused = spawn("java", [...java, keys[2], "pause"], { timeout: 10000 });
    const ready = once(paused.stdout, "data");
    const done = once(paused, "close");
    let output = "", error = "";
    paused.stdout.setEncoding("utf8").on("data", chunk => { output += chunk; });
    paused.stderr.setEncoding("utf8").on("data", chunk => { error += chunk; });
    try {
      await Promise.race([ready, done]);
      assert.equal(output.trim(), "staged", error);
      const old = new Date(Date.now() - 30_000);
      fs.utimesSync(lockfilePath, old, old);
      store.set(keys[3], false);
      paused.stdin.end("go\n");
      const [status] = await done;
      assert.equal(status, 0, error);
      assert.deepEqual(output.trim().split(/\r?\n/), ["staged", "revoked"]);
    } finally {
      if (paused.exitCode === null && paused.signalCode === null) paused.kill();
      await done;
    }
    assert.equal(store.get(keys[2]), false);
    assert.equal(store.get(keys[3]), false);
    assert.equal(Object.keys(JSON.parse(readFileSync(state, "utf8"))).length, keys.length);
    assert.equal(existsSync(lockfilePath), false);
  });
});
