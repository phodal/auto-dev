# 从另一台机器接续同一个会话

日常使用和手机接入请看[个人会话服务](../../REMOTE-SESSIONS.md)。以下实验保留用于验证原始 SSE 游标与多终端协议。

这里的交接指多个终端以同一身份接入服务端的 `handoff` 会话。任一终端都可以提交、订阅、审批和查询。关闭终端不会取消请求，另一个终端也能继续提问。同一会话按入队顺序执行，服务端始终负责持有执行租约。

[实验入口](handoff.py) 只启用 [cloudGateway](../../../gateway/src/main/kotlin/cc/unitmesh/autodev/gateway/CloudGateway.kt) 和 [SessionSupervisor](../../../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/supervisor/SessionSupervisor.kt)，不需要 PostgreSQL 或独立 Worker。它没有文件、Shell 和插件能力。普通 CLI 仍走本地会话。这里没有设备配对、独占控制权移交或工作区迁移。

## 在服务端启动

在 AutoDev 4 仓库根目录运行。需要 Python 3.9+、JDK 17 或 21 和项目要求的 Android SDK。先启动自己的 oMLX，确保 `http://127.0.0.1:18001/v1` 能访问模型。默认使用 `Qwen4-35B-A3B-oQ4e-mtp`，可以在 `serve` 后面加 `--model` 和 `--model-port`。模型列表可见也可能因内存不足无法推理，需确认模型能完成一次对话。

```sh
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
python3 docs/test-scripts/autodev4-cloud-lab/handoff.py serve
```

看到 `http://127.0.0.1:18080/v1/sessions/handoff` 后保持服务运行。入口按需编译实验源集，不要同时在这个检出中跑其他 Gradle 构建。网关只绑定回环地址。默认的 `build/handoff-lab/` 包含私有令牌、SQLite 历史和模型调用计数。按 Ctrl+C 停服，用相同的目录和模型重启可保留会话。要从空白会话开始，可在 `serve` 和所有本机客户端子命令**前**加 `--state-dir build/handoff-new`，远端也需换用新目录中的令牌。

## 终端 A 提交后退出

在服务端另开终端，进入同一个仓库根目录。以下示例使用全新会话。

```sh
lab=docs/test-scripts/autodev4-cloud-lab/handoff.py
python3 "$lab" submit r1 '请记住交接编号 WX-7429，只回复这个编号。'
python3 "$lab" wait r1 --waiting
python3 "$lab" watch --once
```

记下输出中的 `cursor`，然后可以关掉 A。通过可信渠道把 `r1` 和请求原文交给 B。审批前对话快照可以是空的，`status` 只返回状态和结果，不显示待批准的原文。只批准自己确认过的请求。每个请求从到达队首开始有 15 分钟审批时间。

## 在另一台机器接入

B 只需要 Python、OpenSSH 和自己在服务端的 SSH 登录权限。将下面的 `user@server` 和 `/absolute/path/to/auto-dev` 换成实际值。在 B 上执行，保持隧道运行。

```sh
ssh -NT -o ExitOnForwardFailure=yes -L 127.0.0.1:28080:127.0.0.1:18080 user@server
```

在 B 上另开终端，取回客户端和本次实验的令牌。不要复制数据库、模型或整个仓库。令牌拥有这个实验会话的全部权限，只能交给自己信任的终端。

```sh
remote=user@server
repo=/absolute/path/to/auto-dev
client=$(mktemp -d)
scp "$remote:$repo/docs/test-scripts/autodev4-cloud-lab/handoff.py" "$client/handoff.py"
scp -p "$remote:$repo/build/handoff-lab/token" "$client/token"
chmod 600 "$client/token"
cd "$client"
python3 handoff.py --state-dir . --port 28080 status r1
python3 handoff.py --state-dir . --port 28080 approve r1
python3 handoff.py --state-dir . --port 28080 wait r1
python3 handoff.py --state-dir . --port 28080 submit r2 '刚才的交接编号是什么？只回复编号。'
python3 handoff.py --state-dir . --port 28080 wait r2 --waiting
python3 handoff.py --state-dir . --port 28080 approve r2
python3 handoff.py --state-dir . --port 28080 wait r2
```

两次 `answer` 都应为 `WX-7429`。也可以在两次 `wait` 之间重启服务来验证等待审批时恢复。重新运行 `status r2` 时，`untilMillis` 应与停服前相同。若只想在本机练习，直接在仓库根目录用 `python3 "$lab"` 代替 B 的 `python3 handoff.py --state-dir . --port 28080`，无需隧道和复制令牌。

## 终端 A 返回

```sh
lab=docs/test-scripts/autodev4-cloud-lab/handoff.py
python3 "$lab" watch --once --after 0:3  # 替换为 A 之前保存的实际游标
python3 "$lab" watch                    # 查看快照并持续接收后续增量，Ctrl+C 退出
```

`watch` 只显示已提交的消息，空的 `messages` 表示仅修订号等状态发生变化。`--once` 读到一个事件就退出，最新游标之后还没有事件时会等到下次变化。丢失游标时直接用 `watch --once` 取快照。`wait` 的 180 秒客户端超时不影响服务端，可再次查询，或使用 `wait r2 --timeout 300`。

每次新提问换请求 ID。同一 ID 和原文重发只取回同一请求，改写原文会返回 409。审批返回 409 时先查状态，重复相同决定是幂等的。`deny r2` 可拒绝仍在等待的请求。`FAILED` 或 `UNKNOWN` 会阻塞后续队列，先检查模型服务和原请求，详见[云端会话协议](../../CLOUD-RUNTIME.md)。实验结束后停止 SSH 隧道，删除 B 的临时令牌并停止服务。若需撤销所有旧令牌，可在停服后移走服务端的 `token`，重启会生成新令牌。

## 自动复验

```sh
python3 docs/test-scripts/autodev4-cloud-lab/handoff_probe.py
```

脚本使用两组独立的本机 Python 进程和随机编号，检查服务重启、审批期限、两端同步订阅、断线补拉、同键重发、冲突、排队和拒绝。成功时 `build/handoff-*/summary.json` 中 `modelCalls` 为 2。脚本会关闭实验网关，保留调用方的 oMLX。它不会连接其他机器。跨系统复验需用上面的 SSH 步骤。
