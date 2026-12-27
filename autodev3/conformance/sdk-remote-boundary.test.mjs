import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createEditTool, createReadTool, createWriteTool } from "../coding-agent/js/files.mjs";
import { createBashTool, createFindTool, createGrepTool, createLsTool } from "../coding-agent/js/process.mjs";
import { readCandidates } from "../coding-agent/js/path-utils.mjs";
import { nodePaths } from "../coding-agent/js/paths.mjs";

const workspaceRoot = fileURLToPath(new URL("../../build/", import.meta.url));

async function workspace(t) {
  await mkdir(workspaceRoot, { recursive: true });
  const cwd = await mkdtemp(join(workspaceRoot, "sdk-remote-boundary-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function textOf(result) {
  return (result.content ?? []).filter(block => block.type === "text").map(block => block.text).join("\n");
}

function missing(path) {
  throw Object.assign(new Error("missing " + path), { code: "ENOENT" });
}

test("built-in workspace rejects escape, ctx.cwd injection and outside file URLs", async t => {
  const cwd = await workspace(t);
  const outside = await mkdtemp(join(workspaceRoot, "sdk-remote-outside-"));
  t.after(() => rm(outside, { recursive: true, force: true }));
  await writeFile(join(cwd, "notes.txt"), "hello\n");
  await writeFile(join(outside, "secret.txt"), "TOPSECRET\n");
  await symlink(join(outside, "secret.txt"), join(cwd, "escape.md"));
  const read = createReadTool(cwd);
  await assert.rejects(read.execute("rel", { path: "../" + outside.split("/").pop() + "/secret.txt" }));
  await assert.rejects(read.execute("abs", { path: join(outside, "secret.txt") }));
  await assert.rejects(read.execute("link", { path: "escape.md" }));
  await assert.rejects(read.execute("ctx", { path: "secret.txt" }, undefined, undefined, { cwd: outside }));
  await assert.rejects(read.execute("url", { path: pathToFileURL(join(outside, "secret.txt")).href }));
  assert.equal(textOf(await read.execute("in", { path: "notes.txt" })), "hello\n");
});

test("explicit remote read operations can use /fake without a local directory", async t => {
  await workspace(t);
  const files = new Map([["/fake/notes.txt", "remote-hello\n"], ["/fake/my notes.md", "plain\n"]]);
  const asked = [];
  const read = createReadTool("/fake", {
    operations: {
      async access(path) {
        asked.push(path);
        if (!files.has(path)) missing(path);
      },
      async readFile(path) {
        if (!files.has(path)) missing(path);
        return Buffer.from(files.get(path));
      },
    },
  });
  assert.equal(textOf(await read.execute("r", { path: "notes.txt" })), "remote-hello\n");
  assert.equal(textOf(await read.execute("s", { path: "my\u00A0notes.md" })), "plain\n");
  assert.deepEqual(asked, ["/fake/notes.txt", "/fake/my\u00A0notes.md", "/fake/my notes.md"]);
  assert.equal(existsSync("/fake/notes.txt"), false);
});

test("explicit remote edit and write operations stay on the adapter", async t => {
  await workspace(t);
  let body = "before";
  const writes = [];
  const edit = createEditTool("/fake", {
    operations: {
      async access(path) { if (path !== "/fake/notes.md") missing(path); },
      async readFile() { return Buffer.from(body); },
      async writeFile(path, content) { writes.push(path); body = content; },
    },
  });
  await edit.execute("e", { path: "notes.md", edits: [{ oldText: "before", newText: "after" }] });
  assert.equal(body, "after");
  assert.deepEqual(writes, ["/fake/notes.md"]);

  const created = [];
  const write = createWriteTool("/fake", {
    operations: {
      async mkdir(dir) { created.push(["mkdir", dir]); },
      async writeFile(path, content) { created.push(["writeFile", path, content]); },
    },
  });
  await write.execute("w", { path: "new.txt", content: "created" });
  assert.deepEqual(created, [["mkdir", "/fake"], ["writeFile", "/fake/new.txt", "created"]]);
  assert.equal(existsSync("/fake/new.txt"), false);
});

test("explicit remote ls, find and bash operations accept a virtual cwd", async t => {
  await workspace(t);
  const ls = createLsTool("/fake", {
    operations: {
      exists: path => path === "/fake" || path === "/fake/a.txt",
      stat: path => ({ isDirectory: () => path === "/fake" }),
      readdir: () => ["a.txt"],
    },
  });
  assert.match(textOf(await ls.execute("ls", { path: "." })), /a\.txt/);

  const find = createFindTool("/fake", {
    operations: {
      exists: path => path === "/fake",
      glob: () => ["hit.txt"],
    },
  });
  assert.match(textOf(await find.execute("find", { pattern: "*.txt" })), /hit\.txt/);

  const bash = createBashTool("/fake", {
    operations: {
      async exec(command, cwd, { onData }) {
        onData(Buffer.from(cwd + ":" + command));
        return { exitCode: 0 };
      },
    },
  });
  assert.match(textOf(await bash.execute("bash", { command: "pwd" })), /\/fake:pwd/);
});

test("custom grep isDirectory stays on the local workspace grant", async t => {
  const cwd = await workspace(t);
  const outside = await mkdtemp(join(workspaceRoot, "sdk-remote-grep-"));
  t.after(() => rm(outside, { recursive: true, force: true }));
  await writeFile(join(outside, "secret.txt"), "TOPSECRET\n");
  const grep = createGrepTool(cwd, { operations: { isDirectory: () => true } });
  await assert.rejects(grep.execute("g", { pattern: "TOPSECRET", path: outside }));
});

test("custom read-streaming paths outside the factory cwd stay on operations", async t => {
  const cwd = await workspace(t);
  const asked = [];
  const target = join(cwd, "..", "sdk-remote-stream-missing", "file.txt");
  const read = createReadTool(cwd, {
    operations: {
      async access(path) { asked.push(path); },
      async readFile() { return Buffer.from("one\ntwo\nthree\nfour"); },
    },
  });
  const result = await read.execute("stream", { path: target, offset: 2, limit: 1 });
  assert.match(textOf(result), /^two\n/);
  assert.deepEqual(asked, [target]);
});

test("file URL parsers keep reserved names and agree across path helpers", async t => {
  const cwd = await workspace(t);
  const name = "Q%20A\u3000B.md";
  await writeFile(join(cwd, name), "encoded\n");
  const url = pathToFileURL(join(cwd, name)).href;
  const utilPlaces = readCandidates(url, cwd).map(candidate => candidate.absolutePath);
  const jsPlaces = nodePaths.readCandidates(url, cwd).map(candidate => candidate.absolutePath);
  assert.equal(utilPlaces[0], join(cwd, name));
  assert.deepEqual(jsPlaces, utilPlaces);
  assert.equal(utilPlaces.some(place => place.endsWith("Q A\u3000B.md")), false);
  const drives = readCandidates("file:///C:/notes/10%20AM.txt", cwd).map(candidate => candidate.spelling);
  assert.deepEqual(drives.slice(0, 2), ["file:///C:/notes/10%20AM.txt", "file:///C:/notes/10%E2%80%AFAM.txt"]);
  assert.equal(textOf(await createReadTool(cwd).execute("url", { path: url })), "encoded\n");
});
