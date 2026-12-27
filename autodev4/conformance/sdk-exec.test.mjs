import assert from "node:assert/strict";
import { constants as bufferConstants } from "node:buffer";
import { ChildProcess } from "node:child_process";
import { mkdir, rm } from "node:fs/promises";
import { constants as osConstants } from "node:os";
import { PassThrough } from "node:stream";
import { setImmediate as waitImmediate } from "node:timers/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as buffer from "node:buffer";
import { StringDecoder } from "node:string_decoder";
import { spawn } from "node:child_process";
import { execCommand, createExecCommand } from "../coding-agent/js/exec.mjs";

const posix = { skip: process.platform === "win32", timeout: 15000 };
const ready = { timeout: 15000 };
const root = fileURLToPath(new URL("../../build/sdk-exec/", import.meta.url));
const cwd = process.cwd();

function nodeHost(overrides = {}) {
  return {
    spawn,
    buffer,
    StringDecoder,
    os: { constants: osConstants },
    signals: osConstants.signals,
    ...overrides,
  };
}

async function workspace(t, prefix) {
  const dir = join(root, prefix + process.pid + "-" + Math.random().toString(16).slice(2));
  await mkdir(dir, { recursive: true });
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

test("reports spawn errors in stderr", ready, async () => {
  const result = await execCommand("pi-command-that-does-not-exist-11085", [], cwd);
  assert.equal(result.code, 1);
  assert.equal(result.killed, false);
  assert.equal(result.truncated, false);
  assert.equal(result.stdout, "");
  assert.match(result.stderr, /ENOENT/);
});

test("keeps stderr empty when a command exits silently", ready, async () => {
  const result = await execCommand(process.execPath, ["-e", "process.exit(1)"], cwd);
  assert.deepEqual(result, { stdout: "", stderr: "", code: 1, killed: false, truncated: false });
});

for (const maxBuffer of [-1, 0.5, Number.NaN, Number.POSITIVE_INFINITY, Number.NEGATIVE_INFINITY, bufferConstants.MAX_STRING_LENGTH + 1]) {
  test("rejects invalid maxBuffer " + String(maxBuffer), ready, async () => {
    await assert.rejects(
      () => execCommand("pi-command-that-does-not-exist-11360", [], cwd, { maxBuffer }),
      RangeError,
    );
  });
}

for (const maxBuffer of [0, bufferConstants.MAX_STRING_LENGTH]) {
  test("accepts maxBuffer boundary " + maxBuffer, ready, async () => {
    const result = await execCommand(process.execPath, ["-e", ""], cwd, { maxBuffer });
    assert.deepEqual(result, { stdout: "", stderr: "", code: 0, killed: false, truncated: false });
  });
}

test("truncates all output when maxBuffer is zero", ready, async () => {
  const result = await execCommand(process.execPath, ["-e", 'process.stdout.write("x")'], cwd, { maxBuffer: 0 });
  assert.equal(result.stdout, "");
  assert.equal(result.stderr, "");
  assert.equal(result.truncated, true);
  assert.equal(result.killed, true);
  assert.notEqual(result.code, 0);
});

test("caps combined output at maxBuffer, terminates the command, and reports truncation", ready, async () => {
  const script =
    'process.stderr.write("e".repeat(600)); process.stdout.write("o".repeat(600)); setInterval(() => process.stdout.write("x".repeat(1000)), 10);';
  const result = await execCommand(process.execPath, ["-e", script], cwd, { maxBuffer: 1000 });
  assert.equal(result.truncated, true);
  assert.equal(result.killed, true);
  assert.notEqual(result.code, 0);
  assert.equal(Buffer.byteLength(result.stdout) + Buffer.byteLength(result.stderr), 1000);
});

for (const [stream, output, maxBuffer, expected] of [
  ["stdout", "\u20ac", 1, ""],
  ["stderr", "\u20ac", 1, ""],
  ["stdout", "a\u20ac\u{1F642}", 5, "a\u20ac"],
  ["stderr", "a\u20ac\u{1F642}", 5, "a\u20ac"],
]) {
  test("keeps complete UTF-8 characters from " + stream + " output capped at " + maxBuffer + " bytes", ready, async () => {
    const script = "process." + stream + ".write(" + JSON.stringify(output) + ")";
    const result = await execCommand(process.execPath, ["-e", script], cwd, { maxBuffer });
    assert.equal(result[stream], expected);
    assert.equal(result.truncated, true);
    assert.equal(result.killed, true);
    assert.notEqual(result.code, 0);
    assert.ok(Buffer.byteLength(result.stdout) + Buffer.byteLength(result.stderr) <= maxBuffer);
  });
}

test("still flushes incomplete UTF-8 at normal EOF when output was not truncated", ready, async () => {
  const script = "process.stdout.write(Buffer.from([0xe2])); process.stderr.write(Buffer.from([0xf0]));";
  const result = await execCommand(process.execPath, ["-e", script], cwd);
  assert.deepEqual(result, { stdout: "\uFFFD", stderr: "\uFFFD", code: 0, killed: false, truncated: false });
});

test("leaves output up to maxBuffer unchanged", ready, async () => {
  const result = await execCommand(process.execPath, ["-e", 'process.stdout.write("a".repeat(1000))'], cwd, {
    maxBuffer: 1000,
  });
  assert.deepEqual(result, { stdout: "a".repeat(1000), stderr: "", code: 0, killed: false, truncated: false });
});

test("returns when a shell child keeps writing after the shell is terminated", posix, async t => {
  await workspace(t, "yes-");
  const result = await execCommand("sh", ["-c", "yes; echo done"], cwd, { maxBuffer: 1000 });
  assert.equal(result.killed, true);
  assert.equal(result.truncated, true);
  assert.equal(result.stdout, "y\n".repeat(500));
});

test("reports 128 + SIGTERM for a timeout", posix, async () => {
  const result = await execCommand(process.execPath, ["-e", "setInterval(() => {}, 1000)"], cwd, { timeout: 100 });
  assert.equal(result.code, 143);
  assert.equal(result.killed, true);
  assert.equal(result.truncated, false);
});

test("reports 128 + SIGTERM for an abort", posix, async () => {
  const controller = new AbortController();
  setTimeout(() => controller.abort(), 100);
  const result = await execCommand(process.execPath, ["-e", "setInterval(() => {}, 1000)"], cwd, {
    signal: controller.signal,
  });
  assert.equal(result.code, 143);
  assert.equal(result.killed, true);
  assert.equal(result.truncated, false);
});

test("reports 128 + the signal number for a command killed by someone else", posix, async () => {
  const result = await execCommand(process.execPath, ["-e", 'process.kill(process.pid, "SIGKILL")'], cwd);
  assert.equal(result.code, 137);
  assert.equal(result.killed, false);
  assert.equal(result.truncated, false);
});

test("force-kills a command that ignores SIGTERM", posix, async () => {
  const script = 'process.on("SIGTERM", () => {}); process.stdout.write("xx"); setInterval(() => {}, 1000);';
  const result = await execCommand(process.execPath, ["-e", script], cwd, { maxBuffer: 1 });
  assert.equal(result.stdout, "x");
  assert.equal(result.killed, true);
  assert.equal(result.truncated, true);
  assert.notEqual(result.code, 0);
});

test("executes with the default cap when the runtime string limit is below 256 MiB", ready, async t => {
  const execCommand = createExecCommand(nodeHost({
    buffer: { constants: { ...buffer.constants, MAX_STRING_LENGTH: 268435440 } },
  }));
  const result = await execCommand(process.execPath, ["-e", 'process.stdout.write("ok")'], cwd);
  assert.deepEqual(result, { stdout: "ok", stderr: "", code: 0, killed: false, truncated: false });
});

test("still rejects an explicit cap above the runtime string limit", ready, async t => {
  const execCommand = createExecCommand(nodeHost({
    buffer: { constants: { ...buffer.constants, MAX_STRING_LENGTH: 268435440 } },
  }));
  await assert.rejects(
    () => execCommand(process.execPath, ["-e", ""], cwd, { maxBuffer: 268435441 }),
    RangeError,
  );
});

for (const stream of ["stdout", "stderr"]) {
  test("discards pending " + stream + " UTF-8 bytes when either stream exceeds the cap", ready, async t => {
    const child = new ChildProcess();
    const stdout = new PassThrough();
    const stderr = new PassThrough();
    child.stdout = stdout;
    child.stderr = stderr;
    child.kill = () => {
      queueMicrotask(() => {
        child.emit("exit", null, "SIGTERM");
        child.emit("close", null, "SIGTERM");
      });
      return true;
    };
    const execCommand = createExecCommand(nodeHost({ spawn: () => child }));
    const resultPromise = execCommand("test-command", [], cwd, { maxBuffer: 3 });
    const output = stream === "stdout" ? stdout : stderr;
    const otherOutput = stream === "stdout" ? stderr : stdout;
    output.write(Buffer.from([0x61, 0xe2]));
    await waitImmediate();
    otherOutput.write(Buffer.from([0xe2]));
    await waitImmediate();
    output.write(Buffer.from([0x82, 0xac]));
    const result = await resultPromise;
    assert.equal(result.stdout, stream === "stdout" ? "a" : "");
    assert.equal(result.stderr, stream === "stderr" ? "a" : "");
    assert.equal(result.truncated, true);
    assert.equal(result.killed, true);
    assert.notEqual(result.code, 0);
    assert.ok(Buffer.byteLength(result.stdout) + Buffer.byteLength(result.stderr) <= 3);
  });
}
