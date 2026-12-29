// Reusable offline verifier for the Flash multi-round order checks example.
// Pure Node built-ins only: no third-party dependencies, no model access,
// no top-level side effects. Reuses the report identity rules from
// examples/recoverable-checks/report.mjs without modifying it.
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { lstatSync, readFileSync } from "node:fs";
import { basename, join, resolve, sep } from "node:path";

const sha256 = bytes => createHash("sha256").update(bytes).digest("hex");

// Allowed tool names by capability flag.
function allowedTools(writable, shell) {
  const tools = ["read", "ls", "find", "grep"];
  if (writable) tools.push("edit", "write");
  if (shell) tools.push("bash");
  return tools;
}

// Resolve a relative path against workspace; reject anything that leaves it.
function resolveInside(workspace, rawPath) {
  assert.equal(typeof rawPath, "string", "路径必须是字符串");
  assert.ok(rawPath.length > 0, "路径不能为空");
  const root = resolve(workspace);
  const absolute = resolve(root, rawPath);
  assert.ok(absolute === root || absolute.startsWith(root + sep), `路径越出工作区: ${rawPath}`);
  return absolute;
}

export function verifyEvidence(summary, { stateDir, expectedTests, expectedFailed }) {
  assert.ok(summary && typeof summary === "object", "summary 必须是对象");
  assert.ok(Number.isInteger(expectedTests) && expectedTests > 0, "expectedTests 必须是正整数");
  assert.ok(Number.isInteger(expectedFailed) && expectedFailed >= 0, "expectedFailed 必须是非负整数");
  assert.ok(expectedFailed <= expectedTests, "expectedFailed 不能大于 expectedTests");

  // Current verification must match expectedFailed (>0 failed, 0 passed otherwise).
  const verification = expectedFailed > 0 ? "failed" : "passed";
  assert.equal(summary.verification, verification, "verification 状态与预期不符");
  assert.equal(summary.execution, "COMPLETED", "当前执行必须已完成");
  assert.equal(summary.acceptance, "not_assessed", "acceptance 必须为 not_assessed");
  assert.ok(Array.isArray(summary.unknowns) && summary.unknowns.length === 0, "unknowns 必须为空");

  const history = summary.history;
  assert.ok(Array.isArray(history) && history.length > 0, "history 必须非空");
  const last = history.at(-1);
  assert.equal(last.execution, "COMPLETED", "最后一轮执行必须为 COMPLETED");
  assert.equal(last.matchesCurrent, true, "matchesCurrent 必须为 true");
  assert.equal(last.reportValid, true, "reportValid 必须为 true");

  const evidence = last.evidence;
  assert.ok(evidence && typeof evidence === "object", "evidence 必须存在");
  const inv = evidence.invocation;
  assert.ok(inv && typeof inv === "object", "invocation 必须存在");
  assert.deepEqual(last.invocation, inv, "invocation 与 evidence.invocation 必须一致");

  assert.equal(inv.sessionId, summary.sessionId, "sessionId 不一致");
  assert.equal(summary.selectedTaskId, inv.taskId, "选中的任务与调用不一致");
  assert.equal(last.verification, verification, "最后一轮验证与当前结论不一致");
  assert.deepEqual(summary.artifact, inv.artifact, "artifact 与 invocation.artifact 不一致");

  const counts = {
    discovered: expectedTests,
    executed: expectedTests,
    passed: expectedTests - expectedFailed,
    failed: expectedFailed,
    skipped: 0,
  };

  // Derive the report file name from its identity, mirroring report.mjs.
  const key = ["check-report-v1", inv.sessionId, inv.taskId, inv.attemptId, inv.callId];
  const file = createHash("sha256").update(JSON.stringify(key)).digest("base64url") + ".json";
  assert.equal(evidence.report.file, file, "报告文件名与身份不匹配");
  // Forbid path traversal: the name must be a bare file name.
  assert.ok(!file.includes("/") && !file.includes("\\") && !file.includes(".."), "报告文件名存在路径遍历风险");
  assert.equal(basename(file), file, "报告文件名不能包含路径");

  const path = join(resolve(stateDir), "reports", file);
  const stat = lstatSync(path);
  assert.ok(!stat.isSymbolicLink(), "报告文件不能是符号链接");
  assert.ok(stat.isFile(), "报告必须是普通文件");
  const bytes = readFileSync(path);
  assert.equal(evidence.report.bytes, bytes.length, "报告字节数与 evidence 不一致");
  assert.equal(evidence.report.sha256, sha256(bytes), "报告 sha256 与 evidence 不一致");

  const report = JSON.parse(bytes.toString("utf8"));
  // Report must come from this actual invocation.
  assert.deepEqual(report.invocation, inv, "报告 invocation 与本次调用不匹配");
  assert.equal(report.endedAtMillis, evidence.endedAtMillis, "报告结束时间与 evidence 不一致");
  assert.ok(Number.isSafeInteger(inv.startedAtMillis) && Number.isSafeInteger(evidence.endedAtMillis),
    "调用时间必须是安全整数");
  assert.ok(evidence.endedAtMillis >= inv.startedAtMillis, "结束时间不能早于开始时间");

  // Report result counts/exit/truncated must match evidence.
  const expectedExit = expectedFailed > 0 ? 1 : 0;
  for (const result of [report.result, evidence]) {
    assert.ok(result && typeof result === "object", "result 必须存在");
    assert.equal(result.exitCode, expectedExit, "exitCode 与预期不符");
    assert.equal(result.truncated, false, "truncated 必须为 false");
    assert.deepEqual(result.counts, counts, "counts 与预期不符");
  }

  const { summaries } = JSON.parse(report.result.output);
  assert.ok(Array.isArray(summaries), "report.result.output.summaries 必须是数组");

  // There must be exactly one global summary with file === null.
  const globalSummaries = summaries.filter(item => item && item.file === null);
  assert.equal(globalSummaries.length, 1, "必须恰有一个 file===null 的全局汇总");
  const global = globalSummaries[0];
  assert.equal(global.success, expectedFailed === 0, "全局 success 与预期不符");
  assert.equal(global.tests, expectedTests, "全局 tests 与预期不符");
  assert.equal(global.passed, expectedTests - expectedFailed, "全局 passed 与预期不符");
  assert.equal(global.failed, expectedFailed, "全局 failed 与预期不符");
  assert.equal(global.skipped, 0, "全局 skipped 必须为 0");
  assert.equal(global.cancelled, 0, "全局 cancelled 必须为 0");
  assert.equal(global.todo, 0, "全局 todo 必须为 0");

  // At least one file summary must exist; do not bind its file name, only the totals.
  const fileSummaries = summaries.filter(item => item && typeof item.file === "string" && item.file.length > 0);
  assert.ok(fileSummaries.length >= 1, "至少需要一个 file 非空的汇总");
  const total = field =>
    fileSummaries.reduce((acc, item) => acc + (Number.isInteger(item[field]) ? item[field] : NaN), 0);
  assert.equal(total("tests"), global.tests, "文件汇总 tests 之和与全局不一致");
  assert.equal(total("passed"), global.passed, "文件汇总 passed 之和与全局不一致");
  assert.equal(total("failed"), global.failed, "文件汇总 failed 之和与全局不一致");
  assert.equal(total("skipped"), global.skipped, "文件汇总 skipped 之和与全局不一致");
  assert.equal(total("cancelled"), 0, "文件汇总不能包含取消的测试");
  assert.equal(total("todo"), 0, "文件汇总不能包含 TODO 测试");
  for (const item of fileSummaries) {
    assert.equal(item.success, item.failed === 0, "文件汇总成功状态不符");
    for (const field of ["tests", "passed", "failed", "skipped", "cancelled", "todo"]) {
      assert.ok(Number.isSafeInteger(item[field]) && item[field] >= 0, "文件计数必须是非负整数");
    }
  }

  return report;
}

export function verifyAgentEvents(events, { workspace, writable, shell, requiredReads = [], requiredBash = [] }) {
  assert.ok(Array.isArray(events) && events.length > 0, "events 必须非空");
  assert.ok(events.at(-1) && events.at(-1).type === "agent_end", "事件必须以 agent_end 结束");

  // The last assistant message_end determines the answer and model.
  const assistantEnds = events.filter(e => e && e.type === "message_end" && e.message && e.message.role === "assistant");
  assert.ok(assistantEnds.length > 0, "缺少 assistant message_end");
  const answerMsg = assistantEnds.at(-1).message;
  assert.equal(answerMsg.model, "deepseek-flash", "模型必须是 deepseek-flash");
  assert.equal(answerMsg.stopReason, "stop", "stopReason 必须为 stop");
  const content = Array.isArray(answerMsg.content) ? answerMsg.content : [];
  const answer = content.filter(p => p && p.type === "text").map(p => p.text).join("");
  assert.ok(answer.trim(), "最终回答不能为空");

  const allowed = allowedTools(writable, shell);
  const startsAll = events.filter(e => e && e.type === "tool_execution_start");
  const endsAll = events.filter(e => e && e.type === "tool_execution_end");

  // Pair tool starts and ends by toolCallId one-to-one, preserving start order.
  const startsById = new Map();
  const order = [];
  for (const start of startsAll) {
    const id = start.toolCallId;
    assert.ok(typeof id === "string" && id.length > 0, "toolCallId 不能为空");
    assert.ok(!startsById.has(id), `重复的 toolCallId: ${id}`);
    startsById.set(id, start);
    order.push(id);
  }
  const endsById = new Map();
  for (const end of endsAll) {
    const id = end.toolCallId;
    assert.ok(startsById.has(id), `多余的工具结束事件: ${id}`);
    assert.ok(!endsById.has(id), `重复的工具结束事件: ${id}`);
    assert.equal(end.toolName, startsById.get(id).toolName, "工具开始和结束的名字不一致");
    assert.ok(events.indexOf(startsById.get(id)) < events.indexOf(end), "工具结束早于开始");
    assert.equal(typeof end.isError, "boolean", "工具结果必须包含 isError");
    endsById.set(id, end);
  }
  for (const id of order) {
    assert.ok(endsById.has(id), `缺失工具结果: ${id}`);
  }

  const readPaths = new Set();
  const bashCommands = new Set();
  const tools = [];

  for (const id of order) {
    const start = startsById.get(id);
    const end = endsById.get(id);
    const tool = start.toolName;
    assert.ok(allowed.includes(tool), `不允许的工具: ${tool}`);
    const args = start.args ?? {};

    if (tool === "read" || tool === "write" || tool === "edit") {
      // read/write/edit paths must stay inside workspace.
      const absolute = resolveInside(workspace, args.path);
      if (tool === "read") readPaths.add(absolute);
      // read/write/edit failures are rejected; bash failures are allowed.
      assert.equal(end.isError, false, `${tool} 调用出错: ${id}`);
    }
    if (tool === "bash" && typeof args.command === "string") {
      bashCommands.add(args.command);
    }

    tools.push({ tool, args, isError: Boolean(end.isError) });
  }

  for (const required of requiredReads) {
    const absolute = resolveInside(workspace, required);
    assert.ok(readPaths.has(absolute), `未实际读取: ${required}`);
  }
  for (const command of requiredBash) {
    assert.ok(bashCommands.has(command), `未实际执行 bash 命令: ${command}`);
  }

  return { answer, tools };
}
