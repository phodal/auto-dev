// Explicit, paid run only. Default Gradle tasks and CI never invoke this script.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { checkReport, sha } from "./report.mjs";

const project = resolve(import.meta.dirname, "../..");
const cli = join(project, "cli/build/install/autodev3/bin/autodev3");
const runs = join(project, "build/recoverable-checks");
const env = { PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME, HOME: process.env.HOME,
  TMPDIR: process.env.TMPDIR, LANG: process.env.LANG, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" };
const inputs = ["sum.mjs", "sum.check.mjs"];
const load = path => readFileSync(path, "utf8");
const save = (path, value) => writeFileSync(path, JSON.stringify(value, null, 2) + "\n");
const snapshot = dir => Object.fromEntries(readdirSync(dir).sort().map(file => [file, sha(readFileSync(join(dir, file)))]));

function credential() {
  if (process.env.DEEPSEEK_API_KEY) return process.env.DEEPSEEK_API_KEY;
  if (process.platform === "darwin") {
    const result = spawnSync("/usr/bin/security", ["find-generic-password", "-s", "AutoDev4 DeepSeek API Key",
      "-a", process.env.USER, "-w"], { env, encoding: "utf8", timeout: 30_000 });
    if (result.status === 0 && result.stdout.trim()) return result.stdout.trim();
  }
  throw Error("请配置 DEEPSEEK_API_KEY 或 macOS 钥匙串中的 AutoDev4 DeepSeek API Key。");
}

const key = credential();
const modelEnv = { ...env, AUTODEV3_API: "openai-completions", AUTODEV3_MODEL: "deepseek-flash",
  AUTODEV3_BASE_URL: "https://api.deepseek.com", DEEPSEEK_API_KEY: key };
mkdirSync(runs, { recursive: true });
const out = mkdtempSync(join(runs, "live-"));
const repo = join(out, "repo"), review = join(out, "review");
console.log(`DeepSeek Flash 真实调用，结果目录 ${out}`);

// Pass the credential only to the two agent processes. Never persist raw streams.
function exec(command, args, expected = 0, environment = env) {
  const result = spawnSync(command, args, { cwd: out, encoding: "utf8", env: environment,
    timeout: 180_000, killSignal: "SIGKILL", maxBuffer: 32 * 1024 * 1024 });
  if (result.error || result.signal || result.status !== expected) {
    throw Error(`${args[0]} 子进程未按预期结束，退出码 ${result.status}，信号 ${result.signal}`);
  }
  assert.ok(!result.stdout.includes(key) && !result.stderr.includes(key), "命令输出中检测到凭据");
  return result.stdout;
}
const binding = (workspace, session) => ["--workspace", workspace, "--session", session, "--state-dir",
  join(out, session === "review" ? "review-state" : "state"), "--json"];
const git = (...args) => exec("git", ["-C", repo, ...args]);
const query = verb => JSON.parse(exec(cli, [verb, "show", ...binding(repo, "implement")]));

function check(id, failed) {
  const summary = JSON.parse(exec(cli, ["checks", "run", ...binding(repo, "implement"), "--allow-shell",
    "--request-id", id, "--file", "sum.check.mjs"], failed ? 1 : 0));
  assert.equal(summary.verification, failed ? "failed" : "passed");
  assert.equal(summary.acceptance, "not_assessed");
  assert.equal(summary.unknowns.length, 0);
  checkReport(out, summary.history.at(-1).evidence, failed);
  save(join(out, `${id}.json`), summary);
  return summary;
}

function agent(task, workspace, required) {
  const prompt = load(join(import.meta.dirname, "tasks", `${task}.md`));
  const args = [...binding(workspace, task), "--store", "sqlite", "--no-resources"];
  if (task === "implement") args.push("--allow-write");
  const events = exec(cli, [...args, "--", prompt], 0, modelEnv).trim().split("\n").map(line => JSON.parse(line));
  assert.equal(events.at(-1).type, "agent_end");
  const starts = events.filter(e => e.type === "tool_execution_start");
  const ends = events.filter(e => e.type === "tool_execution_end");
  const paths = starts.filter(e => e.toolName === "read").map(e => resolve(workspace, e.args.path));
  for (const file of required) assert.ok(paths.includes(join(workspace, file)), `未实际读取 ${file}`);
  for (const start of starts) {
    assert.ok(ends.some(e => e.toolCallId === start.toolCallId && !e.isError), "工具调用未成功结束");
    assert.ok(start.toolName === "read" || (task === "implement" && start.toolName === "edit"));
  }
  const edits = starts.filter(e => e.toolName === "edit").map(e => resolve(workspace, e.args.path));
  assert.deepEqual(edits, task === "implement" ? [join(repo, "sum.mjs")] : []);
  const answer = events.findLast(e => e.type === "message_end" && e.message.role === "assistant").message;
  assert.equal(answer.model, "deepseek-flash");
  assert.equal(answer.stopReason, "stop");
  const text = answer.content.filter(p => p.type === "text").map(p => p.text).join("").trim();
  assert.ok(text);
  writeFileSync(join(out, `${task}.md`), text + "\n");
  return starts.map(e => ({ tool: e.toolName, path: e.args.path }));
}

mkdirSync(repo);
for (const file of [...inputs, "README.md", "empty.mjs"]) copyFileSync(join(project, "conformance/fixtures/checks", file), join(repo, file));
git("init", "-q");
git("add", "-A");
git("-c", "user.name=Demo", "-c", "user.email=demo@example.invalid", "commit", "-qm", "fixture");
const before = check("before", 2);
const implementation = agent("implement", repo, inputs);
assert.equal(git("status", "--porcelain", "--untracked-files=all"), " M sum.mjs\n");
assert.equal(load(join(repo, "sum.mjs")), git("show", "HEAD:sum.mjs").replace("left - right", "left + right"));
assert.equal(query("checks").reason, "artifact_mismatch");
const after = check("after", 0);
assert.deepEqual(after.history[0].evidence, before.history[0].evidence);
assert.ok(after.operations.some(op => op.tool === "edit" && op.resultSha256));
assert.deepEqual(query("evidence"), after);

mkdirSync(review);
for (const file of inputs) copyFileSync(join(repo, file), join(review, file));
writeFileSync(join(review, "change.patch"), git("diff", "--", "sum.mjs"));
save(join(review, "checks.json"), [before, after].map(summary => {
  const { counts, exitCode, report } = summary.history.at(-1).evidence;
  return { version: summary.artifact, counts, exitCode, report, verification: summary.verification, acceptance: summary.acceptance };
}));
const original = snapshot(review);
const reviewer = agent("review", review, Object.keys(original));
assert.deepEqual(snapshot(review), original);
save(join(out, "tools.json"), { model: "deepseek-flash", implementation, reviewer });
for (const item of readdirSync(out, { recursive: true, withFileTypes: true })) {
  if (item.isFile()) assert.ok(!readFileSync(join(item.parentPath, item.name)).includes(key), "本地记录中检测到凭据");
}
console.log("首次失败 2 项，编辑后通过 2 项。独立只读审查已写入 review.md，业务接受未评估。");
