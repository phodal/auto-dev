import assert from "node:assert/strict";
import { readFile, rm, stat } from "node:fs/promises";
import { test } from "node:test";
import { createSessionBash, executeBashWithOperations } from "../coding-agent/js/bash-executor.mjs";

test("session streams decoded deltas before journaling the original command and options", async () => {
  const seen = [];
  const runner = createSessionBash(process.cwd(), event => seen.push(event), (...args) => seen.push(args));
  const options = {
    id: "interactive", excludeFromContext: true,
    operations: {
      async exec(command, cwd, { onData }) {
        assert.equal(command, "build");
        assert.equal(cwd, process.cwd());
        const data = Buffer.from("\x1b[32m\u00e9");
        onData(data.subarray(0, -1));
        onData(data.subarray(-1));
        assert.deepEqual(seen, ["\u00e9", { type: "bash_execution_update", id: options.id, delta: "\u00e9" }]);
        onData(Buffer.from([0xc3]));
        return { exitCode: 4 };
      },
    },
  };
  const result = await runner.executeBash("build", chunk => seen.push(chunk), options);
  assert.equal(result.output, "\u00e9\ufffd");
  assert.equal(result.exitCode, 4);
  assert.deepEqual(seen.slice(2), [
    "\ufffd", { type: "bash_execution_update", id: options.id, delta: "\ufffd" },
    ["build", result, options],
  ]);
});

test("abort synchronously signals all remaining operations including duplicate ids", async () => {
  const pending = [];
  const runner = createSessionBash(process.cwd());
  const operations = {
    exec(command, cwd, { signal }) {
      return new Promise(resolve => pending.push({ signal, finish: () => resolve({ exitCode: 0 }) }));
    },
  };
  const start = () => runner.executeBash("work", undefined, { operations, id: "same" });
  const first = start(), second = start(), third = start();
  pending[0].finish();
  assert.equal((await first).cancelled, false);
  assert.equal(runner.isBashRunning, true);
  runner.abortBash();
  assert.deepEqual(pending.map(call => call.signal.aborted), [false, true, true]);
  pending[1].finish();
  pending[2].finish();
  for (const result of await Promise.all([second, third])) {
    assert.equal(result.cancelled, true);
    assert.equal(result.exitCode, undefined);
  }
  assert.equal(runner.isBashRunning, false);
});

test("discarded chunks remain in the private, complete log even on abort", async t => {
  const controller = new AbortController();
  const first = "a".repeat(64 * 1024);
  const last = "b".repeat(44 * 1024);
  const result = await executeBashWithOperations("show", "/virtual", {
    async exec(command, cwd, { signal, onData }) {
      assert.equal(cwd, "/virtual");
      assert.equal(signal, controller.signal);
      onData(Buffer.from(first));
      onData(Buffer.from(last));
      controller.abort();
      throw new Error("cancelled");
    },
  }, { signal: controller.signal });
  assert.ok(result.fullOutputPath);
  t.after(() => rm(result.fullOutputPath, { force: true }));
  assert.equal(result.cancelled, true);
  assert.equal(result.truncated, true);
  assert.equal(result.output, last);
  assert.equal(await readFile(result.fullOutputPath, "utf8"), first + last);
  if (process.platform !== "win32") assert.equal((await stat(result.fullOutputPath)).mode & 0o077, 0);
});

test("standalone execution never falls back to local Bash", async () => {
  await assert.rejects(executeBashWithOperations("true", process.cwd(), undefined), /operations required/);
});

test("trusted session uses local Bash without model tool formatting", { skip: process.platform === "win32" }, async () => {
  const runner = createSessionBash(process.cwd());
  const result = await runner.executeBash("printf 'one\\r\\n'; exit 3");
  assert.equal(result.output, "one\n");
  assert.equal(result.exitCode, 3);
  assert.equal(result.truncated, false);
  assert.equal(result.fullOutputPath, undefined);
});
