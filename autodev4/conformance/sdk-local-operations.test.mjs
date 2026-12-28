import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import {
  createBashTool as portableBash, createLocalBashOperations as portableOperations,
} from "../coding-agent/js/process.mjs";
import { createBashTool as trustedBash, createLocalBashOperations } from "../coding-agent/js/trusted-local.mjs";

async function workspace(t) {
  const cwd = await mkdtemp(join(tmpdir(), "autodev3-local-ops-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function collect() {
  const chunks = [];
  return {
    chunks,
    onData(data) { chunks.push(data); },
    text() { return Buffer.concat(chunks.map(chunk => Buffer.from(chunk))).toString("utf8"); },
  };
}

const posix = { skip: process.platform === "win32", timeout: 15000 };

test("portable bash still refuses a local shell", async t => {
  const cwd = await workspace(t);
  await assert.rejects(portableBash(cwd).execute("denied", { command: "echo hi" }), /trustedShell/);
});

test("portable local operations require an explicit grant", () => {
  assert.throws(() => portableOperations(), /trustedShell/);
  assert.throws(() => createLocalBashOperations({ trustedShell: false }), /trustedShell/);
});

test("local operations run a command and stream buffers", posix, async t => {
  const cwd = await workspace(t);
  const output = collect();
  const result = await createLocalBashOperations().exec("printf local-ops", cwd, { onData: output.onData });
  assert.equal(result.exitCode, 0);
  assert.equal(output.text(), "local-ops");
});

test("signal-killed commands map to 128 plus the signal number", posix, async t => {
  const cwd = await workspace(t);
  const operations = createLocalBashOperations();
  for (const { signal, exitCode } of [{ signal: "KILL", exitCode: 137 }, { signal: "TERM", exitCode: 143 }]) {
    const result = await operations.exec(`kill -${signal} $$`, cwd, { onData() {} });
    assert.equal(result.exitCode, exitCode);
  }
});

test("missing custom shellPath is rejected before spawn", posix, async t => {
  const cwd = await workspace(t);
  await assert.rejects(
    createLocalBashOperations({ shellPath: join(cwd, "absent-shell") }).exec("echo hi", cwd, { onData() {} }),
    /Custom shell path not found/,
  );
});

test("injected getShellConfig is used for each Unix lookup and can select stdin transport", posix, async t => {
  const cwd = await workspace(t);
  let calls = 0;
  const operations = createLocalBashOperations({
    getShellConfig() {
      calls++;
      return {
        shell: process.execPath,
        args: ["-e", 'let input=""; process.stdin.setEncoding("utf8"); process.stdin.on("data", c => input += c); process.stdin.on("end", () => process.stdout.write(input));'],
        commandTransport: "stdin",
      };
    },
  });
  const command = "echo stdin-transport";
  const output = collect();
  const result = await operations.exec(command, cwd, { onData: output.onData });
  assert.equal(result.exitCode, 0);
  assert.equal(output.text(), command);
  await operations.exec("second", cwd, { onData() {} });
  assert.equal(calls, 2);
});

test("missing cwd reports the working directory error", posix, async t => {
  await workspace(t);
  await assert.rejects(
    createLocalBashOperations().exec("echo hi", "/this/directory/definitely/does/not/exist/12345", { onData() {} }),
    /Working directory does not exist/,
  );
});

test("trusted bash keeps command prefix and still requires the portable whitelist", posix, async t => {
  const cwd = await workspace(t);
  await assert.rejects(portableBash(cwd).execute("denied", { command: "echo hi" }), /trustedShell/);
  const prefixed = trustedBash(cwd, { commandPrefix: "export TEST_VAR=hello" });
  const result = await prefixed.execute("prefix", { command: "echo $TEST_VAR" });
  assert.equal(result.content[0].text.trim(), "hello");
});

test("an operations instance can inject a host resolver without opening the portable factory", posix, async t => {
  const cwd = await workspace(t);
  let seen;
  const getShellConfig = shellPath => {
    seen = shellPath ?? null;
    return { shell: "/bin/bash", args: ["-c"] };
  };
  const output = collect();
  const result = await createLocalBashOperations({ shellPath: "/bin/bash", getShellConfig }).exec("printf bound", cwd, {
    onData: output.onData,
  });
  assert.equal(seen, "/bin/bash");
  assert.equal(result.exitCode, 0);
  assert.equal(output.text(), "bound");
  await assert.rejects(portableBash(cwd).execute("still-denied", { command: "true" }), /trustedShell/);
});
