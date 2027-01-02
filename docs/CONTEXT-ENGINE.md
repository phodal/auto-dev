# 上下文引擎

`context-engine` 把本地工作区里的代码、测试、文档、Git 历史和已批准的项目记忆，按一次任务的字节预算组装成证据。能力对照 [Memora](https://github.com/phodal/memora) 的 context engine，实现为本仓库的 Kotlin Multiplatform 模块。

该入口不调用模型。返回内容一律视为不可信证据。

## 命令

```sh
./gradlew :cli:installDist
export AUTODEV3_BIN="$PWD/cli/build/install/autodev3/bin/autodev3"
"$AUTODEV3_BIN" task-context "retry_payment" --workspace "$repo" --budget 8192
"$AUTODEV3_BIN" task-context "为什么修改 retry_payment" --workspace "$repo" --intent auto --budget-tokens 4096
"$AUTODEV3_BIN" memory store "修改 retry_payment 时先跑支付测试。" --kind procedural --workspace "$repo"
"$AUTODEV3_BIN" memory inbox --workspace "$repo"
"$AUTODEV3_BIN" memory review 1 approve --workspace "$repo"
"$AUTODEV3_BIN" memory recall "retry_payment" --workspace "$repo"
```

`--workspace` 默认当前目录。记忆默认写到 `~/.autodev3/context/memory.json`，可用 `--state-dir` 改到其他目录。`task-context` 和 `memory recall` 输出 JSON。

## 结果

- `intent` 为 `what`、`why` 或 `should`。`auto` 根据中英文线索判断；同时出现历史和规范时回到 `what`。
- `evidence` 含 `code`、`test`、`document`、`commit` 和 `approved_memory`。源码条目给出路径和从 1 开始的闭区间行号。
- `used_bytes` 是紧凑 JSON 自身的 UTF-8 字节数。`--budget` 范围为 1024 至 65536，省略时默认 8192。`--budget-tokens` 范围为 512 至 32768；当前按 UTF-8 字节保守计量。
- 未批准的记忆不会进入 `recall` 或任务证据。`review` 试算不会改变实际召回。

## 模块边界

共享检索、排序、预算和记忆审核位于 `commonMain`。JVM 源集读取本机工作区和 Git 历史。其他平台由宿主注入 `ContextWorkspace`、`GitHistory` 和 `MemoryStore`。`host` 依赖该模块，CLI 通过宿主打开本地引擎。Agent 默认工具集保持不变。

嵌入式调用：

```kotlin
val engine = ContextEngine(workspace, history, memory)
val hits = engine.search("retry_payment")
val packed = engine.assemble(TaskContextRequest("retry_payment", budgetBytes = 8192))
```
