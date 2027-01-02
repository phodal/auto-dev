# AutoDev 4

> **Work in Progress (WIP)** — CLI options, SDK APIs, and platform support may change before the stable release.

AutoDev is a coding agent that works directly in a local project. Ask it to trace a feature through the code, find the tests that cover it, and propose a change. The CLI starts with read-only tools. You decide when to let it edit files or run commands.

The Kotlin Multiplatform runtime runs from the terminal, connects to editors through the Agent Client Protocol (ACP), and exposes a Node.js SDK.

[Runtime guide](autodev4/README.md) · [Chinese guide](autodev4/README.zh-CN.md) · [Offline examples](autodev4/README.md#offline-examples)

## Build the CLI

Use JDK 21 and a POSIX shell. From the repository root, enter [`autodev4/`](autodev4/) to use its own Gradle wrapper. The wrapper at the repository root builds the earlier generation of AutoDev.

```sh
cd autodev4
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

Try AutoDev on its own source. Run both commands from `autodev4/` in the same shell. The second command reopens the first conversation.

```sh
"$AUTODEV3_BIN" --workspace "$PWD" --session cli-review -- \
  'Trace --allow-write from the CLI argument parser to the file tools. Cite the files.'

"$AUTODEV3_BIN" --workspace "$PWD" --session cli-review -- \
  'Which tests cover that behavior? Show me the smallest test command I can run.'
```

To explore another project, pass its absolute path to `--workspace` and choose a new session name. The CLI stores session history under `~/.autodev3/sessions` by default. See [model configuration](autodev4/README.md#http-and-acp) for other protocols and the [DeepSeek example](.env.example).

## Control what the agent can do

| CLI option | Access granted for this invocation |
| --- | --- |
| Default | List, search, and read files in the workspace. |
| `--allow-write` | Edit existing files and write new ones in the workspace. |
| `--allow-shell` | Run Bash as your OS user. Commands can write files outside the workspace and access the network. |

Reopening a session restores the conversation. You must grant write or shell access again for each run. In ACP mode, the editor must also approve each edit, write, or shell command.

## Integrate AutoDev

- **Editors** can launch `"$AUTODEV3_BIN" acp --workspace "$PWD"` over standard input and output. The client's working directory must match the workspace. See the [ACP setup guide](autodev4/IDE-INDEPENDENCE.md).
- **Node.js applications** can [create an agent session](autodev4/README.md#node-sdk-and-trusted-extensions) and choose which tools to expose. The [plugin guide](autodev4/PLUGINS.md) covers Java and JavaScript extensions.
- **Runtime contributors** can start with the [architecture](autodev4/ARCHITECTURE.md), [build and test instructions](autodev4/README.md#build-and-test), and [Pi compatibility tests](autodev4/CONFORMANCE.md). Android, iOS, and Wasm are [library targets](autodev4/README.md#platforms) that require a host application.

## Earlier versions

For AutoDev 3 (Xiuper), see [mpp-core](mpp-core/README.md) and [mpp-ui](mpp-ui/README.md). AutoDev 2 is available on the [autodev2 branch](https://github.com/phodal/auto-dev/tree/autodev2).

## License

AutoDev is licensed under the [Mozilla Public License 2.0](LICENSE). The [third-party notices](autodev4/NOTICE.md) include the MIT license for the Pi runtime adaptations.
