# AutoDev 4

> **Work in Progress (WIP)** — CLI options, SDK APIs, and platform support may change before the stable release.

AutoDev is a coding agent that works directly in a local project. Ask it to trace a feature through the code, find the tests that cover it, and propose a change. The CLI starts with read-only tools. You decide when to let it edit files or run commands.

Use the JVM CLI from a terminal, connect an editor through the Agent Client Protocol (ACP), or embed the Kotlin Multiplatform runtime with the Node.js SDK.

[Usage guide](docs/usage.en.md) · [中文使用说明](docs/usage.md) · [Documentation index](docs/README.md)

## Try a repair without an API key

From the repository root on macOS or Linux, use JDK 21, Git, [Node.js 26](.node-version), and npm. The first build downloads dependencies.

```sh
./gradlew :gateway:recoverableChecks --args='--scenario normal'
```

The demo creates a separate Git repository under `build/recoverable-checks/`. Two tests fail because an addition function subtracts its arguments. A simulated model asks AutoDev to change `-` to `+`, then both tests pass. The edit and test runs are real. See [recoverable checks](examples/recoverable-checks/README.md) to try a crash, cancellation, or reconnect.

## Build the CLI

Run these commands from the repository root with JDK 21, Node.js, and npm. Gradle uses npm to install the QuickJS dependency for [Code Mode](docs/CODEMODE.md).

```sh
./gradlew :cli:installDist
export AUTODEV3_BIN="$PWD/cli/build/install/autodev3/bin/autodev3"
"$AUTODEV3_BIN" --help
```

The help output starts with `AutoDev 4` and is currently in Chinese. The executable keeps the name `autodev3` and the configuration variables keep the `AUTODEV3_` prefix for compatibility.

## Explore a project

Choose a model that supports tool calls and streaming over server-sent events (SSE). The example assumes an OpenAI-compatible Chat Completions server running locally. Replace the model ID and base URL with yours. For a remote service, use HTTPS and supply `AUTODEV3_API_KEY` through your environment if required. The provider can receive source code and tool output.

```sh
export AUTODEV3_MODEL='your-model-id'
export AUTODEV3_BASE_URL='http://127.0.0.1:8000/v1'
export AUTODEV3_API='openai-completions'
```

Try AutoDev on its own source. Run both commands from the repository root in the same shell. The second command reopens the first conversation.

```sh
"$AUTODEV3_BIN" --workspace "$PWD" --session cli-review -- \
  'Trace --allow-write from the CLI argument parser to the file tools. Cite the files.'

"$AUTODEV3_BIN" --workspace "$PWD" --session cli-review -- \
  'Which tests cover that behavior? Show me the smallest test command I can run.'
```

To explore another project, pass its absolute path to `--workspace` and choose a new session name. The CLI stores session history under `~/.autodev3/sessions` by default. See [model configuration](docs/usage.en.md#http-and-acp) for other protocols and the [DeepSeek example](.env.example).

## Control what the agent can do

| CLI option | Access granted for this invocation |
| --- | --- |
| Default | List, search, and read files in the workspace. |
| `--allow-write` | Edit existing files and write new ones in the workspace. |
| `--allow-shell` | Run Bash as your OS user. Commands can write files outside the workspace and access the network. |

Reopening a session restores the conversation. You must grant write or shell access again for each run. In ACP mode, the editor must also approve each edit, write, or shell command.

## Continue a session on your phone or desktop

With the model configured, run `"$AUTODEV3_BIN" server --approval`. Open [the local web client](http://127.0.0.1:18080/) and generate a one-time code with `"$AUTODEV3_BIN" server pair` in a second terminal. Run `"$AUTODEV3_BIN" attach main` to continue the same conversation from the terminal. The server starts in chat-only mode. Pass `--workspace /path/to/project` to enable read-only tools.

The server listens on loopback. Use an SSH tunnel, Android USB forwarding, or a trusted private HTTPS proxy for another device. All paired devices share the same permissions. See the [setup guide](docs/REMOTE-SESSIONS.md) for pairing and recovery.

## Integrate AutoDev

- **Editors** can launch `"$AUTODEV3_BIN" acp --workspace "$PWD"` over standard input and output. The client's working directory must match the workspace. See the [ACP setup guide](docs/IDE-INDEPENDENCE.md).
- **Node.js applications** can [create an agent session](docs/usage.en.md#node-sdk-and-trusted-extensions) and choose which tools to expose. The [plugin guide](docs/PLUGINS.md) covers Java and JavaScript extensions.
- **Runtime contributors** can start with the [architecture](docs/ARCHITECTURE.md), [build and test instructions](docs/usage.en.md#build-and-test), and [Pi compatibility tests](docs/CONFORMANCE.md). Android, iOS, and Wasm are [library targets](docs/usage.en.md#platforms) that require a host application.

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
    Host --> Context[context-engine]
    SQLite[storage-sqlite] --> Durable
    Postgres[storage-postgres] --> Durable
    Gateway[gateway] --> Host
    Worker[worker] --> Host
```

The host controls workspace access and records the outcome of each authorized action. The [gateway and workers](docs/CLOUD-RUNTIME.md) support remote execution. See [durable storage](docs/DURABLE-GUARANTEES.md) for how sessions recover after an interruption.

## License

AutoDev is licensed under the [Mozilla Public License 2.0](LICENSE). The [third-party notices](NOTICE.md) include the MIT license for the Pi runtime adaptations.
