// Offline Node tests for examples/order-checks/verify.mjs.
// All fixtures are hand-built JSON and temp report files; no CLI, model or DB.
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { verifyAgentEvents, verifyEvidence } from "../examples/order-checks/verify.mjs";

const sha256 = bytes => createHash("sha256").update(bytes).digest("hex");

// Build a real-shaped summary plus its report file on disk.
function buildFixture({ expectedTests = 2, expectedFailed = 1 } = {}) {
  const stateDir = mkdtempSync(join(tmpdir(), "order-checks-"));
  const reportsDir = join(stateDir, "reports");
  mkdirSync(reportsDir, { recursive: true });

  const inv = {
    sessionId: "sess-1",
    taskId: "task-1",
    attemptId: "attempt-1",
    callId: "call-1",
    startedAtMillis: 1000,
    artifact: { sum: "abc" },
  };
  const endedAtMillis = 2000;
  const passed = expectedTests - expectedFailed;
  const key = ["check-report-v1", inv.sessionId, inv.taskId, inv.attemptId, inv.callId];
  const file = createHash("sha256").update(JSON.stringify(key)).digest("base64url") + ".json";

  const global = {
    file: null,
    success: expectedFailed === 0,
    tests: expectedTests,
    passed,
    failed: expectedFailed,
    cancelled: 0,
    skipped: 0,
    todo: 0,
  };
  const fileSummary = {
    file: "/repo/sum.check.mjs",
    success: expectedFailed === 0,
    tests: expectedTests,
    passed,
    failed: expectedFailed,
    cancelled: 0,
    skipped: 0,
    todo: 0,
  };
  const output = JSON.stringify({
    summaries: [fileSummary, global],
  });

  const report = {
    invocation: inv,
    endedAtMillis,
    result: {
      output,
      exitCode: expectedFailed > 0 ? 1 : 0,
      truncated: false,
      counts: {
        discovered: expectedTests,
        executed: expectedTests,
        passed,
        failed: expectedFailed,
        skipped: 0,
      },
    },
  };
  const bytes = Buffer.from(JSON.stringify(report));
  writeFileSync(join(reportsDir, file), bytes);

  const evidence = {
    invocation: inv,
    endedAtMillis,
    exitCode: expectedFailed > 0 ? 1 : 0,
    truncated: false,
    counts: { ...report.result.counts },
    report: { file, bytes: bytes.length, sha256: sha256(bytes) },
  };

  const summary = {
    sessionId: inv.sessionId,
    artifact: inv.artifact,
    verification: expectedFailed > 0 ? "failed" : "passed",
    execution: "COMPLETED",
    selectedTaskId: inv.taskId,
    acceptance: "not_assessed",
    unknowns: [],
    history: [
      { execution: "COMPLETED", verification: expectedFailed > 0 ? "failed" : "passed",
        matchesCurrent: true, reportValid: true, invocation: inv, evidence },
    ],
  };

  return { stateDir, summary, evidence, report, file, reportsDir };
}

function cleanup(stateDir) {
  rmSync(stateDir, { recursive: true, force: true });
}

// Build real-shaped agent events for verifyAgentEvents.
function buildEvents({
  tools = [
    { name: "read", args: { path: "src/a.mjs" }, isError: false },
    { name: "bash", args: { command: "npm test" }, isError: false },
  ],
  model = "deepseek-flash",
  stopReason = "stop",
} = {}) {
  const events = [];
  tools.forEach((t, i) => {
    const toolCallId = `call-${i + 1}`;
    events.push({ type: "tool_execution_start", toolCallId, toolName: t.name, args: t.args });
    events.push({ type: "tool_execution_end", toolCallId, toolName: t.name, isError: t.isError });
  });
  events.push({
    type: "message_end",
    message: {
      role: "assistant",
      model,
      stopReason,
      content: [{ type: "text", text: "完成" }],
    },
  });
  events.push({ type: "agent_end" });
  return events;
}

const workspace = "/tmp/order-checks-ws";

test("通过：verifyEvidence 返回解析后的 report", () => {
  const { stateDir, summary } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    const report = verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 });
    assert.equal(report.invocation.callId, "call-1");
  } finally {
    cleanup(stateDir);
  }
});

test("全通过：expectedFailed=0 时验证通过且 exitCode=0", () => {
  const { stateDir, summary } = buildFixture({ expectedTests: 2, expectedFailed: 0 });
  try {
    const report = verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 0 });
    assert.equal(report.result.exitCode, 0);
  } finally {
    cleanup(stateDir);
  }
});

test("verifyAgentEvents 通过：返回 answer 与按开始顺序的 tools", () => {
  const events = buildEvents();
  const result = verifyAgentEvents(events, {
    workspace,
    writable: false,
    shell: true,
    requiredReads: ["src/a.mjs"],
    requiredBash: ["npm test"],
  });
  assert.equal(result.answer, "完成");
  assert.deepEqual(
    result.tools.map(t => t.tool),
    ["read", "bash"],
  );
  assert.equal(result.tools[0].isError, false);
});

test("真实失败：failed>0 且 passed=1 时验证通过", () => {
  const { stateDir, summary } = buildFixture({ expectedTests: 3, expectedFailed: 2 });
  try {
    const report = verifyEvidence(summary, { stateDir, expectedTests: 3, expectedFailed: 2 });
    assert.equal(report.result.exitCode, 1);
  } finally {
    cleanup(stateDir);
  }
});

test("伪通过：verification 声称 passed 但实际有失败时拒绝", () => {
  const { stateDir, summary } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    summary.verification = "passed";
    assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 }));
  } finally {
    cleanup(stateDir);
  }
});

test("零测试：expectedTests=0 时拒绝", () => {
  const stateDir = mkdtempSync(join(tmpdir(), "order-checks-zero-"));
  try {
    assert.throws(() => verifyEvidence({}, { stateDir, expectedTests: 0, expectedFailed: 0 }));
  } finally {
    cleanup(stateDir);
  }
});

test("报告字节篡改：修改报告字节后 sha256/字节数不一致时拒绝", () => {
  const { stateDir, summary, reportsDir, file } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    writeFileSync(join(reportsDir, file), Buffer.from("tampered"));
    assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 }));
  } finally {
    cleanup(stateDir);
  }
});

test("报告 invocation 错配：report.invocation 与 evidence 不同时拒绝", () => {
  const { stateDir, summary, reportsDir, file, report, evidence } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    report.invocation = { ...report.invocation, callId: "call-other" };
    const bytes = Buffer.from(JSON.stringify(report));
    writeFileSync(join(reportsDir, file), bytes);
    evidence.report.bytes = bytes.length;
    evidence.report.sha256 = sha256(bytes);
    assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 }));
  } finally {
    cleanup(stateDir);
  }
});

test("counts 错配：evidence.counts 与预期不同时拒绝", () => {
  const { stateDir, summary, evidence } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    evidence.counts = { discovered: 2, executed: 2, passed: 2, failed: 0, skipped: 0 };
    assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 }));
  } finally {
    cleanup(stateDir);
  }
});

test("时间逆序：endedAtMillis 早于 invocation.startedAtMillis 时拒绝", () => {
  const { stateDir, summary, reportsDir, file, report, evidence } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    report.endedAtMillis = 500;
    evidence.endedAtMillis = 500;
    const bytes = Buffer.from(JSON.stringify(report));
    writeFileSync(join(reportsDir, file), bytes);
    evidence.report.bytes = bytes.length;
    evidence.report.sha256 = sha256(bytes);
    assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 }));
  } finally {
    cleanup(stateDir);
  }
});

test("symlink：报告是符号链接时拒绝", () => {
  const { stateDir, summary, reportsDir, file } = buildFixture({ expectedTests: 2, expectedFailed: 1 });
  try {
    // Replace the real file with a symlink pointing to a copy outside reports.
    const external = join(stateDir, "external.json");
    writeFileSync(external, "{}");
    rmSync(join(reportsDir, file));
    symlinkSync(external, join(reportsDir, file));
    assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 1 }));
  } finally {
    cleanup(stateDir);
  }
});

test("模型错配：assistant model 非 deepseek-flash 时拒绝", () => {
  const events = buildEvents({ model: "other-model" });
  assert.throws(() => verifyAgentEvents(events, { workspace, writable: false, shell: true }));
});

test("缺失 tool 结果：缺少 tool_execution_end 时拒绝", () => {
  const events = buildEvents();
  events.splice(1, 1); // drop the end event for call-1
  assert.throws(() => verifyAgentEvents(events, { workspace, writable: false, shell: true }));
});

test("重复 tool ID：重复 toolCallId 时拒绝", () => {
  const events = buildEvents({ tools: [
    { name: "read", args: { path: "src/a.mjs" }, isError: false },
    { name: "read", args: { path: "src/a.mjs" }, isError: false },
  ] });
  // Both calls have complete results. Only their identities are duplicated.
  events[2].toolCallId = "call-1";
  events[3].toolCallId = "call-1";
  assert.throws(
    () => verifyAgentEvents(events, { workspace, writable: false, shell: true }),
    /重复的 toolCallId/,
  );
});

test("缺 required read：未实际读取必需路径时拒绝", () => {
  const events = buildEvents();
  assert.throws(() =>
    verifyAgentEvents(events, { workspace, writable: false, shell: true, requiredReads: ["src/missing.mjs"] }),
  );
});

test("缺 required bash：未实际执行必需命令时拒绝", () => {
  const events = buildEvents();
  assert.throws(() =>
    verifyAgentEvents(events, { workspace, writable: false, shell: true, requiredBash: ["npm run build"] }),
  );
});

test("只读越权：writable=false 时出现 edit 调用拒绝", () => {
  const events = buildEvents({
    tools: [{ name: "edit", args: { path: "src/a.mjs" }, isError: false }],
  });
  assert.throws(() => verifyAgentEvents(events, { workspace, writable: false, shell: true }));
});

test("bash 失败允许：bash isError=true 仍通过验证", () => {
  const events = buildEvents({
    tools: [
      { name: "read", args: { path: "src/a.mjs" }, isError: false },
      { name: "bash", args: { command: "npm test" }, isError: true },
    ],
  });
  const result = verifyAgentEvents(events, {
    workspace,
    writable: false,
    shell: true,
    requiredReads: ["src/a.mjs"],
    requiredBash: ["npm test"],
  });
  assert.equal(result.answer, "完成");
  assert.equal(result.tools.length, 2);
  assert.equal(result.tools[1].isError, true);
});

test("read 出错则拒绝", () => {
  const events = buildEvents({
    tools: [{ name: "read", args: { path: "src/a.mjs" }, isError: true }],
  });
  assert.throws(() => verifyAgentEvents(events, { workspace, writable: false, shell: true }));
});

test("越界读取拒绝：read 路径越出 workspace 时拒绝", () => {
  const events = buildEvents({
    tools: [{ name: "read", args: { path: "../../etc/passwd" }, isError: false }],
  });
  assert.throws(() => verifyAgentEvents(events, { workspace, writable: false, shell: true }));
});

test("任务选择、当前执行和最后一轮状态不一致时拒绝", () => {
  const { stateDir, summary } = buildFixture({ expectedFailed: 0 });
  try {
    for (const mutation of [
      value => { value.selectedTaskId = "wrong-task"; },
      value => { value.execution = "CANCELLED"; },
      value => { value.history[0].verification = "failed"; },
      value => { value.history[0].matchesCurrent = false; },
      value => { value.history[0].reportValid = false; },
      value => { value.unknowns = [{}]; },
    ]) {
      const changed = structuredClone(summary);
      mutation(changed);
      assert.throws(() => verifyEvidence(changed, { stateDir, expectedTests: 2, expectedFailed: 0 }));
    }
  } finally {
    cleanup(stateDir);
  }
});

test("文件级报告不能隐藏取消、TODO、负计数或失败状态", () => {
  const { stateDir, summary, report, evidence, file, reportsDir } = buildFixture({ expectedFailed: 0 });
  try {
    for (const mutation of [
      value => { value.cancelled = 1; },
      value => { value.todo = 1; },
      value => { value.success = false; },
      value => { value.failed = -1; },
    ]) {
      const changed = structuredClone(report);
      const output = JSON.parse(changed.result.output);
      mutation(output.summaries[0]);
      changed.result.output = JSON.stringify(output);
      const bytes = Buffer.from(JSON.stringify(changed));
      writeFileSync(join(reportsDir, file), bytes);
      evidence.report.bytes = bytes.length;
      evidence.report.sha256 = sha256(bytes);
      assert.throws(() => verifyEvidence(summary, { stateDir, expectedTests: 2, expectedFailed: 0 }));
    }
  } finally {
    cleanup(stateDir);
  }
});

test("工具结束事件必须具有对应名称、顺序和错误标记", () => {
  for (const mutation of [
    value => { value[1].toolName = "write"; },
    value => { [value[0], value[1]] = [value[1], value[0]]; },
    value => { delete value[1].isError; },
    value => { value.splice(2, 0, { ...value[1] }); },
    value => { value.splice(2, 0, { ...value[1], toolCallId: "unknown" }); },
  ]) {
    const changed = buildEvents();
    mutation(changed);
    assert.throws(() => verifyAgentEvents(changed, { workspace, shell: true }));
  }
});

test("没有 Shell 权限时 Bash 调用必须被拒绝", () => {
  assert.throws(() => verifyAgentEvents(buildEvents(), { workspace }));
});

test("订单夹具从十八项真实测试中一项通过、十七项失败开始", () => {
  const fixture = fileURLToPath(new URL("../examples/order-checks/fixture/", import.meta.url));
  const result = spawnSync(process.execPath, ["--test", "--test-reporter=tap", "order.check.mjs"], {
    cwd: fixture, encoding: "utf8", timeout: 15_000,
    env: { PATH: process.env.PATH, LANG: process.env.LANG },
  });
  assert.equal(result.error, undefined);
  assert.equal(result.signal, null);
  assert.equal(result.status, 1);
  assert.match(result.stdout, /^# tests 18$/m);
  assert.match(result.stdout, /^# pass 1$/m);
  assert.match(result.stdout, /^# fail 17$/m);
  assert.match(result.stdout, /^# skipped 0$/m);
});
