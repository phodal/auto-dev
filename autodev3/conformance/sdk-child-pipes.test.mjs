import assert from "node:assert/strict";
import { mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import {
  createBashTool as portableBash, createLocalBashOperations as portableOperations,
} from "../coding-agent/js/process.mjs";
import { createBashTool as trustedBash, createLocalBashOperations } from "../coding-agent/js/trusted-local.mjs";

const workspaceRoot = fileURLToPath(new URL("../../build/child-pipes/", import.meta.url));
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

test("output written after exit is kept while a descendant still writes", posix, async t => {
  const cwd = await workspace(t, "tail-");
  const command = "(for i in 1 2 3 4 5 6; do sleep 0.05; printf 'TICK%s\\n' \"$i\"; done) & printf 'HEAD\\n'";
  const result = await timed(() => trustedBash(cwd).execute("tail-tool", { command }));
  const output = textOf(result.value);
  assert.match(output, /HEAD/);
  assert.match(output, /TICK6/);
  assert.ok(result.elapsedMs >= 250, "returned before post-exit ticks: " + result.elapsedMs + "ms");
  assert.ok(result.elapsedMs < 1500, "post-exit drain waited " + result.elapsedMs + "ms");
});

test("timeout and abort still kill a writing descendant after the shell exits", posix, async t => {
  const cwd = await workspace(t, "kill-");
  const timeoutMarker = join(cwd, "timeout-survived");
  const timeoutCommand =
    `(sleep 0.6; printf survived > '${timeoutMarker}') & ` +
    `(while true; do printf tick; sleep 0.05; done) & printf ready`;
  await assert.rejects(
    trustedBash(cwd).execute("timeout-tail", { command: timeoutCommand, timeout: 0.2 }),
    /timed out/,
  );

  const abortMarker = join(cwd, "abort-survived");
  const abortCommand =
    `(sleep 0.6; printf survived > '${abortMarker}') & ` +
    `(while true; do printf tick; sleep 0.05; done) & printf ready`;
  const controller = new AbortController();
  const pending = trustedBash(cwd).execute("abort-tail", { command: abortCommand }, controller.signal);
  await delay(80);
  controller.abort();
  await assert.rejects(pending, /aborted|Operation aborted/);
  await delay(700);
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
