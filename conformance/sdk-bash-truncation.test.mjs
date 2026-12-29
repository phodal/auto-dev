import assert from "node:assert/strict";
import { mkdtemp, readdir, readFile, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { createBashTool } from "../coding-agent/js/process.mjs";

async function workspace(t) {
  const cwd = await mkdtemp(join(tmpdir(), "autodev3-sdk-bash-truncation-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function forget(t, path) {
  if (path) t.after(() => rm(path, { force: true }));
}

function tool(cwd, exec) {
  return createBashTool(cwd, { operations: { exec } });
}

function text(result) {
  return result.content?.filter(block => block.type === "text").map(block => block.text).join("\n") ?? "";
}

test("over-long last line keeps the tail and names the line size", async t => {
  const cwd = await workspace(t);
  const longLine = `${"y".repeat(219_000)}END`;
  const bash = tool(cwd, async (_command, _dir, { onData }) => {
    const data = Buffer.from(`first line\n${longLine}\n`);
    for (let i = 0; i < data.length; i += 8192) onData(data.subarray(i, i + 8192));
    return { exitCode: 0 };
  });
  const result = await bash.execute("long-last-line", { command: "long" });
  await forget(t, result.details?.fullOutputPath);
  const output = text(result);
  assert.equal(result.details.truncation.lastLinePartial, true);
  assert.match(output, /yyyyEND/);
  assert.match(output, /\[Showing last 50\.0KB of line 2 /);
  assert.match(output, /Full output: /);
});

test("over-long line followed by a blank line still shows the line ending", async t => {
  const cwd = await workspace(t);
  for (const [length, eol] of [[60_000, "\n"], [219_000, "\n"], [219_000, "\r\n"]]) {
    const longLine = `${"y".repeat(length)}END`;
    const bash = tool(cwd, async (_command, _dir, { onData }) => {
      const data = Buffer.from(`first line${eol}${longLine}${eol}${eol}`);
      for (let i = 0; i < data.length; i += 8192) onData(data.subarray(i, i + 8192));
      return { exitCode: 0 };
    });
    const result = await bash.execute("long-blank", { command: "long-line" });
    await forget(t, result.details?.fullOutputPath);
    const output = text(result);
    assert.equal(result.details.truncation.lastLinePartial, true);
    assert.match(output, /^y+END\r?\n/);
    assert.match(output, /\[Showing last 50\.0KB of line 2 /);
  }
});

test("line-count truncation keeps structured output complete and a private full log", async t => {
  const cwd = await workspace(t);
  const bash = tool(cwd, async (_command, _dir, { onData }) => {
    for (let i = 1; i <= 3000; i++) onData(Buffer.from(`${i}\n`));
    return { exitCode: 0 };
  });
  const result = await bash.execute("line-cap", { command: "seq" });
  const path = result.details?.fullOutputPath;
  await forget(t, path);
  assert.equal(result.details.truncation.truncated, true);
  assert.equal(result.details.truncation.truncatedBy, "lines");
  assert.equal(result.structuredContent.truncated, false);
  assert.equal(result.structuredContent.output, `${Array.from({ length: 3000 }, (_, i) => i + 1).join("\n")}\n`);
  assert.equal("full_output_path" in result.structuredContent, false);
  assert.match(text(result), /\[Showing lines \d+-\d+ of \d+\. Full output: /);
  const full = await readFile(path, "utf8");
  assert.equal(full.startsWith("1\n2\n3\n"), true);
  assert.equal(full.endsWith("2998\n2999\n3000\n"), true);
  if (process.platform !== "win32") assert.equal((await stat(path)).mode & 0o077, 0);
});

test("timeout and operations abort keep the truncated full output path", async t => {
  const cwd = await workspace(t);
  for (const testCase of [
    { error: "timeout:5", expected: "Command timed out after 5 seconds" },
    { error: "aborted", expected: "Command aborted" },
  ]) {
    const bash = tool(cwd, async (_command, _dir, { onData }) => {
      for (let i = 1; i <= 3000; i++) onData(Buffer.from(`${i}\n`));
      throw new Error(testCase.error);
    });
    let error;
    try {
      await bash.execute(`fail-${testCase.error}`, { command: "chatty-fail" });
    } catch (cause) {
      error = cause;
    }
    assert.equal(error instanceof Error, true);
    assert.match(error.message, new RegExp(testCase.expected));
    assert.match(error.message, /\[Showing lines \d+-\d+ of \d+\. Full output: /);
    assert.equal(error.message.includes("Full output: undefined"), false);
    const path = error.message.match(/Full output: ([^\]\n]+)/)?.[1];
    await forget(t, path);
    const full = await readFile(path, "utf8");
    assert.equal(full.includes("1\n2\n3"), true);
    assert.equal(full.includes("2998\n2999\n3000"), true);
    if (process.platform !== "win32") assert.equal((await stat(path)).mode & 0o077, 0);
  }
});

test("caller abort still removes a truncated private log", async t => {
  const cwd = await workspace(t);
  // Other test processes may be writing their own logs concurrently.
  const previous = process.env.TMPDIR;
  process.env.TMPDIR = cwd;
  t.after(() => {
    if (previous === undefined) delete process.env.TMPDIR;
    else process.env.TMPDIR = previous;
  });
  const ready = Promise.withResolvers();
  const controller = new AbortController();
  const bash = tool(cwd, async (_command, _dir, { onData, signal }) => {
    for (let i = 1; i <= 3000; i++) onData(Buffer.from(`${i}\n`));
    ready.resolve();
    await new Promise((_, reject) => {
      const fail = () => reject(new Error("aborted"));
      if (signal.aborted) fail();
      else signal.addEventListener("abort", fail, { once: true });
    });
  });
  const pending = bash.execute("abort-log", { command: "chatty" }, controller.signal);
  await Promise.race([ready.promise, pending]);
  const written = await readdir(cwd);
  controller.abort();
  await assert.rejects(pending);
  assert.equal(written.length, 1);
  assert.match(written[0], /^autodev3-bash-.*\.log$/);
  assert.deepEqual(await readdir(cwd), []);
});
