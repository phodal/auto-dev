# 真实模型多轮订单编码验收

这个本地应用场景让 AutoDev CLI 分阶段修复订单报价工程。模型调用固定使用 `deepseek-flash`。文件、Git、JVM、Node 测试进程、工具回执和 SQLite 会话均为真实实现。夹具没有连接订单、支付或生产服务。

## 运行

需要 macOS 或 Linux、JDK 17 或 21、Git 和[仓库指定的 Node](../../.node-version)。先在仓库根目录构建 CLI，再显式执行付费流程。

```sh
./gradlew :cli:installDist
node examples/order-checks/flash.mjs --live
```

密钥取自 `DEEPSEEK_API_KEY` 或 macOS 钥匙串中当前用户的 `AutoDev4 DeepSeek API Key`，只传入真实 Agent 进程环境。默认测试与 CI 不运行付费命令。所有执行都有超时，没有自动切换模型或无限重试。最多五次 CLI prompt 调用，其中边界测试失败时允许一次额外修复，每次 Agent 内部可以请求多轮模型响应及工具。边界修复后仍失败会直接停止，不重置预算继续尝试。

Shell 授权只在第一轮实现时开放，任务要求执行 `node --test order.check.mjs`。Shell 授权属于工具能力控制，无法提供系统沙箱隔离，模型实际执行的命令在回合结束后核验。只在可信本机环境中运行，不能用于隔离恶意代码、插件或模型。密钥不写入任务文本或原始事件文件，输出和本地产物会检查是否包含该密钥。

## 验收步骤

1. 复制[故障夹具](fixture/README.md)，建立独立 Git 仓库和 SQLite 状态目录。18 项真实测试中，起点应为 1 项通过、17 项失败。
2. 第一轮只允许修改 `src/money.mjs`。Agent 读取规格、源码和测试，修复金额解析，实际通过 Bash 工具运行测试并收到失败。外部独立 runner 再确认 12 项通过、6 项失败。测试与报价模块保持原字节。
3. 新 JVM 续接同一 SQLite 会话，读取冻结的失败报告，只修改 `src/order.mjs`。这一轮关闭 Shell 权限，检查由外部独立进程执行，预期 18/18 通过。
4. 外部宿主增加 [11 项边界测试](edge.check.mjs)，包含 1,010 组普通订单和 10,100 组安全整数极值订单与独立 BigInt 计算的对照。如果发现失败，只允许同一会话额外修复一次。基础与边界测试均需重新通过，历史失败保留。
5. 再开新 JVM，在不调用工具的情况下取回第一轮的随机会话标签。只读重查必须返回相同证据，相同 requestId 重放必须返回原检查记录。
6. 创建新工作区、SQLite 数据库和独立只读 CLI。Reviewer 实际读取规格、两份源码、两组测试、补丁、摘要和原始报告。审查目录与实现目录均不得变化。审查结论由人复核。

第二轮的 `failure-report.json` 和可选的 `edge-failure-report.json` 是外部宿主从检查报告复制的只读输入，保留在最终工作树版本中。它们没有被模型创建或修改，也不属于生产工程源码。每轮检查都有不同请求编号和产物版本。旧记录保留原始报告，当前工作树变化时正确标记为 `artifact_mismatch`。

## 结果与独立核对

输出在 `build/order-checks/live-…`，命令首行打印路径。

- `before.json`、`partial.json`、`after.json` 保存前三轮证据，`edges-before.json`、`edges-after.json` 与 `final.json` 保存边界与最终基础验证。原始报告在 `state/reports/`。`verify.mjs` 独立校验调用身份、文件名、字节数、SHA-256、退出码、测试计数、执行时间与当前版本关联。
- `money-tools.json`、`order-tools.json`、`continue-tools.json`、`review-tools.json` 是实际工具调用。`agent-test-output.txt` 保存 Agent 第一轮收到的失败输出。`continue.md` 是重开会话后的回复。
- `review.md` 是独立审查意见，`review/` 保留其实际读取材料。`result.json` 汇总结果，所有 Acceptance 均为 `not_assessed`。
- `*-task.md` 保留各阶段任务。完整模型事件不单独导出，SQLite 中仍有持久化会话与工具历史，应按源码和会话资料保护这些目录。

25 项离线测试覆盖证据验证器、工具事件验证器和故障夹具起点，通过以下命令运行，不读取密钥或调用模型。

```sh
node --test conformance/order-checks.test.mjs
```

产物版本由 [`GitCheckInputs`](../../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/GitCheckInputs.kt) 按 Git 提交和工作树文件内容计算。边界修复后重新执行基础检查和边界检查，并要求两份证据的 `artifact` 完全相同。

此流程验证同机新进程续聊和按失败报告修复。进程崩溃、取消及 SSE 重连由[可恢复检查示例](../recoverable-checks/README.md)单独验收。跨机器 Worker、远端进程结果核对、冷节点重建和移动真机不在此流程内。
