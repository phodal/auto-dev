import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { lstatSync, readFileSync } from "node:fs";
import { join } from "node:path";

export const sha = bytes => createHash("sha256").update(bytes).digest("hex");

// Derive the report name from its identity, then compare actual bytes and Node reporter totals.
export function checkReport(dir, evidence, failed) {
  const inv = evidence.invocation;
  const key = ["check-report-v1", inv.sessionId, inv.taskId, inv.attemptId, inv.callId];
  const file = createHash("sha256").update(JSON.stringify(key)).digest("base64url") + ".json";
  assert.equal(evidence.report.file, file);
  const path = join(dir, "state", "reports", file);
  assert.ok(lstatSync(path).isFile());
  const bytes = readFileSync(path);
  assert.deepEqual(evidence.report, { file, bytes: bytes.length, sha256: sha(bytes) });
  const report = JSON.parse(bytes);
  assert.deepEqual(report.invocation, inv);
  assert.equal(report.endedAtMillis, evidence.endedAtMillis);
  assert.ok(evidence.endedAtMillis >= inv.startedAtMillis);
  const counts = { discovered: 2, executed: 2, passed: 2 - failed, failed, skipped: 0 };
  for (const result of [report.result, evidence]) {
    assert.equal(result.exitCode, failed ? 1 : 0);
    assert.equal(result.truncated, false);
    assert.deepEqual(result.counts, counts);
  }
  const { summaries } = JSON.parse(report.result.output);
  assert.equal(summaries.length, 2);
  assert.match(summaries[0].file, /\/sum\.check\.mjs$/);
  assert.deepEqual(summaries[1], { ...summaries[0], file: null });
  assert.deepEqual(summaries[1], { file: null, success: !failed, tests: 2, passed: 2 - failed,
    failed, cancelled: 0, skipped: 0, todo: 0 });
}
