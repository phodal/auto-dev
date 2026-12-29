# 修改代码后，如何核对检查结果

这个示例把一个错误的加法函数交给 AutoDev。**默认模型受控，文件操作、Git、SQLite、JVM、Node 测试进程和回环 HTTP 都是真实的。** 每个场景先执行两项会失败的测试，再通过授权的 `edit` 工具尝试一次修复。你可以在进程退出后独立核对代码、报告和任务记录。

## 从干净检出运行

在仓库根目录运行。需要 macOS 或 Linux、JDK 17 或 21、Git、[仓库指定的 Node 26](../../.node-version) 和 npm。首次构建需要下载 Gradle、JVM 依赖和 CLI 发行物所需的 QuickJS sidecar。示例使用本机 `PATH` 中的 `node`，需要允许回环连接和进程信号。默认流程无需模型密钥、PostgreSQL 服务或移动设备。

```sh
./gradlew :gateway:recoverableChecks
```

Gradle 会构建并安装 CLI。每次运行创建一个 `build/recoverable-checks/run-…` 目录，首行打印实际路径。每个场景有自己的 Git 仓库、会话和报告，原始[夹具](../../conformance/fixtures/checks/)保持不变。只跑一个场景可用 `./gradlew :gateway:recoverableChecks --args='--scenario crash'`，参数支持下表中的名字和 `all`。

| 场景 | 最后一次检查的执行状态 | 当前验证 | 如何核对 |
|---|---|---|---|
| `normal` | `COMPLETED` | `passed` | 减号改为加号，两项真实测试从失败转为通过 |
| `fail` | `COMPLETED` | `failed` | 故意把减法改成乘法，两项仍失败。重启后修复次数已用完 |
| `crash` | `COMPLETED` | `inconclusive` | 编辑已生效，回执尚未提交时 JVM 硬退出。新 JVM 沿用原请求，编辑任务为 `INTERRUPTED`，结果保留 `Unknown`。第二轮测试通过两项，仍无法确认整个任务 |
| `cancel` | `CANCELLED` | `inconclusive` | 第二轮运行专用阻塞测试 `hold.mjs`。收到子进程 PID 后向 CLI 发 SIGTERM，核对进程退出和连接关闭。原编号与新编号都不能重试未决操作 |
| `reconnect` | `COMPLETED` | `passed` | 客户端收到已有日志的快照后断开，独立 JVM 执行修改。先重连核对只改变选择的事件，再携带新的 `Last-Event-ID` 重连，逐行对照 SQLite 检查新增日志和最终选择 |

以上五种预期都满足时，示例命令才退出 0。每个场景的 `acceptance` 均为 `not_assessed`，业务验收仍需单独决定。

## 不通过 AutoDev 复核

将下面的 `run` 替换为命令打印的目录。在原位置运行，工作区的绝对路径属于调用身份。`verify.mjs` 只依赖 Node 内置模块和 Git，不调用模型、AutoDev 或项目测试。它针对这个小型夹具编写，记录不一致时退出非零。

```sh
run=build/recoverable-checks/run-实际编号
node examples/recoverable-checks/verify.mjs "$run/crash"
git -C "$run/crash/repo" diff -- sum.mjs
cat "$run/crash/boundary.json" "$run/crash/repair.json"
```

- `initial.json` 记录 `not_run`。`before.json` 是第一次失败。`after-edit.json` 显示旧版本的结论失效。`evidence.json` 由新 JVM 在最后一次重开后用 `evidence show --json` 导出，保留各轮命令、版本、计数、回执引用和未决操作。
- `verify.mjs` 从 Git 的 HEAD 对象重算旧版本，从磁盘字节重算新版本。它在 SQLite 只读事务中核对任务、回执、修复预算和证据文档，并根据调用身份重算 `state/reports/` 下的文件名、字节数和 SHA-256。取消轮没有完成报告。
- `repair.json` 记录编辑任务和请求身份。`edits.txt` 每次调度编辑会追加一个 `x`，仅供外部计数。`retry.log` 记录另一 JVM 再次请求修复时，持久预算如何阻止第二次修改。修复次数是示例宿主的策略，使用受租约保护的事务持久化。崩溃后不会退还，其他宿主可自行制定策略。`processes.json` 保留每步启动的进程编号和退出码。
- `crash/boundary.json` 记录退出前的原请求、尝试和调用编号。`crash/crash.json` 是恢复前只读查询的结果。子进程在真实编辑返回后调用 `Runtime.halt(137)`。故障进程使用 3 秒真实租约和正常心跳。恢复 JVM 只在租约仍被占用时有界重试。独立核对会验证接管时间不早于原租约到期时间，且新写者的 fencing token 更大。恢复依据持久化提交和回执，计数文件和故障标记不参与判定。
- `cancel/running.json`、`cancel/cancellation.json` 和 `cancel/effect.txt` 分别给出运行中状态、实际退出观测和外部效果次数。`reconnect/reconnect.json` 保存收到的快照、只改变分支选择的增量、编辑后的增量及三次游标。独立复核脚本逐条比对日志，重复或缺失都报错。

要重新查询当前工作树，可运行下列命令。编辑 `repo/sum.mjs` 后，已有报告仍保留，但验证结论不能沿用。

```sh
cli/build/install/autodev3/bin/autodev3 evidence show \
  --workspace "$run/normal/repo" --state-dir "$run/normal/state" --session example --json
```

## 可选的真实模型实现与审查

这条命令会向 DeepSeek 发送夹具和审查材料并产生费用，只使用 `deepseek-flash`。它从 `DEEPSEEK_API_KEY` 或 macOS 钥匙串中当前用户的 `AutoDev4 DeepSeek API Key` 读取凭据。默认示例和 CI 都不会执行它。

```sh
./gradlew :cli:installDist
node examples/recoverable-checks/flash.mjs
```

1. 运行真实失败检查，再把[实现任务](tasks/implement.md)交给启用写入、未授权 Shell 的 CLI。检查实际工具调用和 Git 差异，只允许指定的一处修改。
2. 用独立 JVM 证明旧版检查已过期，再执行新检查，核对两轮报告和只读查询。模型输出不会改变验证结论。
3. 新建工作区、数据库和只读 CLI 会话，把[审查任务](tasks/review.md)、补丁、源码、测试和两轮结果摘要交给它。核对四份材料确实被读取，且审查目录未变。审查意见由人判断，不会自动批准交付。

结果保存在单独的 `build/recoverable-checks/live-…` 下。`tools.json` 是实际调用清单，`before.json`、`after.json` 是原始检查结果，`review.md` 是审查意见。模型响应或工具行为不满足约束时命令失败，不自动改用其他型号或重试。真实模型路径验证普通修改和审查，故障注入走上面的可重复场景。

## 范围

示例编入 `gateway` 的 JVM 测试源集，复用 `ExecutionHost`、`DurableSession`、实际 `localTools`、CLI 和 Gateway。没有新增运行时模块或扩大 Code Mode 的权限。CLI 检查依赖可信的本机测试代码，不提供系统沙箱。本机 SQLite 存储重开、Host 重建和客户端重连有各自的证据。PostgreSQL 17 的存储契约通过[单独入口](../../docs/DURABLE-GUARANTEES.md)验证。冷节点自动重建、跨机器 Worker、远端进程重启后的外部结果核对和移动真机仍未验收。
