# AutoDev 4

AutoDev 4 is a standalone Kotlin Multiplatform coding-agent runtime. It provides a JVM CLI, ACP over stdio, a Node SDK, durable storage, a gateway, and remote workers. Android, iOS, JS, and Wasm targets remain; editors and apps connect through host ports or protocols.

[中文](README.md)

## Quick start

Use JDK 21 and the Gradle Wrapper from the repository root. The JVM entry point does not need an Android SDK, Node, Xcode, or an IDE.

```sh
./gradlew :cli:installDist
export AUTODEV3_BIN="$PWD/cli/build/install/autodev3/bin/autodev3"
"$AUTODEV3_BIN" --help
```

The CLI binary is still named `autodev3`, and environment variables still use the `AUTODEV3_` prefix. Supply credentials through the process environment or an explicit `--env-file`. A DeepSeek template is in [`.env.example`](.env.example); the default model is `deepseek-flash`. `--help` prints Chinese usage.

After the model is configured, you can ask about a local project:

```sh
export AUTODEV3_MODEL='your-model-id'
export AUTODEV3_BASE_URL='https://api.example.com/v1'
"$AUTODEV3_BIN" --workspace /absolute/path/to/repo -- "Read the README and describe the project"
```

The default tools are read-only. Writes, shell, sessions, ACP, and the Node SDK are covered in the [usage guide](docs/usage.en.md).

## Architecture

```mermaid
flowchart TD
    Client[CLI / ACP / embedded host] --> Host[host]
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

The host binds the workspace, permissions, execution target, and session lifecycle. The agent loop owns the model and tool cycle. Protocol adapters and platform I/O stay at their own boundaries. The full dependency graph, extension ports, and current platform limits are in the [architecture notes](docs/ARCHITECTURE.md).

## Documentation

| Topic | Contents |
|---|---|
| [Usage guide](docs/usage.en.md) | CLI, ACP, DeepSeek, Node SDK, and offline examples |
| [Architecture](docs/ARCHITECTURE.md) | Module boundaries, turn order, authorization, and receipts |
| [Plugins](docs/PLUGINS.md) | JVM JARs, JS ESM, and bundled extensions |
| [Editor integration](docs/IDE-INDEPENDENCE.md) | ACP configuration, capabilities, and limits |
| [Code Mode](docs/CODEMODE.md) | Read-only guest scripts that call host tools |
| [Documentation index](docs/README.md) | Acceptance scope, check commands, durable guarantees, and build notes |
| [Recoverable checks example](examples/recoverable-checks/README.md) | Edit, failure, hard exit, cancel, and reconnect |

## License

This project is licensed under [MPL 2.0](LICENSE). Pi-related notices are in [NOTICE](NOTICE.md).
