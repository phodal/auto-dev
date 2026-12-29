# 对照代码版本核验测试

在仓库根目录执行 `./gradlew :cli:installDist`。这些命令需要 JDK 17 或 21、Git 和 `PATH` 中的 Node 26，版本以 [`.node-version`](../.node-version) 为准。检查使用本机 JVM 与 SQLite，无需模型配置。只对可信项目授予 `--allow-shell`，测试代码拥有当前用户的本机权限。

要让 Agent 实际编辑文件并在崩溃、取消、重连后核对结果，运行 `./gradlew :gateway:recoverableChecks`。见[完整参考工程](../examples/recoverable-checks/README.md)。

## 从一次失败开始

以下命令使用临时目录。请在同一个 shell 里运行。示例文件 `sum.mjs` 起初把加法写成了减法。

```sh
cli="$PWD/cli/build/install/autodev3/bin/autodev3"
root=$(mktemp -d)
cp -R conformance/fixtures/checks "$root/repo"
git -C "$root/repo" init -q
git -C "$root/repo" add .
git -C "$root/repo" -c user.name=Example -c user.email=example@example.invalid -c commit.gpgsign=false commit -qm fixture

check_fixture() {
  "$cli" checks "$@" --workspace "$root/repo" --state-dir "$root/state" --session example
}
check_fixture show
check_fixture run --allow-shell --file sum.check.mjs --request-id before || test "$?" = 1
python3 -c 'from pathlib import Path; import sys; f=Path(sys.argv[1]); f.write_text(f.read_text().replace("left - right", "left + right"))' "$root/repo/sum.mjs"
check_fixture show
check_fixture run --allow-shell --file sum.check.mjs --request-id after
check_fixture show --json > "$root/evidence.json"
```

第一次 `show` 给出 `not_run`。第一轮检查执行结束，`execution` 为 `COMPLETED`，两项断言都失败，`verification` 为 `failed`。编辑文件后再次查询，旧报告仍可核对，但它对应的是修改前的字节，因此当前版本为 `inconclusive`。第二轮通过两项测试后，`verification` 才变为 `passed`。`acceptance` 全程是 `not_assessed`。

## 如何读结果

| 字段 | 含义 |
|---|---|
| `selectedTaskId`、`execution` | `run` 选中指定请求，重放旧请求也返回原任务。`show` 按会话内的 `ordinal` 选中最近一次检查。没有检查时两项均为空 |
| `verification`、`reason` | 选中检查对当前工作树的结论。`passed` 仅涵盖该次指定的测试文件。不会合并多轮、多个检查文件或自动回退到较早的通过结果 |
| `artifact`、`history[].invocation.artifact` | 当前观察值和该轮私有副本的版本，包含基线提交、实际文件摘要、文件数和相对 HEAD 的变化列表 |
| `history[].evidence` | 调用身份、命令、运行来源、时间、退出码、计数、截断标志及外部报告引用。旧证据保留本轮原始事实，`matchesCurrent`、`reportValid` 与验证结论在查询时重算 |
| `operations`、`unknowns` | 按回执标识列出持久化操作。`resultSha256` 是规范化结果 JSON 的摘要。空摘要表示结果未知，完整性不足时不宣称整体验证通过。已记录结果也可能是工具错误 |
| `acceptance` | 对应 Journey Evidence 中独立的业务或人工接受决定。本入口没有接收此类决定，始终输出 `not_assessed` |

`evidence show` 与 `checks show` 等价。查询只读取 Git 元数据、工作区字节、SQLite 和宿主报告，不加载模型、执行项目测试、申请租约、迁移数据库或恢复任务。SQLite 以一次 WAL 读事务查看会话，可以和活跃写者并存。SQLite 可能管理 WAL 和共享内存辅助文件。查询成功退出 0，自动化应检查 JSON 中的 `verification`。执行检查时，通过退出 0，测试失败退出 1，无法判断退出 3。参数错误退出 2。重放时若原结果未知或报告不可用，命令拒绝执行，退出 3 并提示另行查询。启动或存储异常写入标准错误，可能没有 JSON，不能仅凭退出码识别测试失败。

## 证据边界

- 工作区须为有 HEAD 的 Git 根目录。每次复制跟踪文件和未忽略的未跟踪文件，排除 Git 元数据与忽略的未跟踪文件。SHA-256 覆盖提交、路径、可执行位、长度和实际复制字节。拒绝符号链接、子模块、嵌套仓库和未解决的冲突。副本隔离正常的工作树并发编辑。项目不得依赖未复制的忽略文件。宿主机器、测试代码和状态目录须可信，此机制不提供系统沙箱、依赖封存或恶意篡改后的可信证明。
- `NodeTestRunner` 用 argv 启动 `node --test`，只接受一个相对文件名。父进程 reporter 读取本轮结构化事件，核对文件与全局统计。空文件产生的合成成功记为零测试，跳过和 TODO 不算通过。缺报告、报告不匹配、未知结果、输入无法观察、部分执行、截断和没有有效计数均不能证明通过。默认超时 120 秒，进程输出预算为 128 KiB。报告中的 `result.output` 是本轮 reporter 的结构化输出，失败说明最多保留 20 条、每条 1,000 个 UTF-16 代码单元。`diagnosticsTruncated` 只标记说明裁剪，完整测试计数仍可判失败。`evidence.truncated` 表示进程输出或报告超出预算，此时无法判定通过。
- 指定不同 `--request-id` 才会发起新检查。相同请求重放原证据，参数改变会被拒绝。已经提交执行意图、尚未提交结果时，换请求编号也不能重新执行同一命令。停机后应先用 `show` 核对，`RUNNING` 只描述最后一次持久化状态，不能用来断言操作系统进程仍运行。
- 报告保留在 `--state-dir` 下的 `reports/`。用 `history[].evidence.report.file` 定位，按字节重算 SHA-256 并对照 `bytes` 和 `sha256`，再比对报告内的调用、时间和计数。报告文件与 SQLite 需要一起保留。文件先写入，回执、任务和证据引用在同一次受租约保护的事务中完成。崩溃可能留下孤立文件，单独的文件不会升级为已完成证据。

运行 `node --test conformance/cli-checks.test.mjs` 可复核真实失败、通过、请求重放、空脚本、报告互换、只读并发、SIGTERM 取消与外部效果计数。更多保证见 [Durable 验收矩阵](DURABLE-GUARANTEES.md)。
