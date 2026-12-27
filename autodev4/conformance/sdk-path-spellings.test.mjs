import assert from "node:assert/strict";
import { mkdir, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createEditTool, createReadTool, createWriteTool } from "../coding-agent/js/files.mjs";
import { readCandidates } from "../coding-agent/js/path-utils.mjs";

const workspaceRoot = fileURLToPath(new URL("../../build/", import.meta.url));

async function workspace(t) {
  const cwd = join(workspaceRoot, "path-spellings-" + process.pid + "-" + Math.random().toString(16).slice(2));
  await mkdir(cwd, { recursive: true });
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function textOf(result) {
  return (result.content ?? []).filter(block => block.type === "text").map(block => block.text).join("\n");
}

test("file URL candidates keep encoded percent, tab, hash and backslash in the name", async t => {
  const cwd = await workspace(t);
  const names = ["Q%20A\u3000B.md", "Q\\A\u3000B.md", "Q\tA\u3000B.md", "Q#A\u3000B.md", "100%\u3000done.md"];
  for (const name of names) {
    const url = pathToFileURL(join(cwd, name)).href;
    const places = readCandidates(url, cwd).map(candidate => candidate.absolutePath);
    assert.equal(places[0], join(cwd, name));
    assert.ok(places.includes(join(cwd, name.replace("\u3000", " "))), name);
    assert.equal(places.some(place => place.includes("Q A") || place.endsWith("QA\u3000B.md")), false);
  }
  const plain = pathToFileURL(join(cwd, "100%.md")).href;
  assert.deepEqual(readCandidates(plain, cwd).map(candidate => candidate.absolutePath), [join(cwd, "100%.md")]);
});

test("edit through a file URL changes only the plain-space spelling of reserved names", async t => {
  const cwd = await workspace(t);
  const edit = createEditTool(cwd);
  const cases = [
    ["Q%20A\u3000B.md", "Q A\u3000B.md"],
    ["Q\\A\u3000B.md", "Q/A\u3000B.md"],
    ["Q\tA\u3000B.md", "QA\u3000B.md"],
    ["Q#A\u3000B.md", "Q/A\u3000B.md"],
  ];
  for (const [given, wrong] of cases) {
    const expected = join(cwd, given.replace("\u3000", " "));
    const sibling = join(cwd, wrong);
    await mkdir(join(sibling, ".."), { recursive: true });
    await writeFile(expected, "before");
    await writeFile(sibling, "before");
    await edit.execute("x", {
      path: pathToFileURL(join(cwd, given)).href,
      edits: [{ oldText: "before", newText: "after" }],
    });
    assert.equal(await readFile(expected, "utf8"), "after");
    assert.equal(await readFile(sibling, "utf8"), "before");
  }
});

test("file URL with a literal percent edits the named file", async t => {
  const cwd = await workspace(t);
  const name = "100%.md";
  await writeFile(join(cwd, name), "before");
  await createEditTool(cwd).execute("x", {
    path: pathToFileURL(join(cwd, name)).href,
    edits: [{ oldText: "before", newText: "after" }],
  });
  assert.equal(await readFile(join(cwd, name), "utf8"), "after");
});

test("read finds a macOS screenshot spelling from a file URL typed with a plain space", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "10\u202FAM.txt"), "needle");
  const result = await createReadTool(cwd).execute("x", {
    path: pathToFileURL(join(cwd, "10 AM.txt")).href,
  });
  assert.equal(textOf(result), "needle");
});

test("edit stops on a dangling link named as written and leaves the sibling spelling", async t => {
  const cwd = await workspace(t);
  const written = "my 10.00 AM.md";
  const sibling = "my 10.00\u202FAM.md";
  await writeFile(join(cwd, sibling), "before: sibling");
  await symlink("missing", join(cwd, written));
  await assert.rejects(
    createEditTool(cwd).execute("x", {
      path: written,
      edits: [{ oldText: "before", newText: "after" }],
    }),
    error => String(error).includes("Could not edit file: " + written + "."),
  );
  assert.equal(await readFile(join(cwd, sibling), "utf8"), "before: sibling");
});

test("custom edit probe reports the spelling that failed, not a miss", async t => {
  const cwd = await workspace(t);
  const edit = createEditTool(cwd, {
    operations: {
      access: async path => {
        throw path === join(cwd, "meeting\u3000notes.md")
          ? Object.assign(new Error("missing"), { code: "ENOENT" })
          : Object.assign(new Error("disk offline"), { code: "EIO" });
      },
      readFile: async () => Buffer.from(""),
      writeFile: async () => {},
    },
  });
  await assert.rejects(
    edit.execute("x", {
      path: "meeting\u3000notes.md",
      edits: [{ oldText: "a", newText: "b" }],
    }),
    /Could not edit file: meeting notes\.md\. Error code: EIO\./,
  );
});

test("read asks nothing when aborted right after a single-spelling call", async t => {
  const cwd = await workspace(t);
  const asked = [];
  const read = createReadTool(cwd, {
    operations: {
      access: async path => {
        asked.push(path);
      },
      readFile: async () => Buffer.from("secret"),
    },
  });
  const controller = new AbortController();
  const running = read.execute("x", { path: "file.md" }, controller.signal);
  controller.abort();
  await assert.rejects(running, /aborted/i);
  assert.deepEqual(asked, []);
});

test("write keeps a Unicode-space name and does not follow a dangling link", async t => {
  const cwd = await workspace(t);
  await createWriteTool(cwd).execute("x", { path: "my\u00A0notes.md", content: "written" });
  assert.equal(await readFile(join(cwd, "my\u00A0notes.md"), "utf8"), "written");
  await symlink("missing-target", join(cwd, "dangling.md"));
  await assert.rejects(createWriteTool(cwd).execute("x", { path: "dangling.md", content: "nope" }));
});

test("file URL and symlink outside the factory cwd stay rejected", async t => {
  const cwd = await workspace(t);
  const outside = join(workspaceRoot, "path-spellings-outside-" + process.pid);
  await mkdir(outside, { recursive: true });
  t.after(() => rm(outside, { recursive: true, force: true }));
  await writeFile(join(outside, "secret.md"), "secret");
  await symlink(join(outside, "secret.md"), join(cwd, "escape.md"));
  const read = createReadTool(cwd);
  await assert.rejects(read.execute("x", { path: pathToFileURL(join(outside, "secret.md")).href }));
  await assert.rejects(read.execute("x", { path: "escape.md" }));
  await assert.rejects(read.execute("x", { path: join(outside, "secret.md") }));
});
