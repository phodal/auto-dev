import assert from "node:assert/strict";
import { chmod, mkdir, mkdtemp, readdir, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { computeEditDiff, computeEditsDiff } from "../coding-agent/js/edit-diff.mjs";
import { createEditTool } from "../coding-agent/js/files.mjs";

const workspaceRoot = fileURLToPath(new URL("../../build/", import.meta.url));
const edits = [{ oldText: "hello", newText: "world" }];

async function workspace(t) {
  await mkdir(workspaceRoot, { recursive: true });
  const cwd = await mkdtemp(join(workspaceRoot, "sdk-edit-preview-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function editError(cwd, path, next = edits) {
  try {
    await createEditTool(cwd).execute("preview-compare", { path, edits: next });
    return undefined;
  } catch (error) {
    return String(error?.message ?? error);
  }
}

async function leftoverTemps(dir) {
  return (await readdir(dir)).filter(name => name.startsWith(".autodev-"));
}

test("preview reports ENOENT for a missing file and does not create it", async t => {
  const cwd = await workspace(t);
  const missing = join(cwd, "missing-preview.txt");
  assert.deepEqual(await computeEditsDiff(missing, edits, cwd), {
    error: `Could not edit file: ${missing}. Error code: ENOENT.`,
  });
  await assert.rejects(readFile(missing), { code: "ENOENT" });
});

test("preview reports EACCES for an unreadable file and leaves it unchanged", async t => {
  const cwd = await workspace(t);
  const target = join(cwd, "unreadable-preview.txt");
  await writeFile(target, "hello\n");
  await chmod(target, 0o222);
  t.after(() => chmod(target, 0o644).catch(() => {}));
  assert.deepEqual(await computeEditsDiff(target, edits, cwd), {
    error: `Could not edit file: ${target}. Error code: EACCES.`,
  });
  await chmod(target, 0o644);
  assert.equal(await readFile(target, "utf-8"), "hello\n");
});

test("preview of a folder returns an error and does not touch a sibling file", async t => {
  const cwd = await workspace(t);
  const folder = join(cwd, "folder-preview");
  const sibling = join(cwd, "sibling.txt");
  await mkdir(folder);
  await writeFile(sibling, "before: sibling");
  const result = await computeEditsDiff(folder, edits, cwd);
  assert.equal(typeof result.error, "string");
  assert.equal(await readFile(sibling, "utf-8"), "before: sibling");
});

test("preview returns a diff for a readable file without writing or requiring write access", async t => {
  const cwd = await workspace(t);
  const target = join(cwd, "notes.txt");
  await writeFile(target, "hello\n");
  await chmod(target, 0o444);
  t.after(() => chmod(target, 0o644).catch(() => {}));
  const result = await computeEditsDiff("notes.txt", edits, cwd);
  assert.equal(result.error, undefined);
  assert.match(result.diff, /hello/);
  assert.match(result.diff, /world/);
  assert.equal(result.firstChangedLine, 1);
  assert.equal(await readFile(target, "utf-8"), "hello\n");
  const single = await computeEditDiff("notes.txt", "hello", "world", cwd);
  assert.equal(single.diff, result.diff);
  assert.match(await editError(cwd, "notes.txt"), /Could not edit file: notes\.txt\. Error code: EACCES\./);
  assert.equal(await readFile(target, "utf-8"), "hello\n");
});

test("preview keeps the workspace boundary and does not apply edits", async t => {
  const cwd = await workspace(t);
  const outside = await mkdtemp(join(workspaceRoot, "sdk-edit-preview-out-"));
  t.after(() => rm(outside, { recursive: true, force: true }));
  const target = join(outside, "secret.txt");
  await writeFile(target, "hello\n");
  const result = await computeEditsDiff(target, edits, cwd);
  assert.match(result.error, /Outside authorized workspace/);
  assert.equal(result.error.includes("hello"), false);
  assert.equal(await readFile(target, "utf-8"), "hello\n");
  assert.match(await editError(cwd, target), /Outside authorized workspace/);
});

test("preview rejects a symlink to outside and leaves the target unchanged", async t => {
  const cwd = await workspace(t);
  const outside = await mkdtemp(join(workspaceRoot, "sdk-edit-preview-link-"));
  t.after(() => rm(outside, { recursive: true, force: true }));
  const target = join(outside, "secret.txt");
  await writeFile(target, "hello\n");
  await symlink(target, join(cwd, "escape-link.txt"));
  const result = await computeEditsDiff("escape-link.txt", edits, cwd);
  assert.match(result.error, /Outside authorized workspace/);
  assert.equal(result.error.includes("hello"), false);
  assert.equal(await readFile(target, "utf-8"), "hello\n");
});

test("preview stops on a dangling link named as written and matches edit", async t => {
  const cwd = await workspace(t);
  const written = "dangle\u00A0x.txt";
  const sibling = "dangle x.txt";
  await symlink("missing-target", join(cwd, written));
  await writeFile(join(cwd, sibling), "hello\n");
  const result = await computeEditsDiff(written, edits, cwd);
  assert.equal(result.error, `Could not edit file: ${written}. Error code: ENOENT.`);
  assert.equal(await editError(cwd, written), result.error);
  assert.equal(await readFile(join(cwd, sibling), "utf-8"), "hello\n");
  assert.deepEqual(await leftoverTemps(cwd), []);
});

test("preview falls back to an existing plain-space spelling", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "plain notes.txt"), "hello\n");
  const result = await computeEditsDiff("plain\u00A0notes.txt", edits, cwd);
  assert.equal(result.error, undefined);
  assert.match(result.diff, /world/);
  assert.equal(await readFile(join(cwd, "plain notes.txt"), "utf-8"), "hello\n");
});

test("preview rejects NUL and invalid UTF-8 the same way as edit", async t => {
  const cwd = await workspace(t);
  const binary = join(cwd, "bin.dat");
  const bad = join(cwd, "badutf.txt");
  await writeFile(binary, Buffer.from("hello\0world"));
  await writeFile(bad, Buffer.from([0x68, 0x69, 0xff, 0x0a]));
  const previewBin = await computeEditsDiff("bin.dat", edits, cwd);
  const previewUtf = await computeEditsDiff("badutf.txt", [{ oldText: "hi", newText: "HI" }], cwd);
  assert.equal(previewBin.error, "Cannot edit binary file: bin.dat");
  assert.match(previewUtf.error, /encoded data was not valid/);
  assert.equal(await editError(cwd, "bin.dat"), previewBin.error);
  assert.equal(await editError(cwd, "badutf.txt", [{ oldText: "hi", newText: "HI" }]), previewUtf.error);
  assert.deepEqual(await readFile(binary), Buffer.from("hello\0world"));
  assert.deepEqual(await readFile(bad), Buffer.from([0x68, 0x69, 0xff, 0x0a]));
  assert.deepEqual(await leftoverTemps(cwd), []);
});
