# 对照 Pi 的执行行为

基准是 [Pi 1.12.0](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008)。核心 `packages/agent` 的五个测试文件已全部纳入。上游 TypeScript 测试不改动，通过导入映射驱动 Kotlin/JS 产物。这个结果只适用于测试覆盖到的公开行为。`ai`、`coding-agent` 仍在逐个模块迁移，平台加载方式和授权策略见[架构](ARCHITECTURE.md)与[插件指南](PLUGINS.md)。

## 核心源码对应关系

| [Pi agent/src](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/src) | AutoDev 4 | 约定 |
|---|---|---|
| `index.ts` | [index.mjs](agent/js/index.mjs)、[facade.mjs](agent/js/facade.mjs) | 将 Kotlin/JS 导出组合成 Pi 命名的函数和 `Agent` 类 |
| `agent.ts` | [Agent.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/Agent.kt)、[JsAgent.kt](agent/src/jsMain/kotlin/cc/unitmesh/autodev/agent/JsAgent.kt) | 共享层用快照和 `resume`，JS 兼容可变属性、`continue` 和 `prompt` 的返回约定 |
| `agent-loop.ts` | [AgentLoop.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/AgentLoop.kt)、[ToolRunner.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/ToolRunner.kt) | 处理回合、插话、批量工具与逐个结果。工具参数校验在 `schema` 模块 |
| `proxy.ts` | [ProxyStream.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/ProxyStream.kt)、[ProxyFrames.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/ProxyFrames.kt) | 流重建和异常终止。AutoDev 额外隐藏诊断中回显的代理凭据 |
| `stream-fn.ts` | [JsLoop.kt](agent/src/jsMain/kotlin/cc/unitmesh/autodev/agent/JsLoop.kt) | JS 适配默认流函数。原生宿主显式注入流 |
| `types.ts` | [Contracts.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/Contracts.kt)、[Events.kt](agent/src/commonMain/kotlin/cc/unitmesh/autodev/agent/Events.kt)、[types.d.ts](agent/js/types.d.ts) | 运行时契约用 Kotlin 表达，手写的 TypeScript 声明另做严格检查 |

## 上游原测

| agent 测试 | 数量 | 主要行为 |
|---|---:|---|
| `agent.test.ts` | 41 | 默认流函数、状态、订阅、插话、追问、并发保护、身份 |
| `agent-loop.test.ts` | 41 | 事件顺序、上下文投影、钩子、并行与取消、调用校验、继续条件 |
| `e2e.test.ts` | 10 | Pi 的模拟模型驱动 Kotlin Agent，覆盖工具、思考块、取消和多轮续跑 |
| `proxy.test.ts` | 4 | 测试替身替换 fetch，检查分帧、元数据、异常 EOF 和参数增量 |
| `agent-tool-typebox.test.ts` | 1 份类型检查 | 原文件按 SHA-256 验证，使用公开声明与 TypeBox 单独执行 tsc |

96 个运行时用例与类型检查分开统计。`agent` 的目录清单有新增或缺失时，对照脚本会先失败，要求复核覆盖范围。

### 如何复现

从 `autodev4/` 目录运行。使用[工程指定的 Node 版本](.node-version)、JDK 21、Git、npm、fd 和 rg。首次需要网络准备固定提交和依赖，无需模型密钥。

```sh
./gradlew --max-workers=4 build jsNodeDevelopmentLibraryDistribution :host:installCli
npm ci --prefix conformance --ignore-scripts --no-audit --no-fund
node conformance/run.mjs --no-build
node --test --test-timeout=60000 conformance/*.test.mjs
node --test --test-timeout=60000 conformance/browser-extensions.mjs
```

只运行上游对照时，`node conformance/run.mjs` 会自行构建 Kotlin/JS。准备完成后可将开发机上相同提交的干净 Pi 仓库作为另一份核心源码参照。刚修改源码时应去掉 `--no-build`。

```sh
AUTODEV_PI_SOURCE="$HOME/test/pi" node conformance/run.mjs --offline --no-build
```

[准备脚本](conformance/reference.mjs)在仓库根目录的 `build/pi-reference` 创建固定提交的独立检出，校验干净状态。模型目录来自校验过哈希的 npm 归档，仅提取数据。`AUTODEV_PI_SOURCE` 用于核对 `packages/agent/src` 和 `test` 的提交、改动及逐文件哈希，并作为额外契约的对照源。Vitest 的原测始终从独立检出运行，使用临时 HOME 和离线环境。

### 怎样读结果

[运行器](conformance/run.mjs)逐套执行 Pi 与映射版本，比较按文件和用例名排序后的清单与通过或跳过状态，验证[套件清单](conformance/suites.mjs)要求的模块重定向与编译产物加载记录。最后一行是 `build/pi-conformance/run-*/summary.json` 的绝对路径。旁边的 `*-kotlin.ndjson` 记录实际导入路径，`*.json` 与 `*.log` 用于核查具体失败。

- `suites`、`passed`、`skipped` 记录选入的运行时原测。`coverage` 给出上游文件数与已选入文件数。`typeCheck` 单列类型文件及 SDK 客户端编译结果。
- [Vitest 映射](conformance/vitest.config.mjs)按套件替换被测模块。未迁移的 Pi 夹具、模型注册、图像处理、遥测等仍可被测试调用。加载记录只能证明模块被载入，不能证明每个断言都经过 Kotlin。
- `supplementary` 单独统计依赖 Pi 包元数据、缓存目录或 TUI / RPC 的混合检查。`contracts.byFile` 包含差分、相同断言分别执行以及 AutoDev 宿主策略测试。两者都不并入原测通过数。
- `portable-loop` 在 Pi 侧跑 15 个共享场景。同一组数据由各目标的 `PiPortableLoopTest` 直接驱动 Kotlin。其他 TypeScript 原测的通过数不外推到 JVM、Wasm 和移动端。
- 独立 Node 测试会启动 JVM CLI、ACP 子进程、Java 插件、临时文件与回环服务。浏览器测试单列，使用临时 Chrome 配置和受信模块表。检查日志中的跳过数以确认浏览器是否实际启动。

这些检查没有使用真实供应商凭据。真实模型计费请求、IDE 插件内交互、Android 与 iOS 真机需另行验收。Pi 的自动发现脚本、交互式终端、完整 Code Mode 及全部命令行行为也不在核心兼容承诺内。
