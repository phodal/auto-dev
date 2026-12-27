# AutoDev 3

> **WIP (Work in Progress)**  
> AutoDev 3 仍在开发中。命令、模块边界和验收范围会继续变化。覆盖范围以本文 [验收记录](#验收记录) 为准，不以目标架构代替已实现行为。

AutoDev 3 用 Kotlin Multiplatform 重写 [Pi](https://github.com/earendil-works/pi) 的执行模型。独立构建位于本目录，使用本目录自己的 Gradle Wrapper（9.8.1）。模块不导入旧的 `mpp-core`、Koog、DevIns、界面或测试。对照版本为 [Pi 1.12.0 · 295ba95](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008)，许可证见 [NOTICE.md](NOTICE.md)。

产品目标是一台没有安装 JetBrains 产品的机器也能完成同一项编码任务。JVM 提供独立 CLI，以及通过标准输入输出工作的 ACP 服务。编辑器只作为 ACP 客户端：提交提示、展示结果、请求取消、回应单次授权。

详细边界见 [运行时架构](ARCHITECTURE.md)、[编辑器解耦](IDE-INDEPENDENCE.md) 和 [Gradle 并行评估](GRADLE-PARALLEL.md)。

## 架构

```mermaid
flowchart TD
  IDE["IDE / 编辑器"] -. ACP stdio .-> ACP["cli · JVM ACP 适配器"]
  Term["终端 CLI"] --> Host
  ACP --> Host
  Node["Node SDK · coding-agent JS 导出"] --> Coding
  Host["host · 授权 / 回执 / 插件 / 会话所有权"] --> Coding["coding-agent · AgentSession / 会话树 / 压缩"]
  Coding --> Agent["agent · Agent / AgentLoop / runToolCall"]
  Agent --> AI["ai · Model / Transcript / Stream"]
  Agent --> Schema["schema · 参数校验和类型转换"]
  Host --> Journal["工作区外的会话日志与回执"]
  Provider["模型适配器"] --> AI
```

编译依赖沿 `schema` → `ai` → `agent` → `coding-agent` → `host` → `cli` 展开。`agent` 同时依赖 `schema` 与 `ai`。Host 在组装时注入工作区、进程、授权和回执。core 中没有工作目录、网络、账号、审批 UI、工具名称白名单或平台任务状态。

一次运行由宿主固定主体、会话、执行目标和工具版本。模型不能指定身份、放宽权限或切换设备。写入和进程操作先按最终参数授权，再领取回执；结果未知时先核对，不把“没收到回复”当作“没执行”。会话日志保存在工作区之外，同一会话同时只允许一个写入者。恢复分支时按父节点重放历史，不重新执行写入。

插件在 `host` 中按依赖图加载。授权范围在宿主创建时固定，插件不能扩大已启用的读写或进程能力。正在执行的 attempt 继续使用原来的工具版本；重载失败保留上一版。当前 CLI 与 ACP 入口尚未装载业务插件，插件能力通过库 API 和测试使用。

IDEA MCP、PSI、Jewel 和 IntelliJ SDK 不进入本构建图。解析依赖时若出现这些包，构建直接失败。

## 模块与实现状态

| 模块 | 责任 | 当前状态 |
|---|---|---|
| `schema` | 工具参数的 JSON Schema 子集、校验、转换和错误路径 | commonMain 已实现；JS 侧另有校验导出 |
| `ai` | 模型描述、内容块、工具声明、上下文、流式响应和结束原因 | commonMain 已实现。JVM / Android / iOS / Web 各自提供 HTTP 传输 |
| `agent` | 无状态循环、工具批次、钩子和有状态 Agent | commonMain 已实现；JS 导出供 Pi 对照测试使用 |
| `coding-agent` | AgentSession、会话树、压缩、项目资源、内置工具 | commonMain 已实现。Node 文件与进程工具在 `jsMain` |
| `host` | 会话所有权、执行位置、授权、幂等、回执和插件生命周期 | commonMain 已实现。本地工作区、Bash、搜索和会话目录目前只在 `jvmMain` |
| `cli` | JVM 可执行文件 `autodev3`，含提示词模式和 `acp` | 已实现。默认只启用读取和搜索 |

平台与入口：

| 表面 | 状态 |
|---|---|
| JVM CLI 与 ACP stdio | 已实现。ACP 使用 `--workspace` 绑定的目录，拒绝客户端改目录、转发 MCP 或覆盖配置 |
| Node SDK | `coding-agent/js` 可在未安装 Pi 的情况下创建会话、调用本机工具并读写日志。该路径走 JS 导出门面，不经过 JVM `LocalCodingAgent` |
| Android / iOS / Wasm | Gradle 已声明这些目标。`ai` 已有 Android 与 iOS 传输。`host` 尚无这些平台的工作区或进程适配，也没有对应的独立 CLI |
| 业务插件 | `HostPlugin` 库 API 与测试已存在。CLI / ACP 尚未提供插件装载入口 |
| JetBrains ACP 客户端 | 标准 ACP 测试客户端已覆盖子进程协议。JetBrains Air / AI Assistant 实机验收仍待完成，见 [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md) |
| Compose / Web 产品界面 | 架构允许这些入口使用同一宿主。本目录目前没有对应应用 |

旧版 `mpp-*` 入口仍留在仓库中，供现有产品继续工作。新内核通过行为验收后，再按端接入。

## 工具链与构建

在 `autodev3/` 下使用本目录自己的 Wrapper，不要走仓库根目录的旧 Gradle 工程。

| 组件 | 版本或要求 |
|---|---|
| Gradle Wrapper | 9.8.1 |
| Kotlin | 2.5.0 |
| Android Gradle Plugin | 9.4.1，`compileSdk = 37`，`minSdk = 24` |
| JVM 目标 | 17。运行 CLI 需要 JDK 17 或更高版本 |
| Node | [`.node-version`](.node-version) 固定为 26.15.1。Kotlin/JS 与 Wasm 由构建下载该版本 |
| Android SDK | 配置阶段需要可用的 SDK，并设置 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` |

```sh
cd autodev3
export ANDROID_HOME=/path/to/Android/sdk   # 或 ANDROID_SDK_ROOT
./gradlew :schema:jvmTest :ai:jvmTest :agent:jvmTest :coding-agent:jvmTest \
  :host:jvmTest :cli:test :cli:installDist
```

`:cli:test` 目前没有测试源，任务为 `NO-SOURCE`。`:host:installCli` 会把同一份发行物同步到 `host/build/install/autodev3`。可执行文件位于：

```text
cli/build/install/autodev3/bin/autodev3
```

JS 开发库：

```sh
./gradlew jsNodeDevelopmentLibraryDistribution
```

Android 宿主测试：

```sh
./gradlew :host:compileAndroidMain :host:testAndroidHostTest
```

仓库现有 GitHub workflows 仍针对旧的 `mpp-*` 工程，尚未接入 `autodev3`。

## CLI 与 ACP

先设置模型。`AUTODEV3_BASE_URL` 必须是 HTTPS，或本机 HTTP；地址中不能带凭证、查询参数或片段。

```sh
export AUTODEV3_MODEL=your-model-id
export AUTODEV3_BASE_URL=https://api.example.com/v1
export AUTODEV3_API_KEY=...   # 按需
```

```sh
./cli/build/install/autodev3/bin/autodev3 --help
./cli/build/install/autodev3/bin/autodev3 --workspace /path/to/repo -- "只读分析这个仓库"
./cli/build/install/autodev3/bin/autodev3 --workspace /path/to/repo --allow-write -- "修改说明文字"
./cli/build/install/autodev3/bin/autodev3 --workspace /path/to/repo --allow-write --allow-shell -- "运行测试"
```

默认只注册 `read`、`ls`、`find`、`grep`。`--allow-write` 增加 `edit` 与 `write`。`--allow-shell` 启用本机 Bash，进程拥有当前用户的系统权限。CLI 在启动参数允许的范围内直接授权；ACP 在启用写入或 Shell 后仍对每次非读取操作请求客户端批准。

其他常用选项：`--state-dir` 指定会话与回执目录，默认 `~/.autodev3/sessions`；`--session` 打开指定会话；`--json` 把事件流写成 JSONL；`--no-resources` 忽略项目技能和提示模板；`-` 从标准输入读取提示词。

ACP 服务：

```sh
./cli/build/install/autodev3/bin/autodev3 acp --workspace /absolute/path/to/repo
```

标准输出只写 JSON-RPC 帧。客户端传入的工作目录必须与启动时的工作区一致。当前入口不接受 MCP 服务器、额外工作区、客户端配置覆盖或图片提示。拟议的 JetBrains 配置见 [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md)；该配置尚未经过 Air 或 AI Assistant 实机验收。

## 测试

JVM 与 Android 测试使用上一节的 Gradle 任务。

Node 侧客户端测试需要先安装 CLI 发行物和 JS 开发库，再安装 ACP SDK：

```sh
cd autodev3
./gradlew jsNodeDevelopmentLibraryDistribution :cli:installDist
cd conformance
npm ci --ignore-scripts --no-fund --no-audit
node --test cli.test.mjs acp.test.mjs node.test.mjs runtime.test.mjs bash.test.mjs process.test.mjs
```

Pi 原版对照从仓库根目录运行。脚本会检出固定修订、构建或复用 JS 库，并把同一组未改动的上游测试分别跑在 Pi 与 Kotlin/JS 导出上。`find` 相关用例需要 `fd` 在 `PATH` 中。

```sh
# 在仓库根目录
node autodev3/conformance/run.mjs
# 已准备参考树且 JS 库已构建时：
node autodev3/conformance/run.mjs --no-build
```

对照测试使用模拟或本地夹具，不代表真实模型、真实设备或 JetBrains 客户端已经验收。

## 验收记录

以下记录来自 2026-12-27 在 Linux x86_64 上的实际运行。环境为 OpenJDK 21、Android SDK Platform 37.0、对照脚本使用的 Node 26.15.1。未运行的项目保持未验收，不把 Gradle 目标声明写成产品完成。

| 项目 | 结果 |
|---|---|
| `:schema:jvmTest` `:ai:jvmTest` `:agent:jvmTest` `:coding-agent:jvmTest` `:host:jvmTest` | 通过。XML 合计 222 个测试，失败、错误、跳过均为 0 |
| `:cli:test` | `NO-SOURCE` |
| `:cli:installDist` 与 `:host:installCli` | 成功。`autodev3 --help` 返回用法；缺少模型环境变量时退出码为 2 |
| `jsNodeDevelopmentLibraryDistribution` | 成功 |
| `conformance` 中 6 个 `node --test` 文件 | 32 通过，0 失败。覆盖打包 CLI、标准 ACP 客户端、Node SDK、运行时、Bash 与进程工具 |
| `:host:compileAndroidMain` `:host:testAndroidHostTest` | 通过。宿主 commonTest 在 Android 上 14 个测试，失败 0 |
| Pi 对照 `run.mjs --no-build` | `agent` 96 通过，`ai` 472 通过。随后 `sdk` 套件中 Kotlin 侧 419 / 421 通过。失败用例位于 `coding-agent/test/suite/regressions/request-size-overflow.test.ts`：`github-copilot` 与 `opencode-go` 两条 image-heavy 恢复。同一套件的 Pi 参考运行为 421 / 421。运行器在该失败处停止，`sessions` 与 `tools` 套件本次未跑完 |
| iOS 模拟器 / 真机编译、Wasm、浏览器测试 | 本次未运行 |
| JetBrains Air / AI Assistant 实机 ACP | 未验收 |
| 真实模型提供方 | 未验收。上表中的 CLI / ACP / Node 测试使用本机 HTTP 夹具 |

[GRADLE-PARALLEL.md](GRADLE-PARALLEL.md) 记录了更早提交上的并行与缓存测量，数字只适用于该报告中的机器和提交，不能当作当前验收结果。

## 文档

- [ARCHITECTURE.md](ARCHITECTURE.md) — 运行时决策、模块不变量和回合执行顺序
- [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md) — 编辑器只做 ACP 客户端的边界与验收清单
- [GRADLE-PARALLEL.md](GRADLE-PARALLEL.md) — 独立构建的并行、缓存和分片评估
- [NOTICE.md](NOTICE.md) — Pi 相关第三方声明

仓库根目录的 [README.md](../README.md) 同时保留 Xiuper / 旧版入口说明。AutoDev 2 稳定线见 [`autodev2` 分支](https://github.com/phodal/auto-dev/tree/autodev2)。

## 许可证

本仓库代码以 MPL 2.0 发布，见根目录 [`LICENSE`](../LICENSE)。Pi 改编与对照部分另见 [NOTICE.md](NOTICE.md)。
