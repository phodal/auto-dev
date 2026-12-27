import assert from "node:assert/strict";
import { mkdir, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createFindTool, createGrepTool } from "../coding-agent/js/process.mjs";
import { truncateHead } from "../coding-agent/js/truncate.mjs";

const workspaceRoot = fileURLToPath(new URL("../../build/", import.meta.url));

function text(result) {
  return result.content[0].text;
}

async function workspace(t, prefix) {
  const cwd = join(workspaceRoot, prefix + process.pid + "-" + Math.random().toString(16).slice(2));
  await mkdir(cwd, { recursive: true });
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

test("grep keeps trailing context after the match limit when context is huge", async t => {
  const cwd = await workspace(t, "search-bounds-tail-");
  await writeFile(join(cwd, "huge-limit.txt"), ["a", "needle", "b", "needle2", "c", "tail"].join("\n"));
  const result = await createGrepTool(cwd).execute("g", {
    pattern: "needle", path: "huge-limit.txt", limit: 1, context: 1e30,
  });
  assert.equal(text(result), [
    "huge-limit.txt-1- a",
    "huge-limit.txt:2: needle",
    "huge-limit.txt-3- b",
    "huge-limit.txt-4- needle2",
    "huge-limit.txt-5- c",
    "huge-limit.txt-6- tail",
    "",
    "[1 matches limit reached. Use limit=2 for more, or refine pattern]",
  ].join("\n"));
  assert.equal(result.details.matchLimitReached, 1);
});

test("grep reports every context row after the byte cap", async t => {
  const cwd = await workspace(t, "search-bounds-wide-");
  const many = Array.from({ length: 180 }, (_, i) => "line-" + String(i).padStart(3, "0") + "-" + "y".repeat(400));
  many[0] = "needle " + "y".repeat(400);
  await writeFile(join(cwd, "wide-context.txt"), many.join("\n"));
  const result = await createGrepTool(cwd).execute("g", {
    pattern: "needle", path: "wide-context.txt", context: 1e30, limit: 100,
  });
  assert.equal(result.details.truncation.totalLines, 180);
  assert.ok(result.details.truncation.outputLines < 180);
  assert.match(text(result), /50\.0KB limit reached/);
});

test("grep keeps counting matches past the byte cap", async t => {
  const cwd = await workspace(t, "search-bounds-grep-");
  const line = `match ${"x".repeat(400)}`;
  await writeFile(join(cwd, "byte-cap.txt"), Array.from({ length: 200 }, () => line).join("\n"));
  const result = await createGrepTool(cwd).execute("grep", {
    pattern: "match", path: "byte-cap.txt", limit: 150,
  });
  assert.match(text(result), /150 matches limit reached/);
  assert.match(text(result), /50\.0KB limit reached/);
  assert.equal(result.details.matchLimitReached, 150);
  assert.equal(result.details.truncation.totalLines, 150);
});

test("find reports full output totals past the byte cap", async t => {
  const cwd = await workspace(t, "search-bounds-find-");
  const names = Array.from({ length: 300 }, (_, i) => `${String(i).padStart(3, "0")}${"x".repeat(193)}.txt`);
  for (const name of names) await writeFile(join(cwd, name), "");
  const result = await createFindTool(cwd).execute("find", { pattern: "*.txt", path: "." });
  const expected = truncateHead(names.join("\n"), { maxLines: Number.MAX_SAFE_INTEGER });
  assert.deepEqual(result.details.truncation, expected);
  assert.equal(result.details.resultLimitReached, undefined);
  assert.match(text(result), /\n\n\[50\.0KB limit reached\]$/);
});

test("search rejects when aborted before lookup", async t => {
  const cwd = await workspace(t, "search-bounds-abort-");
  await writeFile(join(cwd, "needles.txt"), "needle\n");
  const controller = new AbortController();
  controller.abort();
  await assert.rejects(
    createGrepTool(cwd).execute("g", { pattern: "needle", path: "needles.txt" }, controller.signal),
    /aborted/i,
  );
});
