# AutoDev 4

AutoDev 4 是独立的 Kotlin Multiplatform Coding Agent Runtime，提供 JVM CLI、ACP stdio、Node SDK、Durable 存储、Gateway 和远程 Worker。Android、iOS、JS 和 Wasm 目标保留，编辑器与应用通过宿主端口或协议接入。

[English](README.en.md)

## 快速开始

使用 JDK 21，在仓库根目录运行 Gradle Wrapper。JVM 入口无需 Android SDK、Node、Xcode 或 IDE。

```sh
./gradlew :cli:installDist
export AUTODEV3_BIN="$PWD/cli/build/install/autodev3/bin/autodev3"
"$AUTODEV3_BIN" --help
```

CLI 可执行文件名 `autodev3` 和环境变量前缀 `AUTODEV3_` 暂时保留兼容性。密钥通过进程环境或显式 `--env-file` 提供。DeepSeek 示例见 [`.env.example`](.env.example)，默认模型为 `deepseek-flash`。

配置模型后即可对本地项目提问：

```sh
export AUTODEV3_MODEL='your-model-id'
export AUTODEV3_BASE_URL='https://api.example.com/v1'
"$AUTODEV3_BIN" --workspace /absolute/path/to/repo -- '读取 README 并说明项目结构'
```

默认只开放只读工具。写入、Shell、会话、ACP 和 Node SDK 见[使用说明](docs/usage.md)。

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

Host 绑定工作区、权限、执行目标和会话生命周期。Agent Loop 负责模型与工具循环，协议适配和平台 I/O 留在各自边界。完整依赖图、可扩展端口和当前平台限制见[架构设计](docs/ARCHITECTURE.md)。

## 文档

| 主题 | 说明 |
|---|---|
| [使用说明](docs/usage.md) | CLI、ACP、DeepSeek、Node SDK 与离线示例 |
| [架构设计](docs/ARCHITECTURE.md) | 模块边界、执行顺序与授权回执 |
| [插件指南](docs/PLUGINS.md) | JVM JAR、JS ESM 与内置扩展 |
| [编辑器接入](docs/IDE-INDEPENDENCE.md) | ACP 配置、能力与限制 |
| [Code Mode](docs/CODEMODE.md) | 只读 guest 脚本调用宿主工具 |
| [文档目录](docs/README.md) | 验收范围、检查命令、Durable 保证与构建记录 |
| [可恢复检查示例](examples/recoverable-checks/README.md) | 修改、失败、硬退出、取消和重连 |

## 许可

项目采用 [MPL 2.0](LICENSE)。Pi 相关许可见 [NOTICE](NOTICE.md)。
