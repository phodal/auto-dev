import assert from "node:assert/strict";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:net";
import { createHash } from "node:crypto";
import { cp, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const executable = fileURLToPath(new URL("../cli/build/install/autodev3/bin/autodev3", import.meta.url));
const fixtures = fileURLToPath(new URL("./fixtures/checks/", import.meta.url));
const gitIdentity = {
  GIT_AUTHOR_NAME: "AutoDev Checks", GIT_AUTHOR_EMAIL: "checks@example.invalid",
  GIT_COMMITTER_NAME: "AutoDev Checks", GIT_COMMITTER_EMAIL: "checks@example.invalid",
};

// C locale matches CI hosts that omit LANG; the CLI must still emit UTF-8 Chinese.
const cLocaleEnv = { LC_ALL: "C", LANG: "C" };

// Runs the installed CLI with a clean environment so no model configuration leaks in.
function cli(args, tmp) {
  const home = join(tmp, "home");
  const result = spawnSync(executable, args, {
    cwd: tmp,
    encoding: "utf8",
    timeout: 60_000,
    killSignal: "SIGKILL",
    env: {
      PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, HOME: home, TMPDIR: tmp,
      JAVA_OPTS: '-Duser.home="' + home + '" -Djava.io.tmpdir="' + tmp + '"',
      GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null",
      ...cLocaleEnv,
    },
  });
  assert.equal(result.error, undefined, String(result.error));
  return { status: result.status, signal: result.signal, stdout: result.stdout, stderr: result.stderr };
}

function binding(state) {
  return ["--workspace", state.workspace, "--state-dir", state.state, "--session", "example"];
}

function run(state, tmp, id, file) {
  return cli(["checks", "run", ...binding(state), "--allow-shell",
    "--request-id", id, "--file", file, "--json"], tmp);
}

function show(kind, state, tmp) {
  const result = cli([kind, "show", ...binding(state), "--json"], tmp);
  assert.equal(result.signal, null, result.stderr);
  assert.equal(result.status, 0, kind + " show failed: " + result.stderr + result.stdout);
  return JSON.parse(result.stdout);
}

function expectRun(result, status, expected = {}) {
  assert.equal(result.signal, null, result.stderr);
  assert.equal(result.status, status, "exit " + result.status + ": " + result.stderr + result.stdout);
  const summary = JSON.parse(result.stdout);
  checkSummary(summary, expected);
  return summary;
}

function checkSummary(summary, expected) {
  assert.equal(summary.sessionId, "example");
  assert.equal(summary.acceptance, "not_assessed");
  for (const [key, value] of Object.entries(expected)) assert.deepEqual(summary[key], value, key);
  for (const row of summary.history) {
    assert.equal(row.execution, "COMPLETED");
    assert.deepEqual(row.evidence.invocation, row.invocation);
    assert.match(row.evidence.report.file, /^[A-Za-z0-9_-]+\.json$/);
  }
}

// Independent verification: hash and parse the report straight from disk.
async function verifyReport(state, evidence) {
  const path = join(state.state, "reports", evidence.report.file);
  const bytes = await readFile(path);
  const digest = createHash("sha256").update(bytes).digest("hex");
  assert.equal(bytes.length, evidence.report.bytes);
  assert.equal(digest, evidence.report.sha256);
  const report = JSON.parse(bytes.toString("utf8"));
  assert.deepEqual(report.invocation, evidence.invocation);
  assert.equal(report.endedAtMillis, evidence.endedAtMillis);
  assert.equal(report.result.exitCode, evidence.exitCode);
  assert.deepEqual(report.result.counts, evidence.counts);
  assert.equal(report.result.truncated, evidence.truncated);
  return { path, digest, bytes, report };
}

async function fixture(t) {
  const tmp = await mkdtemp(join(tmpdir(), "autodev-checks-"));
  t.after(() => rm(tmp, { recursive: true, force: true }));
  const workspace = join(tmp, "repo"), stateDir = join(tmp, "state");
  await cp(fixtures, workspace, { recursive: true });
  const env = { ...process.env, ...gitIdentity, GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null" };
  const git = args => execFileSync("git", ["-C", workspace, ...args], { env, stdio: "pipe" });
  git(["init", "-q"]);
  git(["add", "-A"]);
  git(["commit", "-q", "-m", "fixture"]);
  return {
    tmp,
    state: { workspace, state: stateDir },
    db: join(stateDir, "autodev.sqlite"),
    sessionDir: join(stateDir, "example"),
  };
}

test("checks CLI proves real failure, recovery, idempotency, replay and report integrity", async t => {
  const f = await fixture(t);
  const { tmp, state, db, sessionDir } = f;
  const repo = state.workspace;
  const sum = join(repo, "sum.mjs");

  // 1. Before any run: show reports not_run and never creates the database.
  const initial = show("checks", state, tmp);
  checkSummary(initial, { verification: "not_run", reason: "no_check", execution: null });
  assert.equal(initial.selectedTaskId, null);
  assert.deepEqual(initial.history, []);
  assert.deepEqual(initial.unknowns, []);
  assert.equal(existsSync(db), false);
  assert.equal(existsSync(sessionDir), false);
  checkSummary(show("evidence", state, tmp), { verification: "not_run", reason: "no_check", execution: null });
  assert.equal(existsSync(db), false);

  // 2. Without --allow-shell authorization the run is refused with exit 2.
  const refused = cli(["checks", "run", ...binding(state), "--request-id", "R",
    "--file", "sum.check.mjs", "--json"], tmp);
  assert.equal(refused.signal, null, refused.stderr);
  assert.equal(refused.status, 2, refused.stderr + refused.stdout);
  assert.equal(existsSync(state.state), false);
  for (const file of ["../escape.mjs", "*.mjs", join(repo, "empty.mjs"), "not-in-snapshot.mjs"]) {
    assert.equal(run(state, tmp, "invalid", file).status, 2, file);
  }
  checkSummary(show("checks", state, tmp), { verification: "not_run", reason: "no_check" });

  // An unrelated database must not shadow a file-only session.
  await mkdir(join(state.state, "files-only"));
  const fileOnly = cli(["checks", "show", "--session", "files-only", "--workspace", repo,
    "--state-dir", state.state, "--json"], tmp);
  assert.equal(fileOnly.status, 2);
  assert.equal(fileOnly.stdout, "");

  // 3. The unfixed fixture genuinely fails two checks.
  const failed = expectRun(run(state, tmp, "R", "sum.check.mjs"), 1,
    { verification: "failed", reason: "test_failure", execution: "COMPLETED" });
  assert.equal(failed.history.length, 1);
  assert.equal(failed.operations.length, 1);
  assert.equal(failed.operations[0].tool, "autodev.check");
  assert.match(failed.operations[0].resultSha256, /^[0-9a-f]{64}$/);
  const failure = failed.history[0];
  assert.equal(failure.verification, "failed");
  assert.equal(failure.reason, "test_failure");
  assert.equal(failure.reportValid, true);
  assert.equal(failure.matchesCurrent, true);
  assert.equal(failure.execution, "COMPLETED");
  assert.equal(failure.evidence.exitCode, 1);
  assert.deepEqual(failure.evidence.counts, { discovered: 2, executed: 2, passed: 0, failed: 2, skipped: 0 });
  const first = await verifyReport(state, failure.evidence);
  assert.equal(first.report.result.exitCode, 1);
  assert.equal(JSON.parse(first.report.result.output).failures.length, 2);

  // 4. Fixing the implementation makes the old evidence inconclusive with no new run.
  await writeFile(sum, "export function sum(left, right) {\n  return left + right;\n}\n");
  const stale = show("checks", state, tmp);
  checkSummary(stale, { verification: "inconclusive", reason: "artifact_mismatch" });
  assert.equal(stale.history.length, 1);
  assert.equal(stale.history[0].matchesCurrent, false);
  assert.equal(stale.history[0].reportValid, true);
  assert.equal(stale.history[0].verification, "inconclusive");
  assert.equal(stale.history[0].reason, "artifact_mismatch");
  const staleEvidence = show("evidence", state, tmp);
  checkSummary(staleEvidence, { verification: "inconclusive", reason: "artifact_mismatch" });
  assert.equal(staleEvidence.history[0].evidence.report.file, failure.evidence.report.file);
  assert.equal(staleEvidence.history[0].evidence.report.sha256, first.digest);

  // 5. A new request against the fixed tree passes both checks.
  const passed = expectRun(run(state, tmp, "R2", "sum.check.mjs"), 0,
    { verification: "passed", reason: "all_tests_passed", execution: "COMPLETED" });
  assert.equal(passed.history.length, 2);
  assert.deepEqual(passed.history.map(row => row.invocation.ordinal), [1, 2]);
  const pass = passed.history[1];
  assert.equal(pass.verification, "passed");
  assert.equal(pass.reason, "all_tests_passed");
  assert.equal(pass.reportValid, true);
  assert.equal(pass.matchesCurrent, true);
  assert.equal(pass.execution, "COMPLETED");
  assert.equal(pass.evidence.exitCode, 0);
  assert.deepEqual(pass.evidence.counts, { discovered: 2, executed: 2, passed: 2, failed: 0, skipped: 0 });
  const second = await verifyReport(state, pass.evidence);
  assert.notEqual(second.path, first.path);
  assert.equal(second.report.result.exitCode, 0);
  // The recorded failure remains intact, but is no longer a verdict on this tree.
  assert.equal(passed.history[0].reason, "artifact_mismatch");
  assert.deepEqual(passed.history[0].evidence, failure.evidence);
  assert.deepEqual(await readFile(first.path), first.bytes);
  assert.notEqual(failure.invocation.artifact.sha256, pass.invocation.artifact.sha256);
  assert.deepEqual(pass.invocation.artifact.changed, ["sum.mjs"]);

  assert.equal(run(state, tmp, "R2", "empty.mjs").status, 2);
  await writeFile(join(repo, "new-input"), "untracked");
  checkSummary(show("checks", state, tmp), { verification: "inconclusive", reason: "artifact_mismatch" });
  await rm(join(repo, "new-input"));
  const replaySame = expectRun(run(state, tmp, "R2", "sum.check.mjs"), 0, { verification: "passed" });
  assert.deepEqual(replaySame, passed);
  const replayOld = expectRun(run(state, tmp, "R", "sum.check.mjs"), 3,
    { verification: "inconclusive", reason: "artifact_mismatch", selectedTaskId: failure.taskId });
  assert.deepEqual(replayOld.history, passed.history);
  assert.deepEqual(show("checks", state, tmp), passed);

  // A missing, swapped, or corrupted report invalidates exactly that observation.
  await rm(second.path);
  const lost = show("checks", state, tmp);
  checkSummary(lost, { verification: "inconclusive", reason: "invalid_report" });
  assert.equal(lost.history[1].reportValid, false);
  assert.equal(lost.history.length, 2);
  assert.equal(lost.history[0].reportValid, true);
  assert.equal(run(state, tmp, "R2", "sum.check.mjs").status, 3);
  assert.equal(existsSync(second.path), false);
  await writeFile(second.path, first.bytes);
  assert.deepEqual(show("evidence", state, tmp), lost);
  await writeFile(second.path, second.bytes);
  assert.deepEqual(show("checks", state, tmp), passed);

  const empty = expectRun(run(state, tmp, "R3", "empty.mjs"), 3,
    { verification: "inconclusive", reason: "zero_tests", execution: "COMPLETED" });
  assert.deepEqual(empty.history.map(row => row.invocation.ordinal), [1, 2, 3]);
  const emptyRow = empty.history.at(-1);
  assert.equal(emptyRow.evidence.exitCode, 0);
  assert.equal(emptyRow.evidence.counts.discovered, 0);
  await verifyReport(state, emptyRow.evidence);
  assert.deepEqual(show("evidence", state, tmp), empty);
  const text = cli(["checks", "show", ...binding(state)], tmp);
  assert.equal(text.status, 0);
  assert.match(text.stdout, /无法判定/);
  assert.match(text.stdout, /业务验收未评估/);
});

test("show observes a live writer, SIGTERM stops Node and a fresh request cannot replay Unknown", { timeout: 45_000 }, async t => {
  const { tmp, state } = await fixture(t);
  const server = createServer();
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());
  const marker = join(tmp, "effect");
  await writeFile(join(state.workspace, "hold.mjs"), `
    import test from 'node:test';
    import { appendFileSync, existsSync } from 'node:fs';
    import { connect } from 'node:net';
    test('hold', async () => {
      const marker = ${JSON.stringify(marker)};
      const repeated = existsSync(marker);
      appendFileSync(marker, 'x');
      if (repeated) throw Error('repeated effect');
      const socket = connect(${server.address().port}, '127.0.0.1', () => socket.write(String(process.pid)));
      await new Promise(resolve => socket.once('close', resolve));
    });
  `);
  const connection = once(server, "connection");
  const child = spawn(executable, ["checks", "run", ...binding(state), "--json", "--allow-shell",
    "--file", "hold.mjs", "--request-id", "cancel"], {
    cwd: tmp, env: { PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, TMPDIR: tmp, ...cLocaleEnv },
    stdio: ["ignore", "ignore", "pipe"],
  });
  let errors = "";
  child.stderr.setEncoding("utf8").on("data", chunk => { errors += chunk; });
  const exited = once(child, "exit");
  t.after(() => { if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL"); });
  const [socket] = await Promise.race([connection, exited.then(() => { throw Error(`early exit ${errors}`); })]);
  t.after(() => socket.destroy());
  const closed = once(socket, "close");
  const [data] = await once(socket, "data");
  const pid = Number(data.toString());
  assert.ok(Number.isSafeInteger(pid) && pid > 1);
  const active = show("checks", state, tmp);
  assert.equal(active.execution, "RUNNING");
  assert.equal(active.verification, "inconclusive");
  assert.equal(active.unknowns.length, 1);
  assert.equal(active.history[0].evidence, null);
  assert.equal(show("evidence", state, tmp).execution, "RUNNING");
  const concurrent = run(state, tmp, "concurrent", "hold.mjs");
  assert.equal(concurrent.status, 1, concurrent.stderr);
  assert.deepEqual(show("checks", state, tmp), active);
  assert.equal(await readFile(marker, "utf8"), "x");
  assert.ok(child.kill("SIGTERM"));
  await Promise.all([exited, closed]);
  assert.throws(() => process.kill(pid, 0), { code: "ESRCH" });
  const cancelled = show("evidence", state, tmp);
  assert.equal(cancelled.execution, "CANCELLED", errors);
  assert.equal(cancelled.reason, "unknown_outcome");
  assert.deepEqual(cancelled.unknowns, active.unknowns);
  for (const id of ["cancel", "new-id"]) {
    const replay = run(state, tmp, id, "./hold.mjs");
    assert.equal(replay.status, 3);
    assert.match(replay.stderr, /checks show/);
    assert.equal(replay.stdout, "");
  }
  assert.equal(await readFile(marker, "utf8"), "x");
  assert.deepEqual(show("checks", state, tmp), cancelled);
});

test("CLI keeps Chinese help and errors under a C locale", () => {
  const env = {
    PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, ...cLocaleEnv,
  };
  const help = spawnSync(executable, ["--help"], { encoding: "utf8", timeout: 30_000, env });
  assert.equal(help.error, undefined, String(help.error));
  assert.equal(help.status, 0, help.stderr);
  assert.match(help.stdout, /用法/);
  assert.match(help.stdout, /从标准输入读取提示词/);
  const missing = spawnSync(executable, ["missing"], { encoding: "utf8", timeout: 30_000, env });
  assert.equal(missing.error, undefined, String(missing.error));
  assert.equal(missing.status, 2, missing.stderr);
  assert.match(missing.stderr, /请设置 AUTODEV3_MODEL 和 AUTODEV3_BASE_URL/);
});
