# 文档

仓库首页见 [README](../README.md)。下列文档从仓库根目录阅读，命令也在根目录执行。

## 使用

| 文档 | 内容 |
|---|---|
| [使用说明](usage.md) | CLI、ACP、DeepSeek、授权、会话、Node SDK 与离线示例 |
| [手机、桌面与终端接续](REMOTE-SESSIONS.md) | 个人服务、一次性配对、SSH 和 USB 转发、审批与断线恢复 |
| [English usage guide](usage.en.md) | English CLI, ACP, SDK, and build notes |
| [插件指南](PLUGINS.md) | JVM JAR、JS ESM、浏览器模块表与内置插件 |
| [编辑器接入](IDE-INDEPENDENCE.md) | ACP 配置、能力与限制 |
| [Code Mode](CODEMODE.md) | 只读 guest 脚本调用宿主工具 |
| [上下文引擎](CONTEXT-ENGINE.md) | 本地索引、预算组装与已批准记忆召回 |
| [可恢复检查示例](../examples/recoverable-checks/README.md) | 修改、失败、硬退出、取消和重连 |
| [真实模型订单验收](../examples/order-checks/README.md) | Flash 多轮编码、测试失败反馈、新进程续聊和独立审查 |

## 设计与验收

| 文档 | 内容 |
|---|---|
| [架构设计](ARCHITECTURE.md) | 模块边界、执行顺序、授权与回执 |
| [两层 Harness 演进](HARNESS-EVOLUTION.md) | 导出、挂载、隔离探测、领域经验库及独立对照 |
| [检查命令](CHECKS.md) | 对当前 Git 工作区运行 Node 测试并核对版本 |
| [云端会话与工作流](CLOUD-RUNTIME.md) | 异步受理、请求审批、跨进程恢复与 oMLX 验证 |
| [托管 Agent 平台](PLATFORM.md) | 组织、机器、工具审批、事件流与自托管入口 |
| [External Agent 独立委派](EXTERNAL-AGENTS.md) | 本机与远端 Agent 的授权、续聊、执行归属和故障恢复 |
| [Durable 保证](DURABLE-GUARANTEES.md) | 恢复、后端与验收范围 |
| [Pi 兼容性](CONFORMANCE.md) | 对照版本、覆盖范围与复现方法 |
| [并行构建](GRADLE-PARALLEL.md) | 缓存、耗时与 CI 分片建议 |
| [重构验证](RESTRUCTURE-VALIDATION.md) | 删除范围、本地测试与真实 DeepSeek 验证 |

本地验证命令见 [AGENTS.md](../AGENTS.md)。临时验证脚本放在 [test-scripts](test-scripts/)。
