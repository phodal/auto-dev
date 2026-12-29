package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Operation
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.jvm.CheckObservation
import cc.unitmesh.autodev.host.jvm.LocalChecks
import cc.unitmesh.autodev.host.jvm.NodeTestRunner
import cc.unitmesh.autodev.host.jvm.VerificationStatus
import cc.unitmesh.autodev.host.jvm.VerificationSummary
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.PrintStream

// The host owns @Serializable for the summary; defaults are encoded so every field stays visible.
private val CHECK_JSON = Json { encodeDefaults = true }

// Must match the host's check tool name; the CLI does not see the host internal constant.
private const val CHECK_TOOL_NAME = "autodev.check"

/**
 * Runs one offline check command and returns its process status.
 * Errors propagate so the caller reports and maps them.
 */
internal suspend fun runChecks(cli: CheckArguments, out: PrintStream, shutdown: CliShutdown): Int {
    val binding = ExecutionBinding(
        principal = System.getProperty("user.name"),
        sessionId = cli.session,
        target = "local-jvm",
        workspace = cli.workspace.toRealPath().toString(),
    )
    val checks = LocalChecks(cli.home, binding)
    val summary = if (cli.run) runChecked(cli, checks, binding, shutdown) else checks.show()
    if (cli.json) out.println(CHECK_JSON.encodeToString(summary))
    else renderCheckSummary(summary, out)
    return when {
        !cli.run -> 0
        summary.verification == VerificationStatus.PASSED -> 0
        summary.verification == VerificationStatus.FAILED -> 1
        else -> 3
    }
}

private suspend fun runChecked(
    cli: CheckArguments,
    checks: LocalChecks,
    binding: ExecutionBinding,
    shutdown: CliShutdown,
): VerificationSummary = coroutineScope {
    val runner = NodeTestRunner(checkNotNull(cli.file))
    val requestId = checkNotNull(cli.requestId)
    val runnerName = runner.name
    val runnerCommand = runner.command
    val authorizer = Authorizer { operation ->
        if (isCheckOperation(operation, binding, runnerName, runnerCommand)) Permission.Allow
        else Permission.Deny(label("checkDenied"))
    }
    val work = async(Dispatchers.IO, start = CoroutineStart.LAZY) { checks.run(requestId, runner, authorizer) }
    val target = object : CliShutdownTarget {
        override fun liveHosts(): List<ExecutionHost> = emptyList()
        override fun closeForShutdown() {
            // The shutdown hook already bounds this wait. Let the child stop Node and settle its receipt.
            if (!work.isCompleted) runBlocking { work.cancelAndJoin() }
        }
    }
    shutdown.hold(target).use { work.await() }
}

/** Only the exact offline check operation may run a process from this CLI. */
private fun isCheckOperation(
    operation: Operation,
    binding: ExecutionBinding,
    runnerName: String,
    command: List<String>,
): Boolean {
    if (operation.binding != binding) return false
    if (operation.effect != Effect.PROCESS) return false
    if (operation.toolName != CHECK_TOOL_NAME) return false
    val arguments = operation.arguments
    if (arguments["runner"] != JsonPrimitive(runnerName)) return false
    return arguments["command"] == JsonArray(command.map(::JsonPrimitive))
}

/** Renders the summary for humans. Every value passes through terminal(). */
internal fun renderCheckSummary(summary: VerificationSummary, out: PrintStream) {
    fun line(text: String) = out.println(terminal(text))
    val selected = summary.history.lastOrNull { it.taskId == summary.selectedTaskId }
    line("会话 ${summary.sessionId}    任务 ${summary.execution ?: "无"}    验证${statusText(summary.verification)} (${summary.reason})    业务验收未评估")
    line("当前版本 ${summary.artifact?.sha256 ?: "不可用"}")
    for (row in summary.history) {
        val call = row.invocation
        val mark = if (row === selected) "*" else " "
        line("$mark 第 ${call?.ordinal ?: "?"} 轮  ${call?.runner ?: "未知检查"}  ${row.execution ?: "未知"}  " +
            "${statusText(row.verification)} (${row.reason})  ${countsText(row)}")
        line("  版本 ${call?.artifact?.sha256 ?: "不可用"}  报告 ${row.evidence?.report?.file ?: "无"}")
    }
    for (unknown in summary.unknowns) {
        line("结果未知  ${unknown.tool ?: "未知工具"}  ${unknown.attemptId}  ${unknown.callId}")
    }
}

private fun countsText(row: CheckObservation): String {
    val counts = row.evidence?.counts ?: return "无测试报告"
    return "发现=${counts.discovered} 执行=${counts.executed} 通过=${counts.passed} " +
        "失败=${counts.failed} 跳过=${counts.skipped}"
}

private fun statusText(status: VerificationStatus): String = when (status) {
    VerificationStatus.NOT_RUN -> "未运行"
    VerificationStatus.PASSED -> "通过"
    VerificationStatus.FAILED -> "失败"
    VerificationStatus.INCONCLUSIVE -> "无法判定"
}
