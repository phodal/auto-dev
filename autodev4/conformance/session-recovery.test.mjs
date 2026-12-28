import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { SessionManager, findMostRecentSession, loadEntriesFromFile, parseSessionEntries } from "../coding-agent/js/session.mjs";

const logs = fileURLToPath(new URL("../../build/pi-logs/", import.meta.url));
const user = content => ({ role: "user", content, timestamp: 1 });
const root = { type: "message", id: "a", parentId: null, message: user("before") };

function journal(t) {
  mkdirSync(logs, { recursive: true });
  const dir = mkdtempSync(join(logs, "session-json-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const path = join(dir, "journal.jsonl");
  const header = { type: "session", id: "s", version: 3, cwd: dir };
  return { dir, path, header };
}

test("append and reopen use the last valid parent across a corrupt tail", async t => {
  const { dir, path, header } = journal(t);
  const valid = { type: "custom", id: "b", parentId: "a", customType: "state", data: ["oops", "\u0000", false] };
  const bad = '{"type":"custom","id":"bad","parentId":"b","customType":"state","data":oops}';
  const records = [header, root, valid];
  const original = [...records.map(record => JSON.stringify(record)), bad].join("\n");
  writeFileSync(path, original);

  assert.deepEqual(parseSessionEntries(original), records);
  assert.equal(findMostRecentSession(dir, dir), path);
  assert.equal((await SessionManager.list(dir, dir))[0].messageCount, 1);
  assert.equal(readFileSync(path, "utf8"), original);

  const session = SessionManager.open(path, dir);
  assert.equal(session.getLeafId(), valid.id);
  const next = session.appendMessage(user("after"));
  const persisted = readFileSync(path, "utf8");
  assert.ok(persisted.startsWith(original + "\n"));
  const appended = JSON.parse(persisted.slice(original.length));
  assert.equal(appended.parentId, valid.id);
  assert.deepEqual(loadEntriesFromFile(path), [...records, appended]);
  const reopened = SessionManager.open(path, dir);
  assert.deepEqual(reopened.getBranch().map(entry => entry.id), ["a", "b", next]);
  assert.deepEqual(reopened.buildSessionContext().messages, [root.message, user("after")]);
  assert.equal(readFileSync(path, "utf8"), persisted);
});

test("discovery, listing and open ignore malformed records across read buffers", async t => {
  const { dir, path, header } = journal(t);
  const badHeader = '{"type":"session","id":"wrong","version":oops}';
  const badMessage = JSON.stringify({ ...root, message: user("x".repeat(1024 * 1024)) })
    .slice(0, -1) + ',"extra":[{"v":00}]}';
  const original = [badHeader, JSON.stringify(header), badMessage, JSON.stringify(root), ""].join("\r\n");
  writeFileSync(path, original);
  assert.equal(findMostRecentSession(dir, dir), path);
  const [info] = await SessionManager.list(dir, dir);
  assert.equal(info.id, header.id);
  assert.equal(info.messageCount, 1);
  assert.deepEqual(SessionManager.open(path, dir).getEntries(), [root]);
  assert.equal(readFileSync(path, "utf8"), original);
});

test("invalid headers and ambiguous parents never trigger a destructive migration", t => {
  const { dir, path, header } = journal(t);
  for (const lines of [
    ['{"type":"session","id":"s","version":oops}'],
    ["{}", JSON.stringify(header)],
    [JSON.stringify(header), JSON.stringify(root), "{}", "42"],
    [JSON.stringify({ ...header, version: 2 }), JSON.stringify({ ...root, parentId: "missing" })],
  ]) {
    const original = lines.join("\n") + "\n";
    writeFileSync(path, original);
    assert.throws(() => SessionManager.open(path, dir));
    assert.equal(readFileSync(path, "utf8"), original);
  }
});

test("old logs migrate once and keep compaction offsets after malformed lines", t => {
  const { dir, path } = journal(t);
  const original = [
    '{"type":"session","id":"legacy"}',
    '{"type":"message","message":{"role":"hookMessage","content":"saved"}}',
    '{"type":"custom","data":oops}',
    '{"type":"compaction","firstKeptEntryIndex":1,"summary":"brief"}',
  ].join("\n");
  writeFileSync(path, original);
  const session = SessionManager.open(path, dir);
  const [hook, summary] = session.getBranch();
  assert.equal(hook.message.role, "custom");
  assert.equal(summary.firstKeptEntryId, hook.id);
  assert.equal(summary.parentId, hook.id);
  const migrated = readFileSync(path, "utf8");
  assert.deepEqual(SessionManager.open(path, dir).getBranch(), [hook, summary]);
  assert.equal(readFileSync(path, "utf8"), migrated);
});
