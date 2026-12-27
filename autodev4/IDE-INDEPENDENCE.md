# AutoDev 4 架构建议：让 IDEA 只做 ACP 客户端

2026-12-27 · 供主线设计评审 · 补充 [运行时架构](ARCHITECTURE.md)

**目标是让 AutoDev 在没有安装 JetBrains 产品的机器上也能完成同一项编码任务。** IDEA 用户通过 JetBrains 自带的 ACP 客户端使用 AutoDev。新内核、业务插件和本地执行都不需要 IntelliJ SDK、PSI 或 IDEA MCP。

本文建议调整原架构中“接 IDE 编辑缓冲区”的计划。保留旧版入口和用户数据，不迁移旧的 IDEA 扩展点，不在新架构中建设 `hosts/intellij`。下文的 ACP 命令、插件接口和验收项是拟议方案。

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

## 最小落地顺序

1. **先做无 IDE 的闭环。** 在已有独立 CLI 上跑通只读分析、受控编辑、取消和恢复。沿用现有核心模块，先不重排目录。
2. **增加 JVM ACP 入口。** 参考旧版 [AcpAgentServer](../mpp-core/src/jvmMain/kotlin/cc/unitmesh/agent/acp/AcpAgentServer.kt) 的协议映射，避免依赖旧模块。[ACP Kotlin SDK](https://github.com/agentclientprotocol/kotlin-sdk) 放在 JVM 适配层，协议类型不进入 commonMain。标准输出只写协议帧，日志走标准错误。
3. **抽出共享插件生命周期。** 将 JS 扩展中的通用注册、调度、释放规则下沉到 commonMain。JS 保留 Promise、对象转换和平台加载。先用 Code Review 验证业务复用，用可选的 CodeGraph 验证服务缺失与降级。
4. **最后验证客户端。** 先用标准 ACP 测试客户端启动真实子进程，再用 JetBrains Air 验证同一发行物。通过后再评估进入 ACP Registry。

## JetBrains 接入示例

目标命令为 `autodev acp`。实现后，将以下条目合并到 `~/.jetbrains/acp.json`，将命令替换为本机实际路径。两个 MCP 开关仅控制客户端转交的服务，AutoDev 仍需独立执行自己的授权策略。

```json
{
  "agent_servers": {
    "AutoDev": {
      "command": "/absolute/path/to/autodev",
      "args": ["acp"],
      "use_idea_mcp": false,
      "use_custom_mcp": false
    }
  }
}
```

JetBrains 已公开说明 [Air 使用 ACP 运行独立的 Copilot CLI](https://blog.jetbrains.com/air/2026/11/github-copilot-in-air/)。[Air 官方文档](https://www.jetbrains.com/help/air/air-in-ides-manage-agents.html) 与 [AI Assistant 官方文档](https://www.jetbrains.com/help/ai-assistant/acp.html) 均提供自定义 Agent 配置。组织策略可能限制自定义 Agent。终端入口不应受该配置影响。

## 合并前的验收清单

- [ ] 在没有 IntelliJ SDK 和 JetBrains 安装的环境构建并运行核心、业务插件和 CLI。依赖图不含 IntelliJ Platform、PSI、Jewel 或旧版 AutoDev 模块。
- [ ] 同一工作区分别从 CLI 和 ACP 提交任务。核对工具权限、实际文件差异和恢复后的会话，允许展示方式不同。
- [ ] ACP 完成初始化、创建会话、流式输出、工具更新、拒绝审批和取消。只声明已实现能力，重试期间不提前结束，取消旧请求不会误伤新运行。
- [ ] 关闭两个 MCP 开关，在真实 JetBrains 客户端完成一次读取和授权编辑。另测拒绝写入后文件内容不变。
- [ ] 两个工作区同时加载不同插件配置，验证工具不串用、卸载无残留、重载失败仍可使用旧版本。
- [ ] Pi 原版对照、KMP 跨端测试、ACP 子进程测试与真实 IDE 验收分开报告。模拟模型结果单独标注。
