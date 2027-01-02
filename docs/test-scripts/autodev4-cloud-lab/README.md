# 在本机用 oMLX 验证会话恢复

要让终端 A 发起请求、终端 B 在另一台机器审批和追问，见[多终端交接实验](HANDOFF.md)。该实验只需要服务端的 SQLite 和 oMLX，客户端通过 SSH 隧道接入。

以下故障恢复实验从仓库根目录运行。实验使用 [AutoDev 工作流与 Supervisor](../../CLOUD-RUNTIME.md) 的实际代码、临时 PostgreSQL、独立 JVM Worker 和本地模型。`lab.init.gradle` 只在这次调用中把 `src/` 加到 Gateway 的测试源集，并为夹具加入 Worker。不要同时在同一检出中执行其他 Gradle 构建。

## 环境与运行

需要 JDK 17 或 21、项目要求的 Android SDK、`.node-version` 中的 Node、Python 3 和 PostgreSQL 17 的 `initdb`、`postgres`、`createdb`。用普通用户运行。确保本机 oMLX 已加载支持工具调用的模型，并在 `127.0.0.1:18001/v1` 提供无需额外凭据的 OpenAI 兼容接口。只在回环地址运行该测试服务。脚本不会下载模型。

```sh
# macOS 使用 Homebrew PostgreSQL 时可执行以下两行
export PATH="$(brew --prefix postgresql@17)/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

./gradlew :cli:installDist
python3 docs/test-scripts/autodev4-cloud-lab/run.py
python3 docs/test-scripts/autodev4-cloud-lab/cli_repair.py
```

默认模型为 `Qwen4-35B-A3B-oQ4e-mtp`。两个 Python 入口都能用 `--model` 和 `--model-port` 指定已授权的本地实例。`run.py --only http` 同时检查 HTTP 和旧 Gateway 接管。`--only edit` 只验证编辑窗口，`--only lease` 只验证租约。模型响应存在波动，脚本严格检查调用次数、路径、返回的随机值和文件内容。任一断言失败会返回非零，不会自动放宽条件。

测试只使用新建的夹具目录，模型没有 Shell 权限。Node 仅执行与预期逐字相符的编辑结果。`run.py` 退出时停止测试用 Gateway、Worker 和临时数据库，保留调用方启动的 oMLX。日志及数据位于脚本打印的 `build/cloud-lab-*` 或 `build/cli-repair-*`，不要提交这些目录。

## 如何核对结果

| 夹具 | 通过条件 |
|---|---|
| `lease-race/trace.txt` | 两个 JVM 同时争抢一条会话，只有一个成功。另一方等租约到期后接管，旧进程迟到提交被拒，终态保持不变。 |
| `http-probe/summary.json` | 首次与运行中重发返回 202，改写输入返回 409。关闭 HTTP 网关后，另一个 JVM 仍可完成真实读取。Host 已提交时强制退出。网关重开后用原 SSE 游标补拉，重投不调用模型。 |
| `original-takeover/summary.json` | 在真实模型返回后、消息落库前退出。新 JVM 沿用原 attempt，随后重发原请求并在 Ktor 测试宿主连续两次接管，均为 200。无新增模型调用、日志或孤立任务。 |
| `edit-probe.json` | 模型选择 `edit` 将 `n - 1` 改成 `n + 1`。每个窗口都在重启 Worker 后用新 JVM 恢复，再用第三个 JVM 复核。检查首次写入尝试、实际派发、回执和工具结果，恢复时没有再次进入写入函数。 |
| CLI 的 `summary.json` | Node 先失败。真实 CLI 读取三个文件、编辑一个文件，Node 再通过。删除随机标签文件后，以只读工具重开同一 SQLite 会话，仍可从历史给出标签。两次执行共一份完成的写回执。 |

本机复验观察如下。`UNKNOWN` 是预期的保护结果。是否通过 Node 断言只用于独立核对，恢复逻辑不会据此推断回执。

| 退出位置 | 实际写入 | Node | 恢复新增写入 | 恢复新增模型请求 | 工作流 / Host |
|---|---:|---|---:|---:|---|
| 预留后、派发前 | 0 | 失败 | 0 | 0 | `UNKNOWN` / `pending` |
| 写入后、确认前 | 1 | 通过 | 0 | 0 | `UNKNOWN` / `pending` |
| 已确认、工具结果入对话前 | 1 | 通过 | 0 | 1 | `COMPLETED` / `completed` |

上述验证仅覆盖同机多进程。跨主机网络分区、设备授权、业务工作区迁移和生产吞吐量需单独验证。无需模型的故障测试及 PostgreSQL 合同见[验收基线](../../DURABLE-GUARANTEES.md)。
