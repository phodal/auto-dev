// Independent verifier for this small fixture. Never call AutoDev or run project code here.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { checkReport, sha } from "./report.mjs";
import { lstatSync, readFileSync, realpathSync } from "node:fs";
import { basename, join } from "node:path";
import { DatabaseSync } from "node:sqlite";

const canonical = value => Array.isArray(value) ? value.map(canonical) : value && typeof value === "object"
  ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value;
const digest = value => sha(JSON.stringify(canonical(value)));
const size32 = s => { const b = Buffer.alloc(4); b.writeInt32BE(Buffer.byteLength(s)); return b; };
const size64 = n => { const b = Buffer.alloc(8); b.writeBigInt64BE(BigInt(n)); return b; };
const read = file => JSON.parse(readFileSync(file, "utf8"));
const session = "example";

// Derive the first version from Git blobs and the second from actual files, including untracked input.
function capture(repo, baseline) {
  const git = (...args) => execFileSync("git", ["--no-optional-locks", "-c", "core.fsmonitor=false", "-C", repo, ...args], {
    env: { PATH: process.env.PATH, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" },
  });
  const commit = git("rev-parse", "--verify", "HEAD^{commit}").toString().trim();
  const names = output => output.toString().split("\0").filter(Boolean).sort();
  const tracked = names(git("ls-tree", "-rz", "--name-only", commit));
  assert.deepEqual(tracked, ["README.md", "empty.mjs", "sum.check.mjs", "sum.mjs"]);
  const paths = baseline ? tracked : names(git("ls-files", "-z", "--cached", "--others", "--exclude-standard"));
  const h = createHash("sha256"), changed = [];
  const segment = value => h.update(size32(value)).update(value);
  segment("autodev-artifact-v1");
  segment(commit);
  for (const name of paths) {
    assert.ok(tracked.includes(name) || name === "hold.mjs", `额外的输入文件 ${name}`);
    const path = join(repo, name), stat = lstatSync(path);
    assert.ok(stat.isFile() && !(stat.mode & 0o111), name);
    const blob = tracked.includes(name) ? git("cat-file", "blob", `${commit}:${name}`) : null;
    const bytes = baseline ? blob : readFileSync(path);
    if (!blob?.equals(bytes)) changed.push(name);
    segment(name);
    segment("100644");
    h.update(size64(bytes.length)).update(bytes);
  }
  return { commit, sha256: h.digest("hex"), files: paths.length, changed };
}

// Replay the saved HTTP response against the append-only journal, independent of the gateway.
function verifyReplay(db, { beforeId, selectionId, afterId, replayed, snapshot, selectionOnly, delta }) {
  const rows = db.prepare("SELECT seq,payload FROM journal WHERE session_id=? ORDER BY seq").all(session);
  const current = db.prepare("SELECT leaf_id,seq FROM sessions WHERE session_id=?").get(session);
  assert.equal(beforeId, `${snapshot.seq}:${snapshot.revision}`);
  assert.equal(afterId, `${delta.seq}:${delta.revision}`);
  assert.ok(snapshot.seq > 0 && snapshot.seq < delta.seq && delta.seq === rows.length);
  assert.ok(snapshot.revision < selectionOnly.revision && selectionOnly.revision < delta.revision && delta.revision <= current.seq);
  assert.equal(selectionId, `${snapshot.seq}:${selectionOnly.revision}`);
  assert.equal(selectionOnly.seq, snapshot.seq);
  assert.deepEqual(selectionOnly.ops, [{ sessionId: session, type: "selection", seq: snapshot.seq,
    revision: selectionOnly.revision, leafId: null }]);
  assert.deepEqual(snapshot.entries, rows.slice(0, snapshot.seq).map(row => JSON.parse(row.payload)));
  assert.equal(replayed, rows.length - snapshot.seq);
  assert.deepEqual(delta.ops.slice(0, -1), rows.slice(snapshot.seq).map(row => ({
    sessionId: session, seq: row.seq, entry: JSON.parse(row.payload),
  })));
  assert.deepEqual(delta.ops.at(-1), { sessionId: session, type: "selection", seq: delta.seq,
    revision: delta.revision, leafId: current.leaf_id });
}

function verify(dir, db) {
  const name = basename(dir);
  assert.ok(["normal", "fail", "crash", "cancel", "reconnect"].includes(name));
  const crash = name === "crash", cancel = name === "cancel";
  const repo = join(dir, "repo"), file = path => read(join(dir, path));
  const before = file("before.json"), s = file("evidence.json"), repair = file("repair.json");
  const original = capture(repo, true), current = capture(repo, false);
  const processes = file("processes.json");
  const expectedProcesses = ["initial.json", "git-init.log", "git-add.log", "git-commit.log", "before.json",
    "after-edit.json", "retry.log", "evidence.json"];
  if (name === "normal" || name === "reconnect") expectedProcesses.push("normal.log");
  if (name === "fail") expectedProcesses.push("fail.log");
  if (crash) expectedProcesses.push("crash.json", "crash.log", "recover.log");
  if (cancel) expectedProcesses.push("normal.log", "running.json", "cancel.log", "reject-cancel.log", "reject-new-id.log", "cancelled.json");
  else expectedProcesses.push("after.json", "readback.json");
  assert.deepEqual(Object.keys(processes).sort(), expectedProcesses.sort());
  const allProcesses = Object.values(processes);
  assert.ok(allProcesses.every(record => record && Number.isSafeInteger(record.pid) && record.pid > 1 && Number.isInteger(record.exitCode)));
  assert.equal(new Set(allProcesses.map(record => record.pid)).size, allProcesses.length);
  const processRecord = name => {
    const record = processes[name];
    assert.ok(record && Number.isSafeInteger(record.pid) && record.pid > 1, `Invalid process identity for ${name}`);
    assert.ok(Number.isInteger(record.exitCode), `Invalid process exit code for ${name}`);
    return record;
  };
  assert.equal(processRecord("before.json").exitCode, 1);
  assert.equal(processRecord("evidence.json").exitCode, 0);
  assert.equal(processRecord(`${repair.mode}.log`).pid, repair.pid);
  assert.equal(processRecord("retry.log").exitCode, 0);
  assert.notEqual(processRecord("retry.log").pid, repair.pid);
  if (!cancel) {
    assert.equal(processRecord("after.json").exitCode, crash ? 3 : name === "fail" ? 1 : 0);
    assert.deepEqual(file("after.json"), s);
    assert.deepEqual(file("readback.json"), s);
  }
  assert.deepEqual(before.artifact, original);
  assert.deepEqual(current.changed, cancel ? ["hold.mjs", "sum.mjs"] : ["sum.mjs"]);
  assert.deepEqual(s.artifact, current);
  assert.equal(s.sessionId, session);
  assert.equal(before.verification, "failed");
  assert.equal(before.history.length, 1);
  assert.equal(s.history.length, 2);
  assert.deepEqual(before.history[0].evidence, s.history[0].evidence);
  assert.equal(s.selectedTaskId, s.history[1].taskId);
  assert.equal(s.acceptance, "not_assessed");
  assert.equal(s.execution, cancel ? "CANCELLED" : "COMPLETED");
  assert.equal(s.verification, crash || cancel ? "inconclusive" : name === "fail" ? "failed" : "passed");
  assert.equal(s.reason, crash || cancel ? "unknown_outcome" : name === "fail" ? "test_failure" : "all_tests_passed");
  assert.equal(readFileSync(join(dir, "edits.txt"), "utf8"), "x");
  const one = (sql, ...args) => db.prepare(sql).get(session, ...args);
  const task = id => one("SELECT * FROM tasks WHERE session_id=? AND task_id=?", id);
  const document = (kind, id) => one("SELECT value_json FROM documents WHERE session_id=? AND kind=? AND scope=? AND doc_id=?",
    kind, session, id)?.value_json;
  const budget = JSON.parse(document("example-budget", "repair"));
  assert.equal(budget.used, 1);
  assert.equal(budget.failedTaskId, before.selectedTaskId);
  assert.equal(budget.artifact, original.sha256);
  assert.match(readFileSync(join(dir, "retry.log"), "utf8"), /^BUDGET exhausted\s*$/);
  assert.equal(repair.used, budget.used);
  assert.equal(repair.requestId, budget.requestId);
  const submission = JSON.parse(one("SELECT payload_json FROM submissions WHERE session_id=? AND request_id=?", repair.requestId).payload_json);
  assert.equal(submission.attemptId, repair.attemptId);
  assert.equal(submission.status, "completed");
  assert.equal(task(repair.attemptId).status, "COMPLETED");
  assert.equal(task(repair.callId).owner_task_id, repair.attemptId);
  assert.equal(task(repair.callId).status, crash ? "INTERRUPTED" : "COMPLETED");
  assert.equal(repair.toolStatus, task(repair.callId).status);
  assert.equal(repair.unknown, crash);
  assert.equal(file("initial.json").verification, "not_run");
  const edited = file("after-edit.json");
  assert.equal(edited.verification, "inconclusive");
  assert.equal(edited.reason, crash ? "unknown_outcome" : "artifact_mismatch");
  assert.equal(edited.history[0].matchesCurrent, false);
  if (crash) {
    const boundary = file("boundary.json");
    assert.equal(processRecord("crash.log").exitCode, 137);
    assert.equal(processRecord("crash.log").pid, boundary.pid);
    assert.notEqual(boundary.pid, repair.pid);
    assert.ok(boundary.expiresAtMillis <= repair.openedAtMillis && boundary.token < repair.token);
    assert.deepEqual([boundary.requestId, boundary.attemptId, boundary.callId], [repair.requestId, repair.attemptId, repair.callId]);
    assert.equal(boundary.toolStatus, "RUNNING");
    assert.equal(boundary.unknown, true);
    assert.deepEqual(file("crash.json").unknowns, s.unknowns);
    assert.deepEqual(edited.unknowns, s.unknowns);
  }
  if (name === "reconnect") verifyReplay(db, file("reconnect.json"));
  const receipts = db.prepare("SELECT * FROM receipts WHERE session_id=? ORDER BY attempt_id, call_id").all(session);
  const operations = receipts.map(r => ({ attemptId: r.attempt_id, callId: r.call_id, tool: JSON.parse(r.intent_json).tool,
    resultSha256: r.result_json === null ? null : digest(JSON.parse(r.result_json)) }));
  assert.deepEqual(s.operations, operations);
  assert.deepEqual(s.unknowns, operations.filter(op => op.resultSha256 === null));
  assert.deepEqual(s.unknowns.map(op => op.tool), crash ? ["edit"] : cancel ? ["autodev.check"] : []);
  assert.deepEqual(operations.filter(op => op.tool === "edit").map(op => op.callId), [repair.callId]);
  for (const [i, row] of s.history.entries()) {
    const inv = row.invocation, cancelled = cancel && i === 1;
    const id = sha(i === 0 ? "before" : cancelled ? "cancel" : "after");
    assert.equal(inv.taskId, `check:${id}`);
    assert.equal(inv.attemptId, `check-attempt:${id}`);
    assert.equal(inv.callId, row.taskId);
    assert.equal(row.taskId, inv.taskId);
    assert.equal(inv.ordinal, i + 1);
    assert.deepEqual([inv.sessionId, inv.workspace, inv.backend, inv.target, inv.source, inv.runner],
      [session, repo, "sqlite", "local-jvm", "host", "node-test"]);
    assert.deepEqual(inv.command.slice(0, 2), ["node", "--test"]);
    assert.equal(inv.command.at(-1), cancelled ? "./hold.mjs" : "./sum.check.mjs");
    assert.deepEqual(inv.artifact, i === 0 ? original : current);
    assert.equal(row.matchesCurrent, i === 1);
    const record = task(row.taskId);
    assert.equal(row.execution, cancelled ? "CANCELLED" : "COMPLETED");
    assert.equal(record.status, row.execution);
    assert.equal(record.replay, "AT_MOST_ONCE");
    const receipt = receipts.find(r => r.attempt_id === inv.attemptId && r.call_id === inv.callId);
    assert.deepEqual(JSON.parse(receipt.intent_json).check, inv);
    const evidence = document("execution-evidence", row.taskId);
    if (cancelled) {
      assert.equal(receipt.result_json, null);
      assert.equal(evidence, undefined);
      assert.equal(row.evidence, null);
      assert.equal(row.verification, "inconclusive");
      const running = file("running.json"), stopped = file("cancellation.json");
      assert.equal(running.execution, "RUNNING");
      assert.deepEqual(running.unknowns, s.unknowns);
      assert.deepEqual(file("cancelled.json"), s);
      assert.ok(stopped.nodeGone && Number.isInteger(stopped.exitCode) && stopped.exitCode !== 0);
      assert.equal(stopped.socketClosed, true);
      assert.equal(stopped.cancelled, s.execution);
      assert.ok(Number.isSafeInteger(stopped.pid) && stopped.pid > 1);
      assert.equal(processRecord("cancel.log").exitCode, stopped.exitCode);
      const retries = [processRecord("reject-cancel.log"), processRecord("reject-new-id.log")];
      assert.deepEqual(retries.map(p => p.exitCode), [3, 3]);
      assert.equal(new Set([processes["cancel.log"].pid, ...retries.map(p => p.pid)]).size, 3);
      assert.equal(readFileSync(join(dir, "effect.txt"), "utf8"), "x");
      continue;
    }
    assert.equal(row.reportValid, true);
    assert.deepEqual(JSON.parse(evidence), row.evidence);
    assert.deepEqual(row.evidence.invocation, inv);
    assert.deepEqual(JSON.parse(record.checkpoint_json), JSON.parse(receipt.result_json));
    assert.deepEqual(JSON.parse(receipt.result_json), { evidence: inv.taskId,
      evidenceSha256: digest(row.evidence), sha256: row.evidence.report.sha256 });
    checkReport(dir, row.evidence, i === 0 || name === "fail" ? 2 : 0);
    assert.equal(row.verification, i === 0 ? "inconclusive" : name === "fail" ? "failed" : "passed");
  }
  console.log(`独立核对通过，检查 ${s.history.length} 轮，未知操作 ${s.unknowns.length} 项，修复预算 ${budget.used}/1`);
}

assert.equal(process.argv.length, 3, "请指定一个场景目录");
const dir = realpathSync(process.argv[2]);
const db = new DatabaseSync(join(dir, "state", "autodev.sqlite"), { readOnly: true });
try {
  db.exec("BEGIN");
  verify(dir, db);
} finally {
  db.close();
}
