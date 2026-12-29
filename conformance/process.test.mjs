import assert from "node:assert/strict";
import { ChildProcess } from "node:child_process";
import { promises as fs } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import * as tools from "../coding-agent/js/process.mjs";

async function workspace(t) {
  const cwd = await fs.mkdtemp(join(tmpdir(), "autodev3-process-"));
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));
  return cwd;
}

test("factories expose common declarations and definition aliases", async t => {
  const cwd = await workspace(t);
  for (const name of ["Bash", "Grep", "Find", "Ls"]) {
    const factory = tools[`create${name}Tool`];
    assert.equal(tools[`create${name}ToolDefinition`], factory);
    const tool = factory(cwd);
    assert.equal(tool.name, name.toLowerCase());
    assert.equal(tool.parameters.additionalProperties, false);
    assert.equal(typeof tool.execute, "function");
  }
});

test("list, find and grep use real files, relative names and ignore rules", async t => {
  const cwd = await workspace(t);
  await fs.mkdir(join(cwd, "src"));
  await fs.writeFile(join(cwd, ".gitignore"), "skip.txt\n");
  await fs.writeFile(join(cwd, "skip.txt"), "a.b\n");
  await fs.writeFile(join(cwd, "src", "note.txt"), "before\nA.B\na-b\na.b\n");
  await fs.writeFile(join(cwd, "src", "other.md"), "a.b\n");
  const ls = await tools.createLsTool(cwd).execute("ls", { limit: 2 });
  assert.match(ls.content[0].text, /^\.gitignore\nskip\.txt\n/);
  assert.equal(ls.details.entryLimitReached, 2);
  const find = tools.createFindTool(cwd);
  const files = await find.execute("find", { pattern: "**/*.txt", limit: 1 });
  assert.equal(files.content[0].text, "src/note.txt");
  assert.equal(files.details?.resultLimitReached, undefined);
  const more = await find.execute("more", { path: "src", pattern: "*", limit: 1 });
  assert.equal(more.details.resultLimitReached, 1);
  const grep = tools.createGrepTool(cwd);
  const args = { pattern: "a.b", ignoreCase: true, literal: true, glob: "*.txt" };
  const hits = await grep.execute("grep", args);
  assert.equal(hits.content[0].text, "src/note.txt:2: A.B\nsrc/note.txt:4: a.b");
  const limited = await grep.execute("limited", { ...args, path: "src/note.txt", limit: 1, context: 1 });
  assert.match(limited.content[0].text, /^note.txt-1- before\nnote.txt:2: A.B\nnote.txt-3- a-b\n/);
  assert.equal(limited.details.matchLimitReached, 1);
  assert.equal((await grep.execute("empty", { pattern: "absent" })).content[0].text, "No matches found");
  await assert.rejects(grep.execute("bad", { pattern: "[" }), /rg exited/);
  await assert.rejects(find.execute("escape", { pattern: "*", path: ".." }), /Outside authorized workspace/);
});

test("grep context comes from rg and never calls legacy readFile", async t => {
  const cwd = await workspace(t);
  await fs.writeFile(join(cwd, "note"), "first\nneedle\nlast\n");
  const readFile = t.mock.fn(() => "unexpected");
  for (const operations of [{ isDirectory: () => true, readFile }, { isDirectory: async () => true }]) {
    const grep = tools.createGrepTool(cwd, { operations });
    const result = await grep.execute("context", { pattern: "needle", context: 1 });
    assert.equal(result.content[0].text, "note-1- first\nnote:2: needle\nnote-3- last");
  }
  assert.equal(readFile.mock.callCount(), 0);
});

test("abort during path lookup prevents spawn and takes priority over ENOENT", async t => {
  const cwd = await workspace(t);
  const spawn = t.mock.method(ChildProcess.prototype, "spawn");
  const first = new AbortController();
  const grep = tools.createGrepToolDefinition(cwd, { operations: {
    async isDirectory() {
      first.abort();
      throw Object.assign(new Error("missing"), { code: "ENOENT" });
    },
  } });
  await assert.rejects(grep.execute("g", { path: "a\u3000b", pattern: "x" }, first.signal), /Operation aborted/);
  const second = new AbortController();
  const find = tools.createFindToolDefinition(cwd);
  const stat = fs.stat;
  t.mock.method(fs, "stat", async path => {
    const result = await stat(path);
    second.abort();
    return result;
  });
  await assert.rejects(find.execute("f", { pattern: "*.txt" }, second.signal), /Operation aborted/);
  await assert.rejects(find.execute("pre", { pattern: "*" }, first.signal), /Operation aborted/);
  await delay(10);
  assert.equal(spawn.mock.callCount(), 0);
});

test("host find and ls operations can use a virtual workspace", async t => {
  const cwd = join(await workspace(t), "virtual");
  const exists = name => name === cwd;
  const find = tools.createFindTool(cwd, { operations: {
    exists,
    glob(pattern, dir, options) {
      assert.equal(pattern, "*.kt");
      assert.equal(dir, cwd);
      assert.equal(options.limit, 2);
      return [join(dir, "one.kt"), "two.kt"];
    },
  } });
  const result = await find.execute("f", { pattern: "*.kt", limit: 1 });
  assert.match(result.content[0].text, /^one.kt\n/);
  assert.equal(result.details.resultLimitReached, 1);
  const ls = tools.createLsTool(cwd, { operations: {
    exists, readdir: async () => ["z", "a"], stat: name => ({ isDirectory: () => name !== join(cwd, "z") }),
  } });
  assert.equal((await ls.execute("l", {})).content[0].text, "a/\nz");
});

test("custom exec decodes split UTF-8 and receives host settings and cancellation", { timeout: 5000 }, async t => {
  const cwd = await workspace(t);
  let received;
  const tool = tools.createBashTool(cwd, {
    commandPrefix: "prefix",
    spawnHook: spec => ({ ...spec, env: { ONLY: "set" } }),
    operations: {
      async exec(command, dir, { env, timeout, signal, onData }) {
        received = signal;
        assert.equal(dir, cwd);
        assert.deepEqual(env, { ONLY: "set" });
        if (command === "prefix\nstall") return new Promise(() => {});
        assert.equal(command, "prefix\nrun");
        assert.equal(timeout, 2);
        const data = Buffer.from("\u{1f331}");
        onData(data.subarray(0, 2));
        onData(data.subarray(2));
        return { exitCode: 0 };
      },
    },
  });
  const result = await tool.execute("exec", { command: "run", timeout: 2 });
  assert.equal(result.structuredContent.output, "\u{1f331}");
  await assert.rejects(tool.execute("slow", { command: "stall", timeout: 0.05 }), /timed out/);
  assert.equal(received.aborted, true);
});

const posix = { skip: process.platform === "win32", timeout: 10000 };

test("local bash requires host opt-in, filters env and reports nonzero exits", posix, async t => {
  const cwd = await workspace(t);
  await assert.rejects(tools.createBashTool(cwd).execute("denied", { command: "true" }), /trustedShell/);
  const key = "AUTODEV_TEST_API_KEY";
  const previous = process.env[key];
  process.env[key] = "should-not-leak";
  t.after(() => {
    if (previous === undefined) delete process.env[key];
    else process.env[key] = previous;
  });
  const tool = tools.createBashTool(cwd, {
    trustedShell: true,
    spawnHook(spec) {
      assert.equal(spec.env[key], undefined);
      return { ...spec, env: { ...spec.env, ALLOWED: "ok" } };
    },
  });
  const updates = [];
  const result = await tool.execute("local", {
    command: 'printf "%s" "$ALLOWED$AUTODEV_TEST_API_KEY"; printf "err" >&2; exit 7',
  }, undefined, update => updates.push(update));
  assert.equal(result.isError, true);
  assert.equal(result.structuredContent.exit_code, 7);
  assert.match(result.structuredContent.output, /^(okerr|errok)$/);
  assert.ok(updates.length);
  await assert.rejects(tool.execute("invalid", { command: "true", timeout: 0 }), /Invalid timeout/);
  const missing = tools.createBashTool(cwd, { trustedShell: true, shellPath: join(cwd, "absent") });
  await assert.rejects(missing.execute("launch", { command: "true" }), /ENOENT/);
});

test("large output is drained with bounded head and tail while updates suspend", posix, async t => {
  const tool = tools.createBashTool(await workspace(t), { trustedShell: true });
  const result = await tool.execute("large", {
    command: "printf 'start'; printf '%1200000s' x; printf 'end'",
  }, undefined, () => delay(10));
  assert.equal(result.details.truncation.totalBytes, 1200008);
  assert.equal(result.structuredContent.truncated, true);
  assert.match(result.structuredContent.output, /^start.*bytes omitted.*end$/s);
  assert.ok(Buffer.byteLength(result.structuredContent.output) < 1024 * 1024 + 100);
});

test("timeout and abort stop shell descendants, including during a pending update", posix, async t => {
  const cwd = await workspace(t);
  const tool = tools.createBashTool(cwd, { trustedShell: true });
  for (const name of ["timeout", "abort"]) {
    t.after(async () => {
      try {
        const pid = Number(await fs.readFile(join(cwd, name + ".pid"), "utf8"));
        if (Number.isInteger(pid) && pid > 0) process.kill(pid, "SIGKILL");
      } catch {}
    });
  }
  // Allow the side effect only after rejection, independent of timer delays under load.
  const command = name => "(while [ ! -e release ]; do sleep 0.01; done; touch survived) & " +
    `echo $! > ${name}.pid; printf ready; wait`;
  await assert.rejects(tool.execute("timeout", { command: command("timeout"), timeout: 0.1 }), /timed out/);
  const controller = new AbortController();
  await assert.rejects(tool.execute("abort", { command: command("abort") }, controller.signal, () => {
    controller.abort();
    return new Promise(() => {});
  }), /Operation aborted/);
  await fs.writeFile(join(cwd, "release"), "go");
  await delay(100);
  await assert.rejects(fs.stat(join(cwd, "survived")), { code: "ENOENT" });
  const result = await tool.execute("next", { command: "printf done" });
  assert.equal(result.structuredContent.output, "done");
});
