# AutoDev 4 的独立运行时与 ACP 客户端

2026-12-27 · 补充 [运行时架构](ARCHITECTURE.md)

**目标是让 AutoDev 在没有安装 JetBrains 产品的机器上也能完成同一项编码任务。** IDEA 用户通过 JetBrains 自带的 ACP 客户端使用 AutoDev。新内核、业务插件和本地执行都不需要 IntelliJ SDK、PSI 或 IDEA MCP。

旧版 JetBrains 插件、Desktop、Web、移动端应用、Server、VS Code 扩展，以及对应内核、构建和发布流程已移除。用户机器上的配置与会话保持原样。JetBrains 编辑器通过 ACP 接入。新版直接使用已保存文件，无需迁移 IDEA 扩展点或建设 `hosts/intellij`。[JVM 适配器](../cli/src/main/kotlin/cc/unitmesh/autodev/cli/Acp.kt)已通过标准 ACP 客户端的真实子进程测试，真实 JetBrains 客户端尚未验收。

## 先确定产品边界

```text
JetBrains Air / AI Assistant / 其他 ACP 客户端
                       │ JSON-RPC over stdio
                       ▼
                 AutoDev ACP 适配器 ──┐
CLI / Desktop / Web / Mobile ────────┤
                                    ▼
                         宿主绑定与 AgentSession
                         ├── Agent Loop → 模型
                         ├── 会话日志、分支与压缩
                         └── 已授权的插件与工作区工具
```

客户端可以提交请求、展示进度、响应审批和取消任务。AutoDev 管理模型、工作区、会话历史、文件操作和进程。首次接入以磁盘上的已保存文件为准，不承诺读取未保存缓冲区、原生 PSI 重构、行内补全或自定义编辑器组件。客户端显式传入的上下文不能扩大文件访问范围。

| 旧耦合点 | 新边界 | 缺少能力时 |
|---|---|---|
| Project、VirtualFile、编辑器状态 | 宿主校验工作目录并绑定工作区，使用文件端口 | 不可访问时明确拒绝，禁止切换到其他目录 |
| PSI、UAST、语言扩展点 | 基础搜索与文件工具，按需安装 LSP、CodeGraph 或编译器插件 | 只发布可执行工具，文本匹配不能冒充语义引用 |
| ExtensionPoint、全局工具注册表 | 作用域内注册服务、工具和事件处理器 | 必需服务缺失时禁用对应插件并说明原因 |
| ToolWindow、Jewel、IDEA Action | ACP 消息、工具进度、可用命令和权限请求 | 客户端不支持富展示时保留文本结果 |
| IntelliJ Gradle Plugin、IDE 版本矩阵 | 独立 CLI 发行物，ACP 入口单独验证 | 终端仍可独立使用 |

## 插件体系如何取舍

**Pi 定义一次运行的行为。** 保留 Agent Loop、工具顺序、steer、follow-up、会话树、压缩和事件语义。让扩展通过工具、命令、Skills、提示模板和生命周期钩子参与。一次底层 `agent_end` 后仍可能重试或压缩，ACP 的最终响应应等待会话真正结束。参见 [Pi 扩展接口](https://github.com/earendil-works/pi/blob/295ba95efc37a1096fe9aea1f6ee518447968008/packages/coding-agent/docs/extensions.md)。

**DSH 的 Cordis 设计用于组织插件。** 在 KMP 共享层提供类型化服务、依赖声明、作用域和可释放的注册句柄。只保留一套 Agent Loop 与主会话日志。插件按依赖图启动，拒绝循环依赖和未声明的同名覆盖。重载先校验新配置，失败保留上一版，正在执行的任务继续使用原来的工具版本。参见 [DeepSeek Harness 架构](https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/architecture.md)。

**沿用 AiWorkforce 的宿主责任划分。** 插件声明所需能力，宿主固定主体、工作区、执行目标与运行 ID，并校验最终参数。模型看到的工具和实际可调用工具来自同一份授权配置。用户批准一次写入不会自动授权 Shell。写入结果未知时先查回执，禁止直接重放。进程内插件只加载受信代码。

建议按运行时、工作区、会话和单次运行分配资源。工作区关闭时释放语言服务，会话结束时撤销工具与订阅，任务取消时回收进程。业务插件只依赖共享契约。JVM、JS、Wasm、Android、iOS 分别声明可用能力，不要求每个平台都能动态加载代码。

## 当前实现

1. 通过[独立 CLI](../README.md)进行只读分析、受控编辑和恢复。CLI 与 ACP 复用 JVM Host、文件工具、会话目录和授权机制。
2. [ACP Kotlin SDK](https://github.com/agentclientprotocol/kotlin-sdk) 留在 JVM 适配层，协议类型不进入 commonMain。标准输出只写协议帧，日志走标准错误。
3. [只读代码审查示例](../host/src/jvmTest/kotlin/cc/unitmesh/autodev/host/jvm/LocalPluginTest.kt) 通过共享插件接口使用受限文件端口。插件代码本身需可信。CodeGraph 和 LSP 仍是后续可选能力。
4. [标准 ACP 测试客户端](../conformance/acp.test.mjs) 驱动实际打包程序。真实 JetBrains Air 和 AI Assistant 的验证单独记录。

## JetBrains 接入示例

先按[快速开始](../README.md)安装 CLI，确保客户端启动进程时能取得模型环境变量。以下是可合并到 `~/.jetbrains/acp.json` 的示例。把程序和项目路径改为绝对路径。客户端请求的工作目录须与启动时指定的工作区相同。示例默认只读。需要编辑时在 `args` 末尾加 `--allow-write`，每次写入仍须客户端批准。不要把密钥写入项目配置。

```json
{
  "agent_servers": {
    "AutoDev": {
      "command": "/absolute/path/to/auto-dev/cli/build/install/autodev3/bin/autodev3",
      "args": ["acp", "--workspace", "/absolute/path/to/repo"],
      "use_idea_mcp": false,
      "use_custom_mcp": false
    }
  }
}
```

JetBrains 已公开说明 [Air 使用 ACP 运行独立的 Copilot CLI](https://blog.jetbrains.com/air/2026/11/github-copilot-in-air/)。[Air 官方文档](https://www.jetbrains.com/help/air/air-in-ides-manage-agents.html) 与 [AI Assistant 官方文档](https://www.jetbrains.com/help/ai-assistant/acp.html) 均提供自定义 Agent 配置。组织策略可能限制自定义 Agent。终端入口不应受该配置影响。

## 合并前的验收清单

- [ ] 在没有 IntelliJ SDK 和 JetBrains 安装的环境构建并运行核心、业务插件和 CLI。依赖图不含 IntelliJ Platform、PSI、Jewel 或旧版 AutoDev 模块。
- [x] [CLI 和 ACP 交接同一会话](../conformance/cli-acp.test.mjs)。三个打包 JVM 进程顺序运行，ACP 批准一次编辑并拒绝写入，CLI 重新打开后保持只读。核对实际文件、回执和 JSONL 父链。
- [x] ACP 完成初始化、创建会话、流式输出、工具更新、拒绝审批和取消。只声明已实现能力，重试期间不提前结束，取消旧请求不会误伤新运行。
- [ ] 关闭两个 MCP 开关，在真实 JetBrains 客户端完成一次读取和授权编辑。另测拒绝写入后文件内容不变。
- [x] [两个工作区并发加载不同插件配置](../host/src/commonTest/kotlin/cc/unitmesh/autodev/host/plugins/PluginWorkspaceIsolationTest.kt)，验证同名工具隔离、卸载无残留、重载失败仍可使用旧版本。
- [x] Pi 原版对照、KMP 跨端测试、ACP 子进程测试与真实 IDE 验收分开报告。模拟模型结果单独标注。
