# Durable 保证与验收基线

基于 `autodev4` 合并提交 `5d8cefd38`。这里记录 AutoDev 的本地测试。Pi 上游对照覆盖另见[兼容性记录](CONFORMANCE.md)。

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
| PostgreSQL | 真实实例验证事务内日志、回执、任务、memo、提交记录和交接后拒绝旧写者。无连接配置时仅验证 DDL，实例用例显式跳过 | 现有实例测试在同一进程内读回。未验证 Host 跨进程重建 | 未验证冷节点自动续跑和远端 Worker 状态恢复 |
| 文件目录 | `SessionDirectory` 文件锁、分支日志、intent/result 回执和重开 | 真实 CLI 子进程和 Shell。外部效果后强杀，重开后仍保留未决 intent，计数文件只追加一次 | 没有 `DurableStore` 的任务协调、租约和事务文档保证 |

Gateway 只在已注册 Host 的情况下调用该 Host 的 `resume()`。无 Host 时接管路径获取租约、调用 `resumeUnfinished()` 后释放租约。后者可以修正任务状态，无法凭空恢复模型、授权器、工作区和进程。

Worker 在进程内按 invocation ID 记录运行中的任务，结束时删除。取消接口返回代表收到取消请求。实际进程是否退出需另行观察。现有同机独立 Worker 进程测试覆盖并发拒重、取消后的延迟效果和断开连接，无跨重启的外部结果查询保证。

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
| 真实 Worker | `WorkerProcessTest.duplicateLiveInvocationIsRejectedAndCannotHideTheFirstCancellationTarget` 检查正在执行的重复 ID，`disconnectedWorkerDoesNotFallBackToTheLocalWorkspace` 检查断连。没有证明进程重启后仍能去重 |
| PostgreSQL | `PostgresContractTest.schemaDeclaresLeaseJournalReceiptMemoAndTaskTables` 检查 DDL。`livePostgresHonorsFencingAndIdempotentSubmissionWhenConfigured` 需真实连接。它写入并读回一次提交，未对重试进行第二次写入 |

## 已复现的响应重放缺陷

在隔离快照的 `DurableRecoveryTest` 中，受控模型依次返回 `answer-1`、`answer-2`。先执行 `prompt("first", "req-1")`，再执行 `prompt("second", "req-2")`，最后重试第一条。模型只执行两次，但重试返回的 attempt ID 变成 `req-1`，最后一条消息变成 `answer-2`。预期为第一次调用的 attempt ID 和 `answer-1`。专项复现退出码为 1，发现 1、执行 1、失败 1，未计入下方原有套件。该缺陷影响响应核对，需在故障恢复阶段修复。

## 复现与报告

以下命令从 `autodev4/` 运行。环境为 macOS arm64、JDK 21、Gradle Wrapper 9.8.1、Kotlin 2.5.0。数据库验证使用独立的本机 PostgreSQL 17.11 临时实例。使用临时数据库，避免在业务数据上运行集成测试。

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
./gradlew --configuration-cache :storage-postgres:test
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
