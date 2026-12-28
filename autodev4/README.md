# AutoDev 4.0

> **WIP (Work in Progress)**  
> AutoDev 4.0 is under active rewrite. Commands, module boundaries, and acceptance coverage will keep changing. Treat the [Acceptance](#acceptance) section as the current record of what has been verified.

AutoDev 4.0 is a Kotlin Multiplatform coding agent you can run without an IDE. It rewrites the [Pi](https://github.com/earendil-works/pi) execution model as an independent build in this directory. The JVM CLI can complete a coding task on a machine with no JetBrains product installed. Editors connect as ACP clients over stdio: they send prompts, show progress, cancel work, and approve one operation at a time.

The CLI binary is named `autodev3` and its environment variables use the `AUTODEV3_` prefix.

This build uses its own Gradle Wrapper (9.8.1). It does not import the older `mpp-core`, Koog, DevIns, UI, or test modules. Compatibility is checked against [Pi 1.12.0 · 295ba95](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008). See [NOTICE.md](NOTICE.md) for the Pi license.

Deeper design notes: [ARCHITECTURE.md](ARCHITECTURE.md), [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md), [GRADLE-PARALLEL.md](GRADLE-PARALLEL.md).

## Quick start

You need JDK 17 or newer, an Android SDK (`compileSdk` 37), and `ANDROID_HOME` or `ANDROID_SDK_ROOT`. The Android SDK is required at configuration time even for the JVM CLI.

```sh
cd autodev4
export ANDROID_HOME=/path/to/Android/sdk
./gradlew :cli:installDist
```

The executable is `cli/build/install/autodev3/bin/autodev3`. Point it at an OpenAI-compatible endpoint:

```sh
export AUTODEV3_MODEL=your-model-id
export AUTODEV3_BASE_URL=https://api.example.com/v1
export AUTODEV3_API_KEY=...   # if the endpoint requires a key
```

`AUTODEV3_BASE_URL` must be HTTPS, or HTTP on localhost. The URL cannot contain credentials, a query string, or a fragment.

```sh
./cli/build/install/autodev3/bin/autodev3 --help
./cli/build/install/autodev3/bin/autodev3 --workspace /path/to/repo -- "Summarize this repository"
./cli/build/install/autodev3/bin/autodev3 --workspace /path/to/repo --allow-write -- "Update the README title"
./cli/build/install/autodev3/bin/autodev3 --workspace /path/to/repo --allow-write --allow-shell -- "Run the unit tests"
```

`--help` currently prints Chinese usage text. The flags themselves are:

| Flag | What it does |
|---|---|
| `--workspace PATH` | Project directory. Defaults to the current directory |
| `--state-dir PATH` | Session journals and receipts. Defaults to `~/.autodev3/sessions` |
| `--session ID` | Create or reopen a named session |
| `--store files` or `--store sqlite` | Session storage. Defaults to `files` (`SessionDirectory`). `sqlite` uses the atomic SQLite backend |
| `--allow-write` | Enable `edit` and `write` inside the workspace |
| `--allow-shell` | Enable local Bash with the current user's OS permissions |
| `--no-resources` | Skip project skills and prompt templates |
| `--json` | Write the full event stream as JSONL |
| `-` | Read the prompt from stdin |

By default the CLI can only read and search (`read`, `ls`, `find`, `grep`). File tools stay inside the workspace. `--allow-write` enables `edit` and `write`. `--allow-shell` enables local Bash with the current user's OS permissions. `--workspace` is Bash's working directory, not a sandbox: an approved shell command can read or write outside that directory, including when `--allow-write` is off.

To let an editor drive the same runtime:

```sh
./cli/build/install/autodev3/bin/autodev3 acp --workspace /absolute/path/to/repo
```

ACP writes JSON-RPC frames to stdout. The client working directory must match the workspace chosen at launch. After you enable writes or shell, ACP still asks the client to approve each non-read operation. The current server rejects forwarded MCP servers, extra workspace roots, client config overrides, and image prompts. A proposed JetBrains `acp.json` snippet is in [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md). That path has not been verified in Air or AI Assistant yet.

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
  Provider["Model adapter"] --> AI
```

Compile dependencies run `schema` → `ai` → `agent` → `coding-agent` → `host` → `cli`. `agent` also depends on `schema`. The host injects workspace, process, authorization, and receipt ports when a session is assembled. Shared core code does not own a working directory, network account, approval UI, tool-name allowlist, or platform task state.

For each run the host fixes the principal, session, execution target, and tool versions. The model cannot choose an identity, widen permissions, or switch machines. Write and process tools authorize the final arguments, then claim a receipt. If the outcome is unknown, the host looks the receipt up before any retry. Session journals live outside the workspace, and one session allows a single writer at a time. Restoring a branch replays history from parent nodes and does not re-execute writes.

Plugins load in `host` from a dependency graph. Grants are fixed when the host is created, so a plugin cannot add read, write, or process rights the host did not enable. An in-flight attempt keeps the tool versions it started with. A failed reload leaves the previous plugin set in place. The CLI and ACP entry points do not load plugins yet; that API is available to library callers and tests.

IDEA MCP, PSI, Jewel, and the IntelliJ SDK stay off this classpath. Dependency resolution fails if those packages appear.

## What you can use today

| Surface | Status |
|---|---|
| JVM CLI and ACP stdio | Available. File tools stay inside the `--workspace` directory. `--allow-shell` runs Bash as the current user and is not sandboxed to that directory |
| Node SDK | `coding-agent/js` can create a session, call local tools, and persist a journal without Pi installed. This path uses the JS exports, not the JVM `LocalCodingAgent` |
| Android / iOS / Wasm | Declared as KMP targets. `ai` already has Android and iOS HTTP transports. These platforms do not yet have a local workspace host or a standalone CLI |
| Plugins | `HostPlugin` library API and tests exist. CLI and ACP do not load plugins |
| JetBrains ACP clients | A standard ACP test client covers the subprocess protocol. Air / AI Assistant verification is still open |
| Compose / Web apps | The architecture allows these clients to share the host. This directory does not ship those apps yet |

Older `mpp-*` entry points remain in the repository so existing products keep working. They will move onto this runtime after behavior acceptance, one surface at a time.

| Module | Role |
|---|---|
| `schema` | JSON Schema subset for tool arguments, validation, coercion, and error paths |
| `ai` | Model descriptors, content blocks, tool declarations, transcripts, streaming, stop reasons |
| `agent` | Stateless loop, tool batches, hooks, and the stateful Agent |
| `coding-agent` | AgentSession, session tree, compaction, project resources, built-in tools |
| `durable` | Single-writer leases, fencing tokens, and atomic DurableStore commits |
| `storage-sqlite` | JVM SQLite backend for DurableStore, receipts, and leases |
| `storage-postgres` | JVM PostgreSQL backend for DurableStore, leases, memos, and documents |
| `host` | Session ownership, execution location, authorization, receipts, plugin lifecycle |
| `gateway` | Ktor session API, snapshot/delta watch, submit, steer, and follow-up |
| `worker` | Remote execution plane. Authorization and receipts stay on the host |
| `cli` | JVM executable `autodev3`, including prompt mode and `acp` |

Local workspace, Bash, search, and session directories currently live in `host` JVM sources. Node file and process tools live in `coding-agent` JS sources.

## Build and test

Run these commands from `autodev4/`, using this directory's Wrapper. The repository-root Gradle project is the older Xiuper build.

| Component | Version or requirement |
|---|---|
| Gradle Wrapper | 9.8.1 |
| Kotlin | 2.5.0 |
| Android Gradle Plugin | 9.4.1, `compileSdk = 37`, `minSdk = 24` |
| JVM target | 17 |
| Node | [`.node-version`](.node-version) pins 26.15.1. The Kotlin/JS and Wasm builds download that release |
| Android SDK | Required at configuration time |

JVM tests and CLI install:

```sh
./gradlew :schema:jvmTest :ai:jvmTest :agent:jvmTest :coding-agent:jvmTest :durable:jvmTest \
  :storage-sqlite:test :storage-postgres:test :host:jvmTest :gateway:test :worker:test \
  :cli:test :cli:installDist
```

`:cli:test` currently has no test sources (`NO-SOURCE`). `:host:installCli` copies the same distribution to `host/build/install/autodev3`.

JS development libraries:

```sh
./gradlew jsNodeDevelopmentLibraryDistribution
```

Android host tests:

```sh
./gradlew :host:compileAndroidMain :host:testAndroidHostTest
```

Node client tests, still from `autodev4/` after the JS libraries and CLI distribution exist:

```sh
./gradlew jsNodeDevelopmentLibraryDistribution :cli:installDist
cd conformance
npm ci --ignore-scripts --no-fund --no-audit
node --test cli.test.mjs acp.test.mjs node.test.mjs runtime.test.mjs bash.test.mjs process.test.mjs
```

Pi conformance runs from the **repository root**. The script checks out the pinned Pi revision, builds or reuses the JS libraries, and runs the same unmodified upstream tests against Pi and the Kotlin/JS exports. `find` cases need `fd` on `PATH`.

```sh
# repository root
node autodev4/conformance/run.mjs
# after the reference tree and JS libraries are already prepared:
node autodev4/conformance/run.mjs --no-build
```

These suites use fixtures or local fakes. Passing them does not mean a live model, a physical device, or a JetBrains client has been accepted.

The AutoDev 4 GitHub workflow runs this directory's Gradle tests, including the durable, gateway, and worker modules. Older `mpp-*` workflows remain separate.

## Acceptance

The table below records a Linux x86_64 run on 2026-12-27 with OpenJDK 21, Android SDK Platform 37.0, and Node 26.15.1 for the conformance script. Items that were not run stay unverified.

| Check | Result |
|---|---|
| `:schema:jvmTest` `:ai:jvmTest` `:agent:jvmTest` `:coding-agent:jvmTest` `:host:jvmTest` | Passed. 222 tests in the XML reports, with 0 failures, errors, or skips |
| `:cli:test` | `NO-SOURCE` |
| `:cli:installDist` and `:host:installCli` | Succeeded. `autodev3 --help` printed usage. Missing model environment variables exited with code 2 |
| `jsNodeDevelopmentLibraryDistribution` | Succeeded |
| Six `node --test` files under `conformance/` | 32 passed, 0 failed. Covers the packaged CLI, a standard ACP client, the Node SDK, runtime, Bash, and process tools |
| `:host:compileAndroidMain` `:host:testAndroidHostTest` | Passed. 14 host common tests on Android, 0 failures |
| Pi conformance `run.mjs --no-build` | `agent` 96 passed, `ai` 472 passed. The Kotlin `sdk` suite then passed 419 / 421. The two failures are in `coding-agent/test/suite/regressions/request-size-overflow.test.ts` (`github-copilot` and `opencode-go` image-heavy recovery). The Pi reference run of the same suite passed 421 / 421. The runner stopped at that failure, so `sessions` and `tools` did not finish in this run |
| iOS simulator / device compile, Wasm, browser tests | Not run in this pass |
| JetBrains Air / AI Assistant ACP | Not verified |
| Live model providers | Not verified. The CLI, ACP, and Node tests above used a local HTTP fixture |

[GRADLE-PARALLEL.md](GRADLE-PARALLEL.md) records parallel-build and cache measurements from an earlier commit. Those timings apply to that report's machine and revision.

## Further reading

- [ARCHITECTURE.md](ARCHITECTURE.md) — runtime decisions, module invariants, and turn execution order
- [IDE-INDEPENDENCE.md](IDE-INDEPENDENCE.md) — editor-as-ACP-client boundary and acceptance checklist
- [GRADLE-PARALLEL.md](GRADLE-PARALLEL.md) — parallel builds, caches, and CI sharding notes
- [NOTICE.md](NOTICE.md) — third-party notices for Pi

The repository root [README.md](../README.md) introduces AutoDev 4.0. Earlier products are linked there. AutoDev 2.0 remains on the [`autodev2` branch](https://github.com/phodal/auto-dev/tree/autodev2).

## License

Repository code is released under MPL 2.0. See [`LICENSE`](../LICENSE) in the repository root. Pi adaptations and compatibility work are also covered by [NOTICE.md](NOTICE.md).
