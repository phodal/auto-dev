import assert from "node:assert/strict";
import { ChildProcess } from "node:child_process";
import { EventEmitter } from "node:events";
import { mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { PassThrough } from "node:stream";
import { setImmediate as nextTurn, setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import {
  createBashTool as portableBash, createLocalBashOperations as portableOperations,
} from "../coding-agent/js/process.mjs";
import { createBashTool as trustedBash, createLocalBashOperations } from "../coding-agent/js/trusted-local.mjs";
import { jsCreateLocalBashOperations } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const workspaceRoot = fileURLToPath(new URL("../build/child-pipes/", import.meta.url));
const posix = { skip: process.platform === "win32", timeout: 8000 };

async function workspace(t, prefix) {
  const cwd = join(workspaceRoot, prefix + process.pid + "-" + Math.random().toString(16).slice(2));
  await mkdir(cwd, { recursive: true });
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function textOf(result) {
  return result?.content?.filter(block => block.type === "text").map(block => block.text).join("\n") ?? "";
}

async function reap(pidFile) {
  try {
    const pid = Number((await readFile(pidFile, "utf8")).trim());
    if (Number.isInteger(pid) && pid > 0) {
      try { process.kill(pid, "SIGKILL"); } catch {}
    }
  } catch {}
}

async function timed(run) {
  const started = Date.now();
  const value = await run();
  return { value, elapsedMs: Date.now() - started };
}

test("portable local operations still require trustedShell", () => {
  assert.throws(() => portableOperations(), /trustedShell/);
});

test("spawn failures reject through both shell interfaces without waiting for a running process", posix, async t => {
  const cwd = await workspace(t, "missing-");
  const getShellConfig = () => ({ shell: join(cwd, "missing-shell"), args: ["-c"] });
  await assert.rejects(trustedBash(cwd, { getShellConfig }).execute("missing", { command: "true" }), /ENOENT/);
  await assert.rejects(createLocalBashOperations({ getShellConfig }).exec("true", cwd, {
    onData() {},
  }), /ENOENT/);
});

test("quiet descendant releases both shell interfaces after exit grace", posix, async t => {
  const cwd = await workspace(t, "quiet-");
  const command = "sleep 1.2 & printf done";
  const tool = await timed(() => trustedBash(cwd).execute("quiet-tool", { command }));
  assert.equal(textOf(tool.value), "done");
  assert.ok(tool.elapsedMs < 800, "trusted tool waited " + tool.elapsedMs + "ms");

  const chunks = [];
  const ops = await timed(() => createLocalBashOperations().exec(command, cwd, {
    onData: data => chunks.push(Buffer.from(data)),
  }));
  assert.equal(ops.value.exitCode, 0);
  assert.equal(Buffer.concat(chunks).toString("utf8"), "done");
  assert.ok(ops.elapsedMs < 800, "local operations waited " + ops.elapsedMs + "ms");

  const portable = await timed(() =>
    portableBash(cwd, { trustedShell: true }).execute("quiet-portable", { command }));
  assert.equal(textOf(portable.value), "done");
  assert.ok(portable.elapsedMs < 800, "portable trusted shell waited " + portable.elapsedMs + "ms");
});

test("never-exit quiet descendant does not pin the shell wait", posix, async t => {
  const cwd = await workspace(t, "hold-");
  const pidFile = join(cwd, "hold.pid");
  t.after(() => reap(pidFile));
  const command = `sleep 30 & echo $! > '${pidFile}'; printf done`;
  const result = await timed(() => trustedBash(cwd).execute("hold-tool", { command }));
  assert.equal(textOf(result.value), "done");
  assert.ok(result.elapsedMs < 800, "held pipe waited " + result.elapsedMs + "ms");
});

test("output after exit rearms the idle grace for every chunk", { timeout: 8000 }, async t => {
  // Advance the idle clock explicitly so OS scheduling cannot turn an active writer into an idle one.
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const child = new EventEmitter();
  child.stdout = new PassThrough();
  child.stderr = new PassThrough();
  child.unref = () => {};
  const chunks = [];
  let finished = false;
  const operations = jsCreateLocalBashOperations({
    process, spawn: () => child, fs: { accessSync() {}, constants: { F_OK: 0 } },
    bufferFrom: text => Buffer.from(text),
  }, { getShellConfig: () => ({ shell: "controlled-shell", args: [] }) });
  const pending = operations.exec("controlled-command", "/controlled", { env: {},
    onData: data => chunks.push(data),
  }).then(result => { finished = true; return result; });
  await nextTurn();
  child.stdout.write("HEAD\n");
  await nextTurn();
  child.emit("exit", 0, null);
  await nextTurn();
  for (let index = 1; index <= 6; index++) {
    t.mock.timers.tick(50);
    await nextTurn();
    assert.equal(finished, false, "idle grace was not rearmed");
    (index % 2 ? child.stdout : child.stderr).write(`TICK${index}\n`);
    await nextTurn();
  }
  t.mock.timers.tick(99);
  await nextTurn();
  assert.equal(finished, false);
  t.mock.timers.tick(1);
  await nextTurn();
  assert.equal(finished, true);
  assert.equal((await pending).exitCode, 0);
  assert.equal(Buffer.concat(chunks).toString(), "HEAD\nTICK1\nTICK2\nTICK3\nTICK4\nTICK5\nTICK6\n");
});

test("timeout and abort still kill a writing descendant after the shell exits", posix, async t => {
  const cwd = await workspace(t, "kill-");
  const timeoutMarker = join(cwd, "timeout-survived");
  const release = join(cwd, "release");
  for (const name of ["timeout-writer", "timeout-effect", "abort-writer", "abort-effect"]) {
    t.after(() => reap(join(cwd, name + ".pid")));
  }
  const timeoutCommand =
    `(while [ ! -e '${release}' ]; do sleep 0.01; done; printf survived > '${timeoutMarker}') & ` +
    `echo $! > '${join(cwd, "timeout-effect.pid")}'; ` +
    // Keep the pipe active without a scheduled sleep that can exceed the idle grace under load.
    `(while true; do printf tick; done) & echo $! > '${join(cwd, "timeout-writer.pid")}'; printf ready`;
  await assert.rejects(
    trustedBash(cwd).execute("timeout-tail", { command: timeoutCommand, timeout: 0.2 }),
    /timed out/,
  );

  const abortMarker = join(cwd, "abort-survived");
  const abortCommand =
    `(while [ ! -e '${release}' ]; do sleep 0.01; done; printf survived > '${abortMarker}') & ` +
    `echo $! > '${join(cwd, "abort-effect.pid")}'; ` +
    `(while true; do printf tick; done) & echo $! > '${join(cwd, "abort-writer.pid")}'; printf ready`;
  const controller = new AbortController();
  const pending = trustedBash(cwd).execute("abort-tail", { command: abortCommand }, controller.signal);
  await delay(80);
  controller.abort();
  await assert.rejects(pending, /aborted|Operation aborted/);
  await writeFile(release, "go");
  await delay(100);
  await assert.rejects(readFile(timeoutMarker), { code: "ENOENT" });
  await assert.rejects(readFile(abortMarker), { code: "ENOENT" });
});

test("plain printf still returns immediately", posix, async t => {
  const cwd = await workspace(t, "plain-");
  await writeFile(join(cwd, "keep.txt"), "ok");
  const result = await timed(() => trustedBash(cwd).execute("plain", { command: "printf done" }));
  assert.equal(textOf(result.value), "done");
  assert.ok(result.elapsedMs < 500, "plain command waited " + result.elapsedMs + "ms");
});

for (const failure of ["abort", "timeout", "consumer error"]) {
  test(failure + " during a pending update kills descendants even after child close", posix, async t => {
    const cwd = await workspace(t, "closed-failure-");
    const pidFile = join(cwd, "descendant.pid");
    const marker = join(cwd, "survived");
    const release = join(cwd, "release");
    t.after(() => reap(pidFile));
    const controller = new AbortController();
    let closed = false;
    let childPid;
    let resolveClose;
    const childClosed = new Promise(resolve => { resolveClose = resolve; });
    const original = ChildProcess.prototype.spawn;
    t.mock.method(ChildProcess.prototype, "spawn", function (...args) {
      this.once("close", () => { closed = true; resolveClose(); });
      const result = Reflect.apply(original, this, args);
      childPid = this.pid;
      return result;
    });
    const kills = [];
    const originalKill = process.kill;
    t.mock.method(process, "kill", function (pid, signal) {
      kills.push({ pid, signal });
      return Reflect.apply(originalKill, this, [pid, signal]);
    });
    // Release the side effect only after execution has rejected and cleanup has finished.
    const command = `(while [ ! -e '${release}' ]; do sleep 0.01; done; ` +
      `printf survived > '${marker}') >/dev/null 2>&1 & echo $! > '${pidFile}'; printf ready`;
    const args = { command, ...(failure === "timeout" ? { timeout: 0.5 } : {}) };
    const expected = failure === "abort" ? /aborted|Operation aborted/ :
      failure === "timeout" ? /timed out/ : /consumer failed/;
    await assert.rejects(trustedBash(cwd).execute("closed-failure", args, controller.signal, async () => {
      await childClosed;
      if (failure === "abort") controller.abort();
      else if (failure === "consumer error") throw new Error("consumer failed");
      else await new Promise(() => {});
    }), expected);
    assert.equal(closed, true);
    assert.ok(Number.isInteger(childPid) && childPid > 0);
    assert.ok(kills.some(call => call.pid === -childPid && call.signal === "SIGKILL"),
      "operation failure must kill the original process group even after close");
    await writeFile(release, "go");
    await delay(100);
    await assert.rejects(readFile(marker), { code: "ENOENT" });
  });
}

test("successful output consumption preserves an explicitly backgrounded descendant", posix, async t => {
  const cwd = await workspace(t, "closed-success-");
  const pidFile = join(cwd, "descendant.pid");
  const marker = join(cwd, "survived");
  const release = join(cwd, "release");
  t.after(() => reap(pidFile));
  let resolveClose;
  const childClosed = new Promise(resolve => { resolveClose = resolve; });
  const original = ChildProcess.prototype.spawn;
  t.mock.method(ChildProcess.prototype, "spawn", function (...args) {
    this.once("close", resolveClose);
    return Reflect.apply(original, this, args);
  });
  const command = `(while [ ! -e '${release}' ]; do sleep 0.01; done; ` +
    `printf survived > '${marker}') >/dev/null 2>&1 & echo $! > '${pidFile}'; printf ready`;
  const result = await trustedBash(cwd).execute("closed-success", { command }, undefined, () => childClosed);
  assert.equal(textOf(result), "ready");
  assert.equal(result.structuredContent.exit_code, 0);
  await writeFile(release, "go");
  let output;
  for (let attempt = 0; attempt < 100; attempt++) {
    try { output = await readFile(marker, "utf8"); break; } catch (error) {
      if (error.code !== "ENOENT") throw error;
      await delay(10);
    }
  }
  assert.equal(output, "survived");
});
