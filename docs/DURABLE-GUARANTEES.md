# Durable 保证与验收基线

A 阶段历史基线来自 `autodev4` 的 `5d8cefd38`。当前受管会话见[云端运行时](CLOUD-RUNTIME.md)，下文按阶段保留验证记录。Pi 上游对照覆盖另见[兼容性记录](CONFORMANCE.md)。

## 如何判断一次运行

- **执行**沿用 `TaskStatus`。`COMPLETED` 只表示任务结束。`RUNNING` 的 `AT_MOST_ONCE` 任务失去执行者后会进入 `INTERRUPTED`。未获得结果的回执仍为 `Unknown`。
- **验证**需要本次真实检查的报告、执行数量和对应的产物版本。此基线没有为模型文本或退出码赋予验证结论。
- **接受**需要单独的人工或业务决定。本次没有录入接受决定。

`TaskRecord` 按会话和任务 ID 定位。回执键包含会话、attempt 和 call。Durable 工具使用稳定的操作命名空间，签名包含主体、目标、工作区、工具、版本、效果和规范化参数。重启不得通过另换操作 ID 来规避 `Unknown`。`requestId` 标识一次提交，不能代替工具回执。

## 后端与恢复范围

| 后端 | 已执行的存储检查 | 同机重启与 Host 重建 | 冷节点和外部执行状态 |
|---|---|---|---|
| Memory | 租约过期、旧写者拒绝、事务回滚、任务协调和文档 | 同一进程内复用存储对象，进程退出即丢失 | 无跨进程存储保证 |
| SQLite | WAL 重开、事务回滚、回执冲突与 Unknown、租约交接、等待状态 | 子 JVM 在持有租约时硬退出，父 JVM 重新打开同一文件并显式调用 `resume()`。另有同机 Host 正常关闭和重开测试 | 没有证明跨机器访问 SQLite、冷节点自动创建 Host 或外部进程去重 |
| PostgreSQL | 真实实例验证事务内日志、回执、任务、memo、提交记录和交接后拒绝旧写者。无连接配置时仅验证 DDL，实例用例显式跳过 | `SupervisorCrashTest` 使用真实数据库与子 JVM 硬退出，另一 JVM 根据持久化配置和注入的工厂重建 Host | 未验证跨机器接管和远端 Worker 状态恢复 |
| 文件目录 | `SessionDirectory` 文件锁、分支日志、intent/result 回执和重开 | 真实 CLI 子进程和 Shell。外部效果后强杀，重开后仍保留未决 intent，计数文件只追加一次 | 没有 `DurableStore` 的任务协调、租约和事务文档保证 |

本地 Gateway 对已注册 Host 调用 `resumeIfNeeded()`。受管会话使用单独的鉴权入口，Supervisor 可在没有预注册 Host 时受理和恢复。无 Host 时接管路径获取租约、调用 `resumeUnfinished()` 后释放租约。后者可以修正任务状态，无法凭空恢复模型、授权器、工作区和进程。

Worker 把 invocation 状态、输入摘要、起止时间、退出码和输出摘要写入 SQLite。进程内仍按 invocation ID 跟踪正在运行的任务以便取消。重启后，原先 `RUNNING` 的记录变为显式 `UNKNOWN`。取消接口返回代表收到取消请求。实际进程是否退出需另行观察。现有同机独立 Worker 进程测试覆盖并发拒重、取消后的延迟效果、断开连接，以及重启后查询到 `UNKNOWN`。

## 证据索引

下表按可在 JUnit XML 中检索的类及方法命名。`conformance/check-durable-baseline.py` 逐项核对关键用例的发现和执行状态，漏跑、重复、失败或必需用例跳过均返回非零。

| 不变量 | 证据与限制 |
|---|---|
| 单次 claim 与旧写者拒绝 | `StoreTaskRunnerTest.onlyOneConcurrentClaimReservesThePhase`、`MemoryDurableStoreTest.expiredLeaseCanBeTakenOverAndTheOldWriterIsFenced`、`SqliteDurableStoreTest.expiredLeaseAllowsHandoff` |
| 取消和迟到完成 | `StoreTaskRunnerTest.aLateCheckpointOrResultCannotResurrectACancelledTask`、`interruptIsIdempotentAndCannotOverwriteCancellationOrCompletion`。覆盖有序交错、重复中断和终态保持 |
| 任务完成与文档 | `StoreTaskRunnerTest.completionCommitsDocumentWritesWithTheTaskBoundary` 检查内存存储成功提交后的共同可见性。此用例没有注入文档写入失败，也没有测试 JDBC 后端的回滚 |
| 信号、计时器和 join | `StoreTaskRunnerTest.signalBeforeParkIsDurableAndDoesNotReplaceTheFirstPayload`、`aParkedUnsafeTaskSurvivesRecoveryAndWakesAtItsDeadline`、`allAndAnyJoinsWakeInsideTheChildsCompletionCommit` |
| 未知副作用 | `SqliteDurableStoreTest.receiptUnknownAndConflictSurviveRestart`、`SessionDirectoryTest.unstartedClaimCanBeReleasedAndUnknownIntentsSurviveRestart`。`SqliteSessionTest.killedProcessReplaysReadAndDoesNotRepeatWriteOrProcess` 的子进程预置未完成记录，未真正执行该次写入。文件后端的 `conformance/cli-recovery.test.mjs` 另有真实 Shell 和 `SIGKILL` 验证 |
| 提交重试 | `DurableRecoveryTest.requestIdReturnsTheOriginalSubmissionWithoutASecondRun`、`GatewayTest.submitIsIdempotentForTheSameRequestId` 验证同一提交只调用一次模型。原有用例未断言重试返回原始 attempt、原始结果或取消状态 |
| 重连游标 | `GatewayTest.lateJoinWatchSendsSnapshotThenDeltaAndReconnectsFromAfterSeq` 在 Ktor 测试宿主内验证 snapshot、delta 与单次重连。同一 journal 游标下的纯分支切换需要单独确认 |
| 真实 Worker | `WorkerProcessTest.duplicateLiveInvocationIsRejectedAndCannotHideTheFirstCancellationTarget` 检查正在执行的重复 ID，`disconnectedWorkerDoesNotFallBackToTheLocalWorkspace` 检查断连。`WorkerInvocationRestartTest.restartMakesAnInFlightInvocationExplicitlyUnknown` 在杀掉 Worker 后重启，查询到进行中的调用为 `UNKNOWN` |
| PostgreSQL | `PostgresContractTest.schemaDeclaresLeaseJournalReceiptMemoAndTaskTables` 检查 DDL。`livePostgresHonorsFencingAndIdempotentSubmissionWhenConfigured` 需真实连接。它写入并读回一次提交，未对重试进行第二次写入 |

## A 阶段复现的响应重放缺陷（已在 B 阶段修复）

在隔离快照的 `DurableRecoveryTest` 中，受控模型依次返回 `answer-1`、`answer-2`。先执行 `prompt("first", "req-1")`，再执行 `prompt("second", "req-2")`，最后重试第一条。模型只执行两次，但重试返回的 attempt ID 变成 `req-1`，最后一条消息变成 `answer-2`。预期为第一次调用的 attempt ID 和 `answer-1`。专项复现退出码为 1，发现 1、执行 1、失败 1，未计入下方原有套件。原始结果重放的回归见下文 B 阶段。

## 复现与报告

以下命令从仓库根目录运行。环境为 macOS arm64、JDK 21、Gradle Wrapper 9.8.1、Kotlin 2.5.0。数据库验证使用独立的本机 PostgreSQL 17.11 临时实例。使用临时数据库，避免在业务数据上运行集成测试。

```sh
./gradlew :durable:jvmTest --tests '*StoreTaskRunnerTest.interruptIsIdempotentAndCannotOverwriteCancellationOrCompletion' --rerun-tasks
# Save the focused XML before running the full suite, which replaces it.
mkdir -p build/focused
cp durable/build/test-results/jvmTest/TEST-*StoreTaskRunnerTest.xml build/focused/

env -u AUTODEV_POSTGRES_URL ./gradlew --configuration-cache --max-workers=4 \
  :storage-postgres:test --rerun :durable:jvmTest --rerun :storage-sqlite:test --rerun \
  :gateway:test --rerun :worker:test --rerun :host:jvmTest --rerun :cli:test --rerun :cli:installDist
python3 conformance/check-durable-baseline.py

# With AUTODEV_POSTGRES_URL set to a disposable database in the environment.
./gradlew --configuration-cache :storage-postgres:test :gateway:test
python3 conformance/check-durable-baseline.py --require-postgres

npm ci --prefix conformance --ignore-scripts --no-audit --no-fund
node --test --test-timeout=60000 conformance/architecture.test.mjs conformance/acp.test.mjs \
  conformance/cli-acp.test.mjs conformance/cli-recovery.test.mjs
```

每个模块的 XML 位于 `<module>/build/test-results/<task>/TEST-*.xml`，HTML 位于 `<module>/build/reports/tests/<task>/index.html`。JVM 的 KMP 任务使用 `jvmTest`，JVM 独立模块使用 `test`。逐次保留报告，避免后续命令覆盖上次验证。

| 本地验证 | 退出码 | 发现 | 执行 | 通过 | 跳过 |
|---|---:|---:|---:|---:|---:|
| 修复前定点筛选 | 1 | 0 | 0 | 0 | 0 |
| 修复后定点筛选 | 0 | 1 | 1 | 1 | 0 |
| 七模块 JVM，未提供数据库 | 0 | 321 | 320 | 320 | 1 |
| PostgreSQL，连接临时实例，每次 | 0 | 2 | 2 | 2 | 0 |
| Durable，共享测试每个目标 | 0 | 25 | 25 | 25 | 0 |
| Node 架构、ACP 与文件后端恢复 | 0 | 15 | 15 | 15 | 0 |

定点 XML 的 `testcase` 为 `cc.unitmesh.autodev.durable.StoreTaskRunnerTest` 下的 `interruptIsIdempotentAndCannotOverwriteCancellationOrCompletion[jvm]`。原类从 15 项增加到 16 项。Durable 共享测试分别在 JVM、JS Node、Wasm Node、Android Host 和 iOS arm64 模拟器中运行，另编译 iOS arm64 测试源码。各组有重复用例，不合计为独立场景。

数据库用例未配置连接时，修复前提前返回，XML 错误显示通过。修复后以 JUnit assumption 标记跳过。真实数据库验证连续运行两次，第二次复用 Gradle 配置缓存，临时库中的 `submissions` 行数从 1 增至 2。Gradle 只把是否启用真实数据库作为测试输入，启用时禁用测试结果缓存和增量跳过。`--require-postgres` 会拒绝缺报告和跳过，不会启动数据库或补跑测试。

本次还构建了五个 JVM 模块及 CLI 发行物。模型为本地受控夹具，真实数据库、真实 JVM/Shell 子进程与内存后端分开记录。本次未运行付费模型、移动真机或跨机器 Worker。模拟器构建有 Kotlin/Native 链接警告，执行结果以 XML 为准。

## B 阶段故障恢复验收

本节更新上面的 A 阶段历史基线。`ExecutionHost` 会把提交、原始 attempt 和活动指针一起写入事务，结束时核对归属再保存该次 `RunResult`。`completed` 和 `cancelled` 的同一输入可重放，忙时重复提交或复用 ID 传入不同文本返回冲突。不能核对的已执行旧记录需要人工处理。旧版仅写入 pending、分支未前进且没有任务或回执痕迹的情况仍可首次派发。

| 场景 | 本地证据与当前保证 |
|---|---|
| 写入前、写入后回执落盘前硬退出 | `SqliteEffectCrashTest` 的子 JVM 在两种边界用 `halt(137)` 退出。父进程换租约、重建 Host，外部计数分别保持 0 次和 1 次。两种情况下都只知道已占用操作，均保留 Unknown |
| 提交成功后响应丢失 | `lostResponseReplaysCommittedSubmissionAcrossProcesses` 与 `completedRequestRetainsItsAttemptAndAnswerAfterNextTurn` 核对原 attempt、原结果和模型调用次数。`staleSubmissionReadCannotReplaceAnAlreadyCommittedAnswer` 验证读取后另一事务先提交的交错 |
| 取消及迟到完成 | `aCancelledOwnerCannotBeRevivedByTheHostFinallyBlock` 和 `repeatedPromptAfterCancellationReturnsTheSameCancelledResultWithoutReRunningTheModel` 核对 CANCELLED、aborted 以及返回值。独立 Worker 的测试分开检查取消 HTTP 204、PID 退出与迟到文件 |
| 过期接管 | PostgreSQL 17 使用两个连接、可控时钟和新 fencing token。旧写者不能写入，新连接读回同一会话的 journal、回执、任务、memo、文档和提交。CI 启动临时数据库，检查脚本拒绝跳过 |
| SSE 断线 | `Last-Event-ID` 为 `journalSeq:revision`，优先于查询参数。`seq` 按行递增，`revision` 按会话修改递增。先读高水位再取未见行。只有选择变化仍发送 selection，旧的纯数字 ID 和 `afterSeq` 会重新发送当前选择。越界回到快照 |
| 恢复时文件已变、空检查伪成功 | [真实文件夹具](../conformance/fixtures/checks/README.md) 在临时目录实测两项失败、修复后两项通过、空脚本退出 0。B 只建立输入和基准，证据关联与验证投影由后续阶段验收 |

未知写入和进程调用按同一会话的持久化工具名与最终参数核对。换 Host、换 call ID 或显式补全相同默认值都不能再次执行，参数不同的操作仍可正常执行。无法推断语义等价的任意不同 Shell 命令。未实现冷节点自动重建或跨机器 Worker 结果核对。Worker 的运行中去重仍限进程内。

```sh
# 需要 PATH 中的 PostgreSQL 17 工具，或 Homebrew postgresql@17。脚本启动临时回环实例并在退出时清理。
bash docs/test-scripts/autodev4-postgres-check.sh
python3 conformance/check-durable-baseline.py --require-postgres
```

本地 macOS arm64 运行 12 模块 JVM 测试，XML 发现 962 项，全部通过。关键契约 35 项均已发现并执行。Host 和 Durable 在 Android Host、JS Node、Wasm Node、iOS arm64 模拟器各执行 119 项，Code Mode 另有 6 项 JS Node 测试。不同目标重复执行共享用例。Node 全量 1,043 项和 Chrome 3 项通过。Pi 固定版本主组、Schema、补充组分别通过 2,514、8,746、666 项，分别跳过 4、2、5 项。模型夹具与真实模型分开验证，`docs/test-scripts/autodev4-deepseek-smoke.py` 使用 DeepSeek Flash 完成读写、Shell、SQLite 跨 JVM 重开和凭据检查。未运行移动真机及跨机器 Worker。

## C 和 D 阶段的执行证据与验证投影

[检查命令与独立核对方法](CHECKS.md)给出可复现的失败、修改、通过及 JSON 导出流程。当前适用范围是本机 JVM、Git 文件副本、SQLite 和一个 Node 测试适配器。新的可信检查适配器可实现 `CheckRunner`，由宿主显式注入并授权。模型文本和普通 Shell 返回值都不会变成验证结果。

| 边界 | 可核对的测试 |
|---|---|
| 任务、回执和证据引用在同一提交中生效 | `StoreTaskRunnerTest` 在内存验证正确签名、错误签名、迟到完成和跨会话引用。`CheckExecutionTest` 用 SQLite 重开和回滚。`PostgresContractTest` 在启用真实数据库时验证同一边界并重新连接读回 |
| 新版本与失效报告 | `GitCheckInputsTest` 验证内容、执行位、删除、未跟踪路径和复制隔离。`CheckEvidenceTest` 验证缺失、互换、篡改以及身份不符。`NodeTestRunnerTest` 验证真实 Node 回调、跳过和空文件 |
| 查询、重放和取消 | `SqliteDurableStoreTest` 验证 WAL 中同一读事务不会混入下一次提交。`conformance/cli-checks.test.mjs` 从发行物启动多个 JVM，核对版本变化、报告哈希、进程退出和一次外部效果 |

PostgreSQL 在这里验证的是存储事务。CLI 检查只支持 SQLite。文件会话没有原子证据提交能力。本轮没有增加冷节点自动重建或跨机器 Worker 的外部结果核对。

## E 阶段的同机恢复与独立核对

在干净检出中运行 `./gradlew :gateway:recoverableChecks`，依赖和每个场景的独立复核命令见[参考工程](../examples/recoverable-checks/README.md)。五个场景都通过授权的直接工具编辑真实文件，并保留第一次失败的报告和一次修复的持久预算。故障场景使用受控模型。

| 检查对象 | 可独立核对的事实 |
|---|---|
| SQLite 与 Host | 编辑生效后、回执提交前子进程硬退出。不同 JVM 按原请求和尝试编号恢复。原编辑任务为 `INTERRUPTED`，编辑只调度一次，回执仍未知。新测试可通过，整体保持 `inconclusive` |
| 取消 | 收到真实 Node PID 后发送 SIGTERM，等待 CLI 和 Node 退出并观测连接关闭。检查任务为 `CANCELLED`，外部计数为一次。使用不同请求编号重试也会被拒绝 |
| Gateway | 真实回环 HTTP 客户端从非空快照断开，携带 `Last-Event-ID` 重连。按 SQLite 原始日志核对连续的新增行和选中叶节点 |
| 真实模型 | 独立的 `flash.mjs` 仅使用 DeepSeek Flash。实现与审查使用不同会话、进程和状态目录。真实模型不参与默认故障测试 |

该示例不启动 PostgreSQL 或远端 Worker。PostgreSQL 存储实测、同机重启、跨机器恢复和移动真机须分开报告。

## 受管会话与工作流

- `DurableWorkflowTest` 和 `WorkflowSqliteTest` 覆盖版本与审批前缀、固定截止时间、租约接管、证据回滚和未知写入。
- `DurableModelRequestsTest` 和 `GatewayBoundaryTest` 验证恢复时复用模型任务，已完成提交重复接管不增加模型调用与对话记录。
- `InboxContractTest` 在内存、双连接 SQLite 与 PostgreSQL 核对并发受理、队首顺序、旧写者拒绝与事务回滚。`SupervisorCrashTest` 在 SQLite 和真实 PostgreSQL 上分别覆盖模型执行中、Host 提交后两个硬退出位置。
- `SessionSupervisorTest` 和 `CloudGatewayTest` 覆盖停服交接、同批写入、分支变化、请求级审批、身份检查及未知回执阻塞。后续命令不能越过暂停的队首。
- `bash docs/test-scripts/autodev4-postgres-check.sh` 后运行 `python3 conformance/check-durable-baseline.py --require-postgres`。缺少数据库配置时，三个真实 PostgreSQL 用例会被标记跳过。真实模型、独立 Worker 重启与回环 HTTP 验证见[oMLX 实验](test-scripts/autodev4-cloud-lab/README.md)。
