// Explicit paid acceptance. CI imports the offline verifier only.
import assert from "node:assert/strict";
import { randomUUID, createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
import { cpSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { verifyAgentEvents, verifyEvidence } from "./verify.mjs";

assert.deepEqual(process.argv.slice(2), ["--live"], "真实付费验收必须显式传入 --live");
const project = resolve(import.meta.dirname, "../..");
const cli = join(project, "cli/build/install/autodev3/bin/autodev3");
const env = Object.fromEntries(["PATH", "JAVA_HOME", "HOME", "TMPDIR", "LANG", "USER"]
  .filter(key => process.env[key] !== undefined).map(key => [key, process.env[key]]));
Object.assign(env, { GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null" });
let key = process.env.DEEPSEEK_API_KEY;
if (!key && process.platform === "darwin") {
  const result = spawnSync("/usr/bin/security", ["find-generic-password", "-s", "AutoDev4 DeepSeek API Key",
    "-a", process.env.USER, "-w"], { env, encoding: "utf8", timeout: 30_000 });
  if (result.status === 0) key = result.stdout.trim();
}
assert.ok(key, "需要 DEEPSEEK_API_KEY 或 macOS 钥匙串中的 AutoDev4 DeepSeek API Key");
const modelEnv = { ...env, AUTODEV3_API: "openai-completions", AUTODEV3_MODEL: "deepseek-flash",
  AUTODEV3_BASE_URL: "https://api.deepseek.com", DEEPSEEK_API_KEY: key };
const base = join(project, "build/order-checks");
mkdirSync(base, { recursive: true });
const out = mkdtempSync(join(base, "live-"));
const repo = join(out, "repo"), state = join(out, "state"), review = join(out, "review");
const save = (file, data) => writeFileSync(file, JSON.stringify(data, null, 2) + "\n");
const digest = bytes => createHash("sha256").update(bytes).digest("hex");
console.log(`DeepSeek Flash 多轮真实验收目录 ${out}`);

function exec(command, args, { cwd = repo, expected = 0, live = false } = {}) {
  const result = spawnSync(command, args, { cwd, encoding: "utf8", env: live ? modelEnv : env,
    timeout: 240_000, killSignal: "SIGKILL", maxBuffer: 32 * 1024 * 1024 });
  assert.ok(!result.stdout?.includes(key) && !result.stderr?.includes(key), "子进程输出包含凭据");
  const accepted = (Array.isArray(expected) ? expected : [expected]).includes(result.status);
  if (result.error || result.signal || !accepted) {
    // Keep diagnostics for failed model requests without retaining cumulative streams.
    writeFileSync(join(out, "last-process.stderr.txt"), result.stderr ?? "");
  }
  assert.ok(!result.error && !result.signal && accepted,
    `子进程未按预期完成，退出码 ${result.status}，信号 ${result.signal}`);
  return result.stdout;
}

function snapshot(folder) {
  const files = {};
  for (const item of readdirSync(folder, { recursive: true, withFileTypes: true })) {
    const path = join(item.parentPath, item.name);
    const name = relative(folder, path);
    if (name.split(/[\\/]/).includes(".git")) continue;
    assert.ok(!item.isSymbolicLink(), "验收目录包含符号链接");
    if (item.isFile()) files[name] = digest(readFileSync(path));
  }
  return files;
}

const binding = (workspace = repo, session = "order", directory = state) =>
  ["--workspace", workspace, "--session", session, "--state-dir", directory, "--json"];
const git = (...args) => exec("git", ["-C", repo, ...args]);
const query = () => JSON.parse(exec(cli, ["evidence", "show", ...binding()]));
const testCommand = "node --test order.check.mjs";
const initialFiles = ["README.md", "order.check.mjs", "src/money.mjs", "src/order.mjs"];
const tag = "ORDER-" + randomUUID();
const toolRuns = [];

function agent(name, prompt, { writable = false, shell = false, requiredReads = [], requiredBash = [],
  workspace = repo, session = "order", directory = state } = {}) {
  writeFileSync(join(out, `${name}-task.md`), prompt + "\n");
  const events = exec(cli, [...binding(workspace, session, directory), "--store", "sqlite", "--no-resources",
    ...(writable ? ["--allow-write"] : []), ...(shell ? ["--allow-shell"] : []), "--", prompt],
  { cwd: workspace, live: true }).trim().split("\n").map(line => JSON.parse(line));
  const result = verifyAgentEvents(events, { workspace, writable, shell, requiredReads, requiredBash });
  assert.ok(result.answer.trim(), "缺少最终回答");
  writeFileSync(join(out, `${name}.md`), result.answer + "\n");
  save(join(out, `${name}-tools.json`), result.tools);
  toolRuns.push({ name, ...result });
  console.log(`${name}，实际工具调用 ${result.tools.length} 次`);
  return { ...result, events };
}

function check(id, expectedFailed, file = "order.check.mjs", expectedTests = 18) {
  const summary = JSON.parse(exec(cli, ["checks", "run", ...binding(), "--allow-shell", "--request-id", id,
    "--file", file], { expected: expectedFailed > 0 ? 1 : 0 }));
  verifyEvidence(summary, { stateDir: state, expectedTests, expectedFailed });
  save(join(out, `${id}.json`), summary);
  console.log(`${id}，${summary.verification}，${expectedTests - expectedFailed}/${expectedTests} 通过`);
  return summary;
}

function changedOnly(before, expected) {
  const after = snapshot(repo);
  const changed = [...new Set([...Object.keys(before), ...Object.keys(after)])]
    .filter(file => before[file] !== after[file]).sort();
  assert.deepEqual(changed, [...expected].sort(), "实际改动超出当前阶段范围");
}

function stale() {
  const summary = query();
  assert.equal(summary.verification, "inconclusive");
  assert.equal(summary.reason, "artifact_mismatch");
}

cpSync(join(import.meta.dirname, "fixture"), repo, { recursive: true });
git("init", "-q");
git("add", "-A");
git("-c", "user.name=Example", "-c", "user.email=order@example.invalid", "commit", "-qm", "Order fixture");
save(join(out, "environment.json"), { commit: exec("git", ["rev-parse", "HEAD"], { cwd: project }).trim(),
  model: "deepseek-flash", node: process.version, scenario: "local order fixture, real provider and processes" });
const original = snapshot(repo);
const before = check("before", 17);
const first = agent("money", `这是分阶段修复任务。先逐一读取 ${initialFiles.join("、")}。
本轮只修复 src/money.mjs 的金额解析，遵守 README 的接口和安全整数要求。禁止改动其他文件。
完成后必须且只运行一次 bash 命令 ${testCommand}，不要重定向或附加命令。
订单报价模块留待下一轮修改，所以预期还有失败。读出真实失败，停止并报告，不要继续修改订单模块。
注释英文，输出中文。记住本次会话标签 ${tag}，后续需要原样回复。`,
{ writable: true, shell: true, requiredReads: initialFiles, requiredBash: [testCommand] });
const bashes = first.events.filter(event => event.type === "tool_execution_start" && event.toolName === "bash");
assert.equal(bashes.length, 1);
assert.equal(bashes[0].args.command, testCommand);
const bashEnd = first.events.find(event => event.type === "tool_execution_end" && event.toolCallId === bashes[0].toolCallId);
assert.equal(bashEnd.isError, true, "必须保留真实失败测试的工具结果");
assert.equal(bashEnd.result.structuredContent.exit_code, 1);
writeFileSync(join(out, "agent-test-output.txt"), bashEnd.result.structuredContent.output);
changedOnly(original, ["src/money.mjs"]);
stale();
const partial = check("partial", 6);

const staged = snapshot(repo);
const failureReport = partial.history.at(-1).evidence.report.file;
cpSync(join(state, "reports", failureReport), join(repo, "failure-report.json"));
const failureDigest = digest(readFileSync(join(repo, "failure-report.json")));
agent("order", `这是同一 SQLite 会话在新 JVM 中的续接。上一轮金额解析修复后，真实测试仍有失败。
请用 read 逐一读取 README.md、src/order.mjs、order.check.mjs 和 failure-report.json。
依据规格和真实失败报告，只修复 src/order.mjs。不要改动 src/money.mjs、测试或报告，也不要创建其他文件。
本轮没有 Shell 权限，测试由外部独立进程执行。不要宣称已经运行测试。注释英文，中文报告。`,
{ writable: true, requiredReads: ["README.md", "src/order.mjs", "order.check.mjs", "failure-report.json"] });
assert.equal(digest(readFileSync(join(repo, "failure-report.json"))), failureDigest);
// The report is a frozen input file, deliberately retained in the final artifact.
changedOnly(staged, ["src/order.mjs", "failure-report.json"]);
stale();
let after = check("after", 0);
assert.deepEqual(after.history[0].evidence, before.history[0].evidence);
assert.deepEqual(after.history[1].evidence, partial.history[1].evidence);

// A second suite can invalidate a previously passing implementation.
cpSync(join(import.meta.dirname, "edge.check.mjs"), join(repo, "edge.check.mjs"));
stale();
const probe = JSON.parse(exec(cli, ["checks", "run", ...binding(), "--allow-shell", "--request-id", "edges-before",
  "--file", "edge.check.mjs"], { expected: [0, 1] }));
const edgeFailures = probe.history.at(-1).evidence.counts.failed;
verifyEvidence(probe, { stateDir: state, expectedTests: 11, expectedFailed: edgeFailures });
save(join(out, "edges-before.json"), probe);
if (edgeFailures > 0) {
  const report = probe.history.at(-1).evidence.report.file;
  cpSync(join(state, "reports", report), join(repo, "edge-failure-report.json"));
  const edgeFiles = snapshot(repo);
  agent("edge-repair", `这是同一会话的第三个实现阶段。此前 18 项测试通过，但第二组边界测试仍有真实失败。
请实际 read README.md、src/money.mjs、src/order.mjs、edge.check.mjs、edge-failure-report.json。
只修改 src/money.mjs 或 src/order.mjs，依据失败报告修复极值金额的计算精度。保持全部接口与正常场景。
不得修改测试、规格或报告，不创建其他文件。注释英文。本轮没有 Shell 权限，由外部独立进程执行测试。`,
  { writable: true, requiredReads: ["README.md", "src/money.mjs", "src/order.mjs", "edge.check.mjs", "edge-failure-report.json"] });
  const repaired = snapshot(repo);
  const changed = [...new Set([...Object.keys(edgeFiles), ...Object.keys(repaired)])]
    .filter(file => edgeFiles[file] !== repaired[file]);
  assert.ok(changed.length > 0 && changed.every(file => ["src/money.mjs", "src/order.mjs"].includes(file)));
  stale();
}
const edges = check("edges-after", 0, "edge.check.mjs", 11);
after = check("final", 0);
assert.deepEqual(edges.artifact, after.artifact, "基础与边界检查必须对应同一产物版本");
const finalFiles = snapshot(repo);
const resumed = agent("continue", "新 JVM 已重新打开同一会话。不要调用工具，只回复最初一轮指定的完整会话标签。");
assert.ok(resumed.answer.includes(tag));
assert.deepEqual(resumed.tools, []);
assert.deepEqual(snapshot(repo), finalFiles);
assert.deepEqual(query(), after);
assert.deepEqual(check("final", 0), after);

mkdirSync(review);
for (const file of initialFiles) {
  mkdirSync(resolve(review, file, ".."), { recursive: true });
  cpSync(join(repo, file), join(review, file));
}
writeFileSync(join(review, "change.patch"), git("diff", "--", "src"));
save(join(review, "checks.json"), { before, partial, after });
cpSync(join(repo, "edge.check.mjs"), join(review, "edge.check.mjs"));
save(join(review, "edges.json"), { before: probe, after: edges });
for (const [name, summary] of [["before", before], ["partial", partial], ["after", after],
  ["edges-before", probe], ["edges-after", edges]]) {
  cpSync(join(state, "reports", summary.history.at(-1).evidence.report.file), join(review, `${name}-report.json`));
}
const reviewBefore = snapshot(review);
agent("review", `独立只读审查本地订单报价修复。请实际 read 所有材料 ${Object.keys(reviewBefore).join("、")}。
检查分转换、非法参数、折扣、折后运费、安全整数、输入不变性、基础及边界测试实际结果。
历史保留旧版报告是预期行为，不能把旧报告的 artifact_mismatch 当成新报告复用。
规格已明确只支持整数百分比。指出有证据的 blocker、测试缺口和未验证边界，禁止修改或执行命令。
没有 blocker 也请明说。测试通过不等于业务接受。`,
{ workspace: review, session: "review", directory: join(out, "review-state"), requiredReads: Object.keys(reviewBefore) });
assert.deepEqual(snapshot(review), reviewBefore);
assert.deepEqual(snapshot(repo), finalFiles);
save(join(out, "result.json"), { model: "deepseek-flash", verification: "passed", acceptance: "not_assessed",
  counts: [before, partial, after].map(summary => summary.history.at(-1).evidence.counts),
  edges: { initialFailures: edgeFailures, repaired: edgeFailures > 0, counts: edges.history.at(-1).evidence.counts },
  cliObservedTestFailure: true, sameSessionContinued: true, sameRequestReplayed: true, reviewUnchanged: true,
  tools: toolRuns.map(({ name, tools }) => ({ name, tools })) });
for (const item of readdirSync(out, { recursive: true, withFileTypes: true })) {
  if (item.isFile()) {
    const path = join(item.parentPath, item.name);
    assert.ok(lstatSync(path).isFile() && !readFileSync(path).includes(key), "验收产物包含凭据");
  }
}
console.log("通过，18 项基础测试和 11 项边界测试通过；跨 JVM 续接、请求重放和独立只读审查完成。");
