# Usage guide

[Home](../README.en.md) · [中文说明](usage.md) · [Documentation index](README.md)

> **WIP (Work in Progress)**  
> AutoDev 4.0 is under active rewrite. Commands, module boundaries, and acceptance coverage will keep changing. Treat the [Acceptance](#acceptance) section as the current record of what has been verified.

AutoDev 4.0 is a Kotlin Multiplatform coding agent you can run without an IDE. It rewrites the [Pi](https://github.com/earendil-works/pi) execution model as an independent build at the repository root. The JVM CLI can complete a coding task on a machine with no JetBrains product installed. Editors connect as ACP clients over stdio.

The CLI binary is named `autodev3`. Environment variables use the `AUTODEV3_` prefix. Compatibility is checked against [Pi 1.12.0 · 295ba95](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008). See [NOTICE.md](../NOTICE.md) for the Pi license.

The repository root has its own Gradle Wrapper (9.8.1). Runtime code is the Kotlin compiled here. JS files under `*/js/` bind JavaScript APIs to those libraries. The bindings fail at import if a required Kotlin library is missing.

See the [architecture](ARCHITECTURE.md), [plugin guide](PLUGINS.md) and [Pi compatibility report](CONFORMANCE.md).

## Quick start

Use JDK 21 and the Wrapper at the repository root. You can build the JVM CLI without an Android SDK, Node, Xcode or an IDE. [中文版](usage.md)

```sh
./gradlew --configuration-cache --max-workers=2 :cli:installDist
export AUTODEV3_BIN="$PWD/cli/build/install/autodev3/bin/autodev3"
"$AUTODEV3_BIN" --help
```

`--help` prints Chinese usage. The executable lives at `cli/build/install/autodev3/bin/autodev3`. `:host:installCli` copies the same distribution to `host/build/install/autodev3`.

Choose an endpoint that supports SSE and tool calls.

```sh
export AUTODEV3_MODEL=your-model-id
export AUTODEV3_BASE_URL=https://api.example.com/v1
export AUTODEV3_API=openai-completions
export AUTODEV3_API_KEY=...   # required for mistral-conversations, pi-messages, openai-codex-responses
```

`AUTODEV3_BASE_URL` must be HTTPS, or HTTP on `127.0.0.1`, `localhost`, or `[::1]`. The URL cannot contain credentials, a query string, or a fragment. `--env-file PATH` loads model settings from that file only.

```sh
"$AUTODEV3_BIN" --workspace /absolute/path/to/repo -- "Summarize this repository"
"$AUTODEV3_BIN" --workspace /absolute/path/to/repo --session review -- "Read the README"
"$AUTODEV3_BIN" --workspace /absolute/path/to/repo --allow-write -- "Update the README title"
"$AUTODEV3_BIN" --workspace /absolute/path/to/repo --allow-write --allow-shell -- "Run the unit tests"
```

| Flag | What it does |
|---|---|
| `--workspace PATH` | Project directory. Defaults to the current directory |
| `--state-dir PATH` | Session journals and receipts. Defaults to `~/.autodev3/sessions` |
| `--session ID` | Create or reopen a named session |
| `--store files` or `--store sqlite` | Session storage. Defaults to `files` (`SessionDirectory`). `sqlite` uses the atomic SQLite backend |
| `--allow-write` | Enable `edit` and `write` inside the workspace |
| `--allow-shell` | Enable local Bash with the current user's OS permissions |
| `--env-file PATH` | Read model settings and credentials only from the named file |
| `--plugins PATH` | Load a trusted Java plugin manifest |
| `--list-commands` / `--command NAME` | Offline plugin commands. Require `--plugins` |
| `--project-context` | Send workspace `AGENTS` / `CLAUDE` files and `.autodev3` system prompts to the model |
| `--no-resources` | Skip project skills and prompt templates |
| `--json` | Write the event stream as JSONL |
| `--context-window N` | Enable automatic compaction with the actual context limit |
| `--reserve-tokens N`, `--keep-recent-tokens N` | Set the reserved and recent token budgets for smaller windows |
| `-` | Read the prompt from stdin |

By default the CLI exposes `read`, `ls`, `find`, and `grep`. File tools stay inside `--workspace`. `--allow-shell` runs Bash as the current user. That process can read or write outside the workspace. `--workspace` is Bash's working directory.

Project skills and templates live under `.autodev3/skills/<name>/SKILL.md` and `.autodev3/prompts/*.md`. Call them with `/skill:<name>` or `/<template>`. `--project-context` and `--no-resources` cannot be combined. Automatic compaction stays off until `--context-window` or `AUTODEV3_CONTEXT_WINDOW` is set.

## HTTP and ACP

CLI and ACP send model requests over HTTP with SSE. `AUTODEV3_API` selects the protocol.

| `AUTODEV3_API` | Path when the base URL ends in `/v1` | Credential |
|---|---|---|
| `openai-completions` (default) | `/v1/chat/completions` | Bearer |
| `openai-responses` | `/v1/responses` | Bearer |
| `anthropic-messages` | `/v1/messages` | `x-api-key` |
| `mistral-conversations` | `/v1/chat/completions` | Bearer |
| `pi-messages` | `/v1/messages` | Bearer |
| `openai-codex-responses` | `/v1/codex/responses` | Bearer, optional `AUTODEV3_ACCOUNT_ID` |

The CLI uses SSE. Embedded JVM hosts can inject a Codex WebSocket pool.

### DeepSeek

Use the repository's [example](../.env.example) to create a private `.env` with the account's model ID and `DEEPSEEK_API_KEY`. Run `"$AUTODEV3_BIN" --env-file .env --workspace /absolute/path/to/repo -- "Read the README"` when ready to send a request. The JVM CLI and ACP use that key only with the DeepSeek HTTPS endpoint at the root or `/v1`. Local shell commands and trusted plugins run with OS permissions and can read private files.

### ACP over stdio

```sh
"$AUTODEV3_BIN" acp --workspace /absolute/path/to/repo
```

ACP writes JSON-RPC frames to stdout. The client working directory must match the workspace chosen at launch. After writes or shell are enabled, ACP still asks the client to approve each non-read operation. The server rejects forwarded MCP servers, extra workspace roots, client config overrides, and image prompts. A JetBrains `acp.json` snippet is in [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md). Air and AI Assistant have not been verified yet.

## Offline examples

These commands stay on the local machine. Build the CLI distribution first. Node examples also need the JS libraries (`./gradlew jsNodeDevelopmentLibraryDistribution`) and the Node version in [`.node-version`](../.node-version).

### Java command plugin

```sh
mkdir -p build/plugin-demo/classes
javac --release 17 -cp "cli/build/install/autodev3/lib/*" -d build/plugin-demo/classes \
  examples/plugins/java-command/CommandExtension.java
jar --create --file build/plugin-demo/java-command.jar \
  -C build/plugin-demo/classes . -C examples/plugins/java-command META-INF
cp examples/plugins/java-command/plugins.json build/plugin-demo/plugins.json
"$AUTODEV3_BIN" --plugins build/plugin-demo/plugins.json --workspace "$PWD" --list-commands
"$AUTODEV3_BIN" --plugins build/plugin-demo/plugins.json --workspace "$PWD" --command echo -- ping
```

Successful output is `echo` from `--list-commands` and `ping` from `--command`. `--list-commands` and `--command` cannot be combined with ACP, `--env-file`, `--session`, or `--state-dir`.

### Node ESM

```sh
node examples/plugins/sdk/run.mjs
node examples/plugins/route-demo.mjs
node examples/plugins/standalone/run.mjs
```

The SDK script prints `low auto -> quick quick` and `high auto -> deep deep`. The host router prints `one -> offline/small` and `two -> offline/large`. The trusted discovery script prints `standalone local.mjs hello` and the bound directory. Details and the Java router manifest are in [PLUGINS.md](PLUGINS.md).

## Node SDK and trusted extensions

```sh
./gradlew jsNodeDevelopmentLibraryDistribution
node --input-type=module <<'JS'
import { createAgentSession, createReadTool } from "./coding-agent/js/index.mjs";
const cwd = process.cwd();
const { session } = await createAgentSession({
  cwd,
  model: {
    id: process.env.AUTODEV3_MODEL,
    provider: "local",
    api: process.env.AUTODEV3_API ?? "openai-completions",
    baseUrl: process.env.AUTODEV3_BASE_URL,
  },
  tools: [createReadTool(cwd)],
  getApiKey: () => process.env.AUTODEV3_API_KEY,
});
try {
  await session.prompt("Summarize README.md");
  console.log(session.messages.at(-1));
} finally {
  session.dispose();
}
JS
```

[`coding-agent/js/index.mjs`](../coding-agent/js/index.mjs) registers only the tools the caller passes. [`trusted-local.mjs`](../coding-agent/js/trusted-local.mjs) enables Pi-style local files and Bash for a trusted host. [`host/js/index.mjs`](../host/js/index.mjs) is `ExtensionHost`. [`coding-agent/js/extensions.mjs`](../coding-agent/js/extensions.mjs) loads explicit factories or local `.mjs` / `.js` files. For trusted discovery, use [trusted-extensions.mjs](../coding-agent/js/trusted-extensions.mjs) or [trusted-resources.mjs](../coding-agent/js/trusted-resources.mjs) with explicit `cwd` and `agentDir`. The [package manager](../coding-agent/js/package-manager.mjs) reads local resources and caches. Remote installation requires a host implementation. The SDK's `pi.exec` requires an explicit `execCommand` capability.

CLI, ACP and `ExtensionHost` load plugins from explicit registrations. Loaded plugins inherit process permissions. The host fixes each `PluginGrant` at creation. JVM opens self-contained JARs through ServiceLoader, JS loads ESM, and Android, iOS and Wasm select bundled plugins by exact `id@version`.

## Architecture

```mermaid
flowchart TD
  IDE["IDE / editor"] -. ACP stdio .-> ACP["cli · JVM ACP adapter"]
  Term["Terminal CLI"] --> Host
  ACP --> Host
  Node["Node SDK · coding-agent JS exports"] --> Coding
  Host["host · authorization / receipts / plugins / session ownership"] --> Coding["coding-agent · AgentSession / session tree / compaction"]
  Coding --> Agent["agent · Agent / AgentLoop / runToolCall"]
  Agent --> AI["ai · Model / Transcript / Stream"]
  Agent --> Schema["schema · argument validation and coercion"]
  Host --> Journal["Session journal and receipts outside the workspace"]
  Provider["HTTP SSE model adapter"] --> AI
```

Compile dependencies run `schema` → `ai` → `agent` → `coding-agent` → `host` → `cli`. `agent` also depends on `schema`. The host injects workspace, process, authorization, and receipt ports when a session is assembled. Shared core code does not own a working directory, network account, approval UI, tool-name allowlist, or platform task state.

For each run the host fixes the principal, session, execution target, and tool versions. Write and process tools authorize the final arguments, then claim a receipt. Session journals live outside the workspace, and one session allows a single writer at a time.

| Module | Role |
|---|---|
| `schema` | JSON Schema subset for tool arguments, validation, coercion, and error paths |
| `ai` | Model descriptors, transcripts, streaming, HTTP transports |
| `agent` | Stateless loop, tool batches, hooks, and the stateful Agent |
| `coding-agent` | AgentSession, session tree, compaction, project resources, built-in tools |
| `durable` | Single-writer leases, fencing tokens, and atomic DurableStore commits |
| `storage-sqlite` | JVM SQLite backend for DurableStore, receipts, and leases |
| `storage-postgres` | JVM PostgreSQL backend for DurableStore, leases, memos, and documents |
| `host` | Session ownership, execution location, authorization, receipts, plugin lifecycle |
| `gateway` | Ktor session API, snapshot/delta watch, submit, steer, and follow-up |
| `worker` | Remote execution plane. Authorization and receipts stay on the host |
| `cli` | JVM executable `autodev3`, including prompt mode, offline `--command`, and `acp` |

## Platforms

| Surface | Status |
|---|---|
| JVM CLI, ACP stdio, Java JAR plugins | Available |
| Node SDK, ESM plugins, trusted discovery | Available after JS libraries are built |
| Android / iOS | KMP targets with HTTP transports. Bundled plugins only. No local workspace host or standalone CLI |
| Wasm | Fetch HTTP transport. Bundled plugins only. No local workspace host or standalone CLI |
| JetBrains ACP clients | Standard ACP test client covers the subprocess protocol. Air / AI Assistant verification is still open |

旧版 `mpp-*`、`xiuper-*` 应用和 IDEA 插件已移除。当前保留独立 Runtime 及其 CLI、ACP、SDK、Gateway 和 Worker 入口。

## Build and test

Run these from the repository root using the Gradle Wrapper.

| Component | Version or requirement |
|---|---|
| Gradle Wrapper | 9.8.1 |
| Kotlin | 2.5.0 |
| Android Gradle Plugin | 9.4.1, `compileSdk = 37`, `minSdk = 24` |
| JVM target | 17 |
| Node | [`.node-version`](../.node-version) pins 26.15.1 |
| Android SDK | Platform 37 for Android targets and the full build |

```sh
./gradlew :schema:jvmTest :ai:jvmTest :agent:jvmTest :coding-agent:jvmTest :context-engine:jvmTest :durable:jvmTest \
  :storage-sqlite:test :storage-postgres:test :host:jvmTest :gateway:test :worker:test \
  :cli:test :cli:installDist
```

`:host:installCli` copies the same distribution to `host/build/install/autodev3`.

JS development libraries:

```sh
./gradlew jsNodeDevelopmentLibraryDistribution
```

The first comparison prepares a pinned Pi checkout. Install Git, npm, `fd` and `rg` before running it. Later runs can add `--offline`. See [CONFORMANCE.md](CONFORMANCE.md) for the full prerequisites.

```sh
npm ci --prefix conformance --ignore-scripts --no-audit --no-fund
node conformance/run.mjs --no-build
node --test --test-timeout=60000 conformance/*.test.mjs
```

These suites use fixtures or local fakes. Passing them does not mean a live paid model, a physical device, or a JetBrains client has been accepted.

仓库仅保留 AutoDev 4 的构建与测试流程，其中包含 Durable、Gateway、Worker 和 ACP 子进程验证。

## Acceptance

Mainline dual-run against Pi 1.12.0 `295ba95efc37a1096fe9aea1f6ee518447968008`. Each group is counted separately.

| Group | Result |
|---|---|
| `agent` | Independent 5/5 (4 runtime files + 1 types) |
| `schema` | 8/8 files. The 7 runtime files yielded 8,746 passes including upstream expected failures, with 2 skips. `tsc` also checks `typebox-static` and `builders` |
| `ai` | 71 of 211 upstream files, including 2 supplementary files |
| `coding-agent` | 176 of 389 upstream files, including 23 supplementary files |
| Main runtime group | 2514 passed, 4 skipped |
| Supplementary | 666 passed, 5 skipped |
| Direct comparisons, shared scenarios and AutoDev contract tests | 308 passed |

Live model providers, physical devices and JetBrains IDE clients still need separate verification.

## Further reading

- [ARCHITECTURE.md](ARCHITECTURE.md) — runtime decisions, module invariants, and turn execution order
- [PLUGINS.md](PLUGINS.md) — Java JAR, Node ESM, bundled plugins, and grant boundaries
- [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md) — editor-as-ACP-client boundary and acceptance checklist
- [CONFORMANCE.md](CONFORMANCE.md) — Pi comparison scope and how to read a run
- [GRADLE-PARALLEL.md](GRADLE-PARALLEL.md) — parallel builds, caches, and CI sharding notes
- [NOTICE.md](../NOTICE.md) — third-party notices for Pi

## License

Pi adaptations and compatibility work are covered by [NOTICE.md](../NOTICE.md).
