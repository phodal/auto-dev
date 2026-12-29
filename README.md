# AutoDev 4

AutoDev 4 是独立的 Kotlin Multiplatform Coding Agent Runtime，提供 JVM CLI、ACP stdio、Node SDK、Durable 存储、Gateway 和远程 Worker。

当前仓库仅维护 AutoDev 4。旧 IDEA 插件、语言扩展、Jewel 界面、Compose Desktop、Web、移动端应用、VS Code 扩展，以及 `mpp-*` / `xiuper-*` 内核和发布流程均已移除。Android、iOS、JS、Wasm 的 KMP Runtime 目标保留，应用界面后续通过宿主端口或协议接入。

## 快速开始

使用 JDK 21。根目录 Wrapper 转发到 `autodev4/` 中唯一的 Gradle 构建。

```sh
./gradlew :cli:installDist
./autodev4/cli/build/install/autodev3/bin/autodev3 --help
```

CLI 可执行文件名 `autodev3` 和环境变量前缀 `AUTODEV3_` 暂时保留兼容性。密钥通过进程环境或显式 `--env-file` 提供。DeepSeek 示例见 [`.env.example`](.env.example)，默认模型为 `deepseek-flash`。

## 架构

```mermaid
flowchart TD
    Client[CLI / ACP / 嵌入式宿主] --> Host[host]
    Host --> Session[coding-agent]
    Host --> Code[codemode]
    Code --> Session
    Session --> Agent[agent]
    Agent --> AI[ai]
    Agent --> Schema[schema]
    Host --> Durable[durable]
    SQLite[storage-sqlite] --> Durable
    Postgres[storage-postgres] --> Durable
    Gateway[gateway] --> Host
    Worker[worker] --> Host
```

Host 绑定工作区、权限、执行目标和会话生命周期。Agent Loop 负责模型与工具循环，协议适配和平台 I/O 留在各自边界。完整依赖图、可扩展端口和当前平台限制见[架构设计](autodev4/ARCHITECTURE.md)。

- [中文使用说明](autodev4/README.zh-CN.md)包含 CLI、SDK 与构建方法。
- [ACP 接入说明](autodev4/IDE-INDEPENDENCE.md)说明编辑器协议与授权边界。
- [插件指南](autodev4/PLUGINS.md)说明 JVM、JS 与内置扩展。
- [验收记录](autodev4/CONFORMANCE.md)区分 Pi 对照与本地行为测试。
- [本次重构验证](autodev4/RESTRUCTURE-VALIDATION.md)记录删除范围、本地测试与真实 DeepSeek 验证。

## 本地验证

```sh
./gradlew :schema:jvmTest :ai:jvmTest :agent:jvmTest :coding-agent:jvmTest \
  :codemode:jvmTest :durable:jvmTest :storage-sqlite:test :storage-postgres:test \
  :host:jvmTest :gateway:test :worker:test :cli:test :cli:installDist
node --test autodev4/conformance/architecture.test.mjs
npm ci --prefix autodev4/conformance --ignore-scripts --no-audit --no-fund
node --test autodev4/conformance/acp.test.mjs autodev4/conformance/cli-acp.test.mjs
```

这些 ACP 测试启动真实 JVM 子进程，模型侧使用本地夹具。移动真机和编辑器产品接入需要独立验收。

## 历史与许可

旧产品源码和历史数据格式可查看[清理前的提交](https://github.com/phodal/auto-dev/tree/d17b1797d04bed41a0ab5bd70d4db30263df5f7c)。本次移除不修改用户机器上的配置、会话和密钥。

项目采用 [MPL 2.0](LICENSE)。Pi 相关许可见 [NOTICE](autodev4/NOTICE.md)。
