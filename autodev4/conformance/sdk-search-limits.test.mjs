import assert from "node:assert/strict";
import { mkdir, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createFindTool, createGrepTool, createLsTool } from "../coding-agent/js/process.mjs";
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

test("ls and find floor fractional limits and treat values below 1 as 1", async t => {
  const cwd = await workspace(t, "search-limits-");
  for (const name of ["a.txt", "b.txt", "c.txt"]) await writeFile(join(cwd, name), name);
  for (const limit of [0, -5, 0.5, 1.9]) {
    const listed = await createLsTool(cwd).execute("ls", { path: ".", limit });
    assert.equal(text(listed), "a.txt\n\n[1 entries limit reached. Use limit=2 for more]");
    assert.deepEqual(listed.details, { entryLimitReached: 1 });
    const found = await createFindTool(cwd).execute("find", { pattern: "*.txt", path: ".", limit });
    const [listing, notice] = text(found).split("\n\n");
    assert.equal(listing.split("\n").length, 1);
    assert.equal(notice, "[1 results limit reached. Use limit=2 for more, or refine pattern]");
    assert.deepEqual(found.details, { resultLimitReached: 1 });
  }
});

test("grep floors a fractional limit and accepts a huge context", async t => {
  const cwd = await workspace(t, "search-grep-");
  await writeFile(join(cwd, "exact-limit.txt"), ["match one", "x", "match two", "y"].join("\n"));
  const fractional = await createGrepTool(cwd).execute("grep", {
    pattern: "match", path: "exact-limit.txt", limit: 1.5,
  });
  assert.match(text(fractional), /\[1 matches limit reached\. Use limit=2 for more, or refine pattern\]/);
  await writeFile(join(cwd, "huge-context.txt"), "before\nneedle\nafter");
  const huge = await createGrepTool(cwd).execute("grep", {
    pattern: "needle", path: "huge-context.txt", context: 1e30,
  });
  assert.equal(text(huge), ["huge-context.txt-1- before", "huge-context.txt:2: needle", "huge-context.txt-3- after"].join("\n"));
});

test("find rejects an unclosed glob instead of returning no matches", async t => {
  const cwd = await workspace(t, "search-glob-");
  await writeFile(join(cwd, "a.txt"), "a");
  await assert.rejects(
    createFindTool(cwd).execute("find", { pattern: "[", path: "." }),
    /error parsing glob|fd exited with code 1|fd error/i,
  );
});

test("grep keeps counting matches past the byte cap", async t => {
  const cwd = await workspace(t, "search-byte-grep-");
  const line = `match ${"x".repeat(400)}`;
  await writeFile(join(cwd, "byte-cap.txt"), Array.from({ length: 200 }, () => line).join("\n"));
  const result = await createGrepTool(cwd).execute("grep", {
    pattern: "match", path: "byte-cap.txt", limit: 150,
  });
  const output = text(result);
  assert.match(output, /150 matches limit reached/);
  assert.match(output, /50\.0KB limit reached/);
  assert.equal(result.details.matchLimitReached, 150);
  assert.equal(result.details.truncation.totalLines, 150);
});

test("find reports full output totals past the byte cap", async t => {
  const cwd = await workspace(t, "search-byte-find-");
  const names = Array.from({ length: 300 }, (_, i) => `${String(i).padStart(3, "0")}${"x".repeat(193)}.txt`);
  for (const name of names) await writeFile(join(cwd, name), "");
  const result = await createFindTool(cwd).execute("find", { pattern: "*.txt", path: "." });
  const expected = truncateHead(names.join("\n"), { maxLines: Number.MAX_SAFE_INTEGER });
  assert.deepEqual(result.details.truncation, expected);
  assert.equal(result.details.resultLimitReached, undefined);
  assert.match(text(result), /\n\n\[50\.0KB limit reached\]$/);
});

test("custom find glob asks for one result past the limit and omits the local hint", async t => {
  const cwd = await workspace(t, "search-custom-");
  const requested = [];
  const createTool = results => createFindTool(cwd, {
    operations: {
      exists: () => true,
      glob: (_pattern, _dir, options) => {
        requested.push(options.limit);
        return results.slice(0, options.limit);
      },
    },
  });
  const exact = await createTool(["a.txt", "b.txt"]).execute("exact", { pattern: "*.txt", limit: 2 });
  assert.equal(text(exact), "a.txt\nb.txt");
  const over = await createTool(["a.txt", "b.txt", "c.txt"]).execute("over", { pattern: "*.txt", limit: 0 });
  assert.equal(text(over), "a.txt\n\n[1 results limit reached]");
  assert.deepEqual(over.details, { resultLimitReached: 1 });
  assert.deepEqual(requested, [3, 2]);
});

test("custom ls find and grep ask nothing when aborted right after the call", async t => {
  const cwd = await workspace(t, "search-abort-");
  const asked = [];
  const check = path => {
    asked.push(path);
    return true;
  };
  const operations = {
    exists: check,
    isDirectory: check,
    stat: path => {
      check(path);
      return { isDirectory: () => true };
    },
    readdir: path => {
      check(path);
      return [];
    },
    glob: () => [],
  };
  const runs = [
    signal => createLsTool(cwd, { operations }).execute("ls", { path: "." }, signal),
    signal => createFindTool(cwd, { operations }).execute("find", { pattern: "*.txt", path: "." }, signal),
    signal => createGrepTool(cwd, { operations: { isDirectory: check } }).execute("grep", { pattern: "needle", path: "." }, signal),
  ];
  for (const run of runs) {
    const controller = new AbortController();
    const running = run(controller.signal);
    controller.abort();
    await assert.rejects(running, /aborted/i);
  }
  assert.deepEqual(asked, []);
});
