# 对照 Pi 的执行行为

本地 Durable 测试发现、后端契约和恢复边界见[保证与验收基线](DURABLE-GUARANTEES.md)。

基准是 [Pi 1.12.0 · 295ba95](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008)。上游 TypeScript 原测保持不动，由[运行器](../conformance/run.mjs)按[套件清单](../conformance/suites.mjs)分别驱动 Pi 与 Kotlin/JS 产物，再比较用例名和通过或跳过状态。结果只覆盖已选入的公开行为。平台加载与授权见[架构](ARCHITECTURE.md)和[插件指南](PLUGINS.md)。JVM 入口仍是 `autodev3`，环境变量前缀仍是 `AUTODEV3_`。

下表记录同一批用例在 Pi 与 Kotlin/JS 上的执行结果。各栏分开统计，部分数据有重叠。

| 栏 | 文件 | 结果 |
|---|---|---|
| `agent` | 5/5（4 份运行时 + 1 份类型） | 运行时 96 通过 |
| `schema` | 8/8（7 份运行时 + 类型） | 8746 通过（含上游预期失败），2 跳过，`tsc` 检查 `typebox-static` 与 `builders` |
| `ai` | 主组 69 + 补充 2 / 上游 211 | 计入下两行 |
| `coding-agent` | 主组 153 + 补充 23 / 上游 389 | 计入下两行 |
| 主组 `suites` | `agent` + `ai` + `coding-agent` 已选运行时 | 2514 通过，4 跳过 |
| 补充 `supplementary` | 依赖包元数据、缓存、TUI/RPC 或混合夹具 | 666 通过，5 跳过 |
| 行为对照与契约测试 `contracts` | 18 份 `*.spec.mjs` | 308 条通过 |

未跑真实付费模型、真机和 IDE。

## 如何复现

在仓库根目录执行。全目标构建还需要 Android SDK 37、Apple Silicon 版 Xcode 与 iOS 模拟器，以及本机 Chrome。需要[固定 Node](../.node-version)、JDK 21、Git、npm、`fd` 和 `rg`。首次准备固定提交与依赖时要能访问软件源，对照本身不需要模型密钥。

```sh
./gradlew --max-workers=4 build jsNodeDevelopmentLibraryDistribution :host:installCli
npm ci --prefix conformance --ignore-scripts --no-audit --no-fund
node conformance/run.mjs --no-build
node --test --test-timeout=60000 conformance/*.test.mjs
node --test --test-timeout=60000 conformance/browser-extensions.mjs conformance/sdk-distribution.mjs
```

只跑上游对照时，`node conformance/run.mjs` 会自行构建 Kotlin/JS。刚改源码时去掉 `--no-build`。参考树和依赖已就绪后可以离线重跑。`--prepare` 只检查准备工作。

```sh
node conformance/run.mjs --offline --no-build
node conformance/run.mjs --prepare --offline
```

[准备脚本](../conformance/reference.mjs)在仓库根目录 `build/pi-reference` 放置固定提交的独立检出并核对干净状态。模型目录来自校验过哈希的 npm 归档，只提取数据。`AUTODEV_PI_SOURCE` 可指向开发机上同一提交的干净 Pi 仓库，用来核对 `packages/agent/src` 与 `test` 的提交、改动和逐文件哈希，并作为差分对照源。Vitest 原测始终从独立检出运行。

`agent` 与 `schema` 的 `*.test.ts` 清单必须与套件完全一致，多一份或少一份都会先失败。`coding-agent/test/session-manager` 同样按清单核对。

## 环境隔离

每次 Vitest 使用独立临时 `HOME`，环境只保留 `PATH`、该 `HOME`、`PI_OFFLINE=1`、`TZ=UTC` 和 `LANG=en_US.UTF-8`。开发者主目录、本机扩展和周围模型配置不会进入对照进程。`fd` 若不在 `PATH`，运行器只把已安装的那一个二进制暴露给测试。`localTools` 把 `TMPDIR` 放到套件工作区内，让夹具与授权目录一致。

Kotlin 侧由 [Vitest 映射](../conformance/vitest.config.mjs)替换被测模块，加载到 Pi 原实现会直接失败。`tools` 套件里会再拉起子进程的用例，由 [node-resolver](../conformance/node-resolver.mjs) 把同一批模块指到 Kotlin。未迁移的 Pi 夹具、模型注册、图像处理和遥测仍可被测试调用。加载记录证明模块已载入，不能证明每条断言都经过 Kotlin。缺编译产物时，JS 入口会失败，例如 [schema 校验入口](../schema/js/validator.mjs)和 [agent 入口](../agent/js/index.mjs)。

## schema 运行与类型

[schema 套件](../conformance/suites.mjs)选入 `builders`、`coerce`、`coerce-typebox`、`conformance`、`equal`、`shared`、`validator`。`conformance.test.ts` 跑官方 JSON Schema 语料，`KNOWN_FAILURES` 里的用例按上游约定以预期失败计为通过。跳过项固定为 `coerce-typebox` 中 `Value.Convert.Any Should Convert 8` 与 `Value.Convert.Null Should Convert 18`。

类型检查把未改动的 [`typebox-static.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/schema/test/typebox-static.test.ts) 和 [`builders.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/schema/test/builders.test.ts) 分别对 Pi 源码和 [schema/js](../schema/js/index.mjs) 跑 `tsc --strict`。公开声明见 [index.d.mts](../schema/js/index.d.mts)、[builders.d.mts](../schema/js/builders.d.mts)、[static.d.mts](../schema/js/static.d.mts)。SDK 侧另有 [schema-static-client.ts](../conformance/typecheck/schema-static-client.ts) 与 [schema-builders-client.ts](../conformance/typecheck/schema-builders-client.ts)。

| [Pi schema/src](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008/packages/schema/src) | AutoDev 4 | 约定 |
|---|---|---|
| `index.ts`、`builders.ts`、`validator.ts` | [index.mjs](../schema/js/index.mjs)、[builders.mjs](../schema/js/builders.mjs)、[validator.mjs](../schema/js/validator.mjs) | 薄适配，实现来自 `autodev3-schema.mjs` |
| `compiler.ts`、`coerce.ts` | [schema-internals.mjs](../conformance/schema-internals.mjs) | 原测直接构造内部类时，走同一套编译结果 |
| `shared.ts`、`formats/index.ts` | [shared.mjs](../schema/js/shared.mjs)、[values.mjs](../schema/js/values.mjs) | 共享正则计数、`equal` 与 format 表 |
| 工具参数校验 | [validation.mjs](../schema/js/validation.mjs)、[CompiledSchema.kt](../schema/src/commonMain/kotlin/cc/unitmesh/autodev/schema/CompiledSchema.kt) | `ai` 的 `validation` 套件也映射到这里 |

`schema` 通过数单独列在摘要的 `schema` 字段，不并入主组。

## agent 原测与源码

| [Pi agent/src](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/src) | AutoDev 4 | 约定 |
|---|---|---|
| `index.ts` | [index.mjs](../agent/js/index.mjs)、[facade.mjs](../agent/js/facade.mjs) | 把 Kotlin/JS 出口组合成 Pi 命名的函数和 `Agent` |
| `agent.ts` | [Agent.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/Agent.kt)、[JsAgent.kt](../agent/src/jsMain/kotlin/cc/unitmesh/autodev/agent/JsAgent.kt) | 共享层用快照和 `resume`，JS 兼容可变属性、`continue` 和 `prompt` 的返回约定 |
| `agent-loop.ts` | [AgentLoop.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/AgentLoop.kt)、[ToolRunner.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/ToolRunner.kt) | 回合、插话、批量工具与逐个结果，参数校验在 `schema` |
| `proxy.ts` | [ProxyStream.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/ProxyStream.kt)、[ProxyFrames.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/ProxyFrames.kt) | 流重建和异常终止，诊断里回显的代理凭据会被去掉 |
| `stream-fn.ts` | [JsLoop.kt](../agent/src/jsMain/kotlin/cc/unitmesh/autodev/agent/JsLoop.kt) | JS 适配默认流函数，原生宿主显式注入流 |
| `types.ts` | [Contracts.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/Contracts.kt)、[Events.kt](../agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/Events.kt)、[types.d.ts](../agent/js/types.d.ts) | 运行时契约用 Kotlin，手写声明另做严格检查 |

| 原测 | 数量 | 主要行为 |
|---|---:|---|
| [`agent.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/test/agent.test.ts) | 41 | 默认流函数、状态、订阅、插话、追问、并发保护、身份 |
| [`agent-loop.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/test/agent-loop.test.ts) | 41 | 事件顺序、上下文投影、钩子、并行与取消、调用校验、继续条件 |
| [`e2e.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/test/e2e.test.ts) | 10 | 模拟模型驱动 Agent，覆盖工具、思考块、取消和多轮续跑 |
| [`proxy.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/test/proxy.test.ts) | 4 | 替换 fetch，检查分帧、元数据、异常 EOF 和参数增量 |
| [`agent-tool-typebox.test.ts`](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/test/agent-tool-typebox.test.ts) | 类型 | 按 SHA-256 核对原文，用公开声明单独 `tsc` |

96 条运行时与类型检查分开统计。客户端声明见 [agent-client.ts](../conformance/typecheck/agent-client.ts)。

## 主组与补充

[主组](../conformance/suites.mjs)的断言主要落在 Kotlin 实现上，包含 `agent` 全部原测、`ai` 的协议、目录与 faux 提供方，以及 `coding-agent` 的设置、会话、SDK、工具等。所有系统都跳过压缩套件中两条需要真实模型的摘要。macOS 与 Linux 还会跳过 `paths` 里仅 Windows 执行的路径归一，以及 `#3302` 的 Windows 反斜杠 glob。Windows 则另跳过 `#3302` 的 POSIX 反斜杠条目。上表 2514/4 对应 macOS 与 Linux。运行器发现新的意外跳过会失败。

[补充组](../conformance/suites.mjs)单独报告仍依赖 Pi 包元数据、本机缓存、TUI/RPC、扩展示例或混合夹具的文件，例如 MCP、认证存储、资源装载、扩展发现、Code Mode、缓存保留。macOS 与 Linux 上跳过资源装载的大小写去重一条，以及四条读取 `PI_CACHE_RETENTION` 的用例，合计 5 条。Windows 上跳过认证文件权限两条，并保留那四条缓存保留用例，合计 6 条。上表 666/5 对应 macOS 与 Linux。补充组通过数计入 `supplementary`，与主组分开。

`ai` 仍有 140 份、`coding-agent` 仍有 213 份上游 `*.test.ts` 未进入上述清单。

## 行为对照与契约测试

[运行器](../conformance/run.mjs)逐一核对必需文件，再运行 [contracts](../conformance/contracts) 内全部 `*.spec.mjs`。所有用例都必须执行。这组测试分三类。

- **直接对照**会在同一进程里对 Pi 与 Kotlin 施加相同输入，比较轨迹、状态或校验结果。例如 [tool-arguments-raw.spec.mjs](../conformance/contracts/tool-arguments-raw.spec.mjs) 验证准备、解析和参数校验的错误优先级。[argument-values.spec.mjs](../conformance/contracts/argument-values.spec.mjs) 检查内存传入的 `NaN`、`undefined` 等值在校验前是否被意外转换。
- **跨平台共享场景**由 [`portable-loop.spec.mjs`](../conformance/contracts/portable-loop.spec.mjs) 在 Pi 侧跑 15 个共享场景，同一组数据由各目标的 [`PiPortableLoopTest`](../agent/src/commonTest/kotlin/cc/unitmesh/autodev/agent/PiPortableLoopTest.kt) 直接驱动 Kotlin。
- **AutoDev 专项测试**直接验证宿主或协议实现。例如 [`codex-websocket.spec.mjs`](../conformance/contracts/codex-websocket.spec.mjs) 使用本地替身检查 AutoDev 的 WebSocket 连接和清理行为。

三类结果都记在 `contracts.byFile`，不并入上游原测通过数。其他 TypeScript 原测的通过数不外推到 JVM、Wasm 和移动端。

## 怎样读结果

运行器最后一行是 `build/pi-conformance/run-*/summary.json` 的绝对路径。旁边的 `*-kotlin.ndjson` 记录实际导入路径，`*.json` 与 `*.log` 用于核对失败用例。

- `suites`、`passed`、`skipped` 记录主组运行时原测。`coverage` 给出上游文件数、已选运行时文件数，以及补充文件数。
- `schema` 记录语料与 schema 运行结果，含跳过列表。
- `typeCheck` 检查 agent 和 schema 的类型文件，以及 [typecheck](../conformance/typecheck) 下各 `*-client.ts`。
- `supplementary` 记录补充组结果。
- `contracts` 记录以上三类行为对照与契约测试的逐文件结果。

独立 Node 测试会启动 JVM CLI、ACP 子进程、Java 插件、临时文件与回环服务。浏览器测试单列，使用临时 Chrome 配置和受信模块表。查看日志中的跳过数，确认浏览器是否实际启动。

这些检查使用夹具或本地替身。真实模型计费请求、IDE 插件内交互、Android 与 iOS 真机需另行验收。Pi 的自动发现脚本、交互式终端和全部命令行行为也不在当前兼容承诺内。
