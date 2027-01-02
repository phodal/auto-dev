# 使用说明

[首页](../README.md) · [English guide](usage.en.md) · [文档目录](README.md)

这是在 AutoDev 仓库中独立构建的 Kotlin Multiplatform 编码智能体。运行循环、会话树、工具和模型协议按 [Pi 1.12.0](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008) 的行为重新实现。JVM CLI 可以直接对本地项目工作，也可以作为 [ACP](https://agentclientprotocol.com/protocol/v1/prompt-turn) 进程运行。旧版客户端与内核已移除，用户机器上的配置与会话保持原样。工程位于仓库根目录，可执行文件保留 `autodev3`，环境变量保留 `AUTODEV3_` 前缀。

- [在手机、桌面和终端之间接续会话](REMOTE-SESSIONS.md)说明 `autodev3 server`、设备配对和 `attach` 的使用方法。
- [运行时架构](ARCHITECTURE.md)解释模块边界、执行顺序和 AiWorkforce 的授权与回执设计。
- [动态插件](PLUGINS.md)包含 Java JAR、Node ESM、浏览器模块表和各端内置插件的示例。Java 命令示例可完全离线运行。
- [编辑器接入](IDE-INDEPENDENCE.md)给出 ACP 配置、能力和限制。
- [并行构建实测](GRADLE-PARALLEL.md)记录对照条件、缓存命中、耗时和 CI 分片建议。
- [Pi 兼容性](CONFORMANCE.md)列出对照版本、验证范围和未覆盖项。[第三方声明](../NOTICE.md)随 CLI 一同分发。

## 从本地项目开始

在仓库根目录使用 JDK 21 和 Gradle Wrapper，JVM 入口无需 Android SDK、Node、Xcode 或任何 IDE。

```sh
./gradlew --configuration-cache --max-workers=2 :cli:installDist
export AUTODEV3_BIN="$PWD/cli/build/install/autodev3/bin/autodev3"
"$AUTODEV3_BIN" --help
```

选择支持 SSE 和工具调用的服务。将下面的模型名、API 根地址和项目目录换成实际值。示例假设本机已有模型服务。服务需要认证时，通过进程环境提供 `AUTODEV3_API_KEY`。

```sh
export AUTODEV3_MODEL='your-model-id'
export AUTODEV3_BASE_URL='http://127.0.0.1:8000/v1'
export AUTODEV3_API='openai-completions'
repo='/absolute/path/to/repo'
"$AUTODEV3_BIN" --workspace "$repo" --session review -- '读取 README 并说明项目的测试入口'
"$AUTODEV3_BIN" --workspace "$repo" --session review -- '结合刚才的结果，找出最小验证步骤'
```

| `AUTODEV3_API` | 请求路径，假设根地址以 `/v1` 结尾 | 凭据传递 |
|---|---|---|
| `openai-completions`，默认 | `/v1/chat/completions` | Bearer |
| `openai-responses` | `/v1/responses` | Bearer |
| `anthropic-messages` | `/v1/messages` | `x-api-key` |
| `mistral-conversations` | `/v1/chat/completions` | Bearer |
| `pi-messages` | `/v1/messages` | Bearer |
| `openai-codex-responses` | `/v1/codex/responses` | Bearer，可用 `AUTODEV3_ACCOUNT_ID` 指定账户 |

CLI 和 ACP 要求服务使用 HTTPS，本机回环地址也允许 HTTP。API 根地址不能包含凭据、查询参数或片段。请使用受信的模型服务，工具返回的代码、对话和项目提示都可能进入模型请求。

后三种协议需要 `AUTODEV3_API_KEY`。Codex 地址可以直接指向 `/codex` 或 `/codex/responses`。JVM CLI 使用 SSE。嵌入式 JVM 宿主可显式注入 WebSocket 连接池。

### 使用 DeepSeek

仓库根目录的 [配置模板](../.env.example)使用 [DeepSeek 的 OpenAI 兼容接口](https://api-docs.deepseek.com/)。首次使用时在本机复制到同目录的 `.env`，填写 `DEEPSEEK_API_KEY`，按账户可用模型调整 `AUTODEV3_MODEL`。以下命令从仓库根目录运行，会向配置的服务发送请求。

```sh
"$AUTODEV3_BIN" --env-file .env --workspace "$repo" -- '读取 README 并列出验证命令'
```

CLI 和 ACP 只会读取显式指定的配置文件。传入 `--env-file` 时，模型配置全部取自该文件，不合并进程里的 API 密钥。`DEEPSEEK_API_KEY` 仅匹配 `https://api.deepseek.com` 的根路径和 `/v1`。文件工具拒绝直接读取 `.env`，拥有本机权限的 Shell 和插件仍可访问，因此只向可信代码开放。

### 授权、存储和取消

- 默认只向模型开放 `read`、`ls`、`find`、`grep`。普通 CLI 加 `--allow-write` 会在此次进程中开放 `edit` 和 `write`。重开同一会话时重新计算授权。
- `--allow-shell` 允许 Bash 以本机当前用户身份运行。命令可访问工作区外的文件和网络，也能直接写入。只对受信任务启用。本地文件工具的路径校验无法限制外部进程。
- ACP 由 `"$AUTODEV3_BIN" acp --workspace "$repo"` 启动。写入和进程须同时满足启动开关与客户端逐次批准。工作区在启动时绑定，不接受客户端转交的 MCP 服务。标准输出只发送协议帧。
- `--session` 省略时新建会话，编号写入标准错误。会话目录默认在 `~/.autodev3/sessions`，用 `--state-dir` 可指定工作区外的目录。`--store files` 为默认文件后端，`--store sqlite` 使用原子 SQLite 存储。日志、工具结果和回执可能包含源码，需保护这些文件。互斥锁或租约阻止同一会话被多个进程同时改写。执行中断留下未知结果时，先核对外部变更。
- `:durable`、`:storage-sqlite`、`:storage-postgres`、`:gateway` 和 `:worker` 提供可恢复会话、Postgres 后端、多端 snapshot/delta 订阅和远端执行面。本地 CLI 默认行为保持不变。
- 项目可放置 `.autodev3/skills/<name>/SKILL.md` 和 `.autodev3/prompts/*.md`。用 `/skill:<name>` 或 `/<模板名>` 显式调用。对陌生项目可加 `--no-resources`。
- `--json` 输出完整 JSONL 事件，可能包含文件内容。单个 `-` 从标准输入读取提示。ACP 支持取消和关闭会话，取消后迟到的审批对下一次运行无效。
- `--project-context` 允许把根目录的 AGENTS / CLAUDE 指令与项目系统提示交给模型，不能与 `--no-resources` 同用。默认不发送这些文件。
- `--context-window` 声明真实窗口后才启用自动压缩。小窗口需一并调低 `--reserve-tokens` 和 `--keep-recent-tokens`。也可用 `AUTODEV3_CONTEXT_WINDOW`、`AUTODEV3_RESERVE_TOKENS` 和 `AUTODEV3_KEEP_RECENT_TOKENS`。
- `--plugins` 仅加载清单里明确授权的受信插件。JAR 与本机进程权限相同。

本地任务上下文不调用模型。`task-context` 按预算返回代码、测试、历史和已批准记忆，用法见[上下文引擎](CONTEXT-ENGINE.md)。

## 本地离线示例

下列命令不访问模型服务。先完成 `:cli:installDist`。Node 示例还需要 `./gradlew jsNodeDevelopmentLibraryDistribution`，以及 [`.node-version`](../.node-version) 指定的 Node。

### Java 命令插件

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

成功时分别看到 `echo` 与 `ping`。离线命令入口与 ACP、`--env-file`、`--session`、`--state-dir` 互斥，也不读取模型配置或会话文件。

### Node ESM

```sh
node examples/plugins/sdk/run.mjs
node examples/plugins/route-demo.mjs
node examples/plugins/standalone/run.mjs
```

成功时分别打印 `low auto -> quick quick` / `high auto -> deep deep`，`one -> offline/small` / `two -> offline/large`，以及 `standalone local.mjs hello` 和绑定目录。Java 路由器与清单字段见 [PLUGINS.md](PLUGINS.md)。

## 嵌入 Node 宿主

使用 [固定的 Node 版本](../.node-version)。下面的命令仍从仓库根目录执行，沿用前面的环境。基础 SDK 默认只注册调用方提供的工具。示例使用内存会话，由宿主明确选择读取能力。

```sh
./gradlew --max-workers=2 jsNodeDevelopmentLibraryDistribution
node --input-type=module <<'JS'
import { createAgentSession, createReadTool } from "./coding-agent/js/index.mjs";
const cwd = process.cwd();
const model = {
  id: process.env.AUTODEV3_MODEL,
  provider: "local",
  api: process.env.AUTODEV3_API ?? "openai-completions",
  baseUrl: process.env.AUTODEV3_BASE_URL,
};
const { session } = await createAgentSession({
  cwd, model, tools: [createReadTool(cwd)],
  getApiKey: () => process.env.AUTODEV3_API_KEY,
});
try {
  await session.prompt("读取 README.md 并概括架构");
  console.log(session.messages.at(-1));
} finally {
  session.dispose();
}
JS
```

[基础 SDK](../coding-agent/js/index.mjs) 可注入 `streamFn`、工具及存储。[会话运行时](../coding-agent/js/runtime.mjs) 支持新建、切换、导入、分叉和释放。Node 的工具工厂面向受信的宿主，根目录参数决定相对路径基准。若要访问不可信仓库，需要注入受限文件端口或使用 JVM Host。单独导入 [trusted-local](../coding-agent/js/trusted-local.mjs) 会启用 Pi 风格的本机工具与 Bash。请检查宿主的可用工具、会话目录与项目资源策略。

Kotlin 宿主可参考 [本地会话入口](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/LocalCodingAgent.kt) 和[只读审查插件](../host/src/jvmTest/kotlin/cc/unitmesh/autodev/host/jvm/LocalPluginTest.kt)。`PluginGrant` 限定工具、作用范围和订阅权限，重载失败时保留现有版本。进程内插件本身必须可信。

## 构建与验证

```sh
./gradlew --max-workers=2 --configuration-cache jvmTest :cli:test :cli:installDist
./gradlew --max-workers=4 build jsNodeDevelopmentLibraryDistribution :host:installCli
npm ci --prefix conformance --ignore-scripts --no-audit --no-fund
node conformance/run.mjs --no-build
node --test --test-timeout=60000 conformance/*.test.mjs
```

第一个命令适合日常 JVM 开发。第二个命令在 Apple Silicon 上验证全部目标，需要 Android SDK 37、Xcode 与 iOS Simulator、Chrome 和 Node 工具链。`:host:installCli` 保留早期安装路径，发行物来自 `:cli`。使用模块级任务清理，例如 `./gradlew :ai:clean`。多个 Agent 同时构建要分开工作目录，避免争写 JS 和 Wasm 输出。

上游对照命令会先准备独立的 Pi 参考树。运行独立客户端测试前也需要这份参考树，可单独用 `node conformance/run.mjs --prepare` 准备。首次对照需要 Git、npm、`fd`、`rg` 和可访问依赖源的网络。详情见[复现方法](CONFORMANCE.md)。

## 对照范围

[兼容性记录](CONFORMANCE.md)区分上游原测、混合夹具和直接差分。固定版本的 `agent` 5 个测试文件和 `schema` 8 个测试文件均已纳入。当前覆盖 `ai` 的 71/211 个文件与 `coding-agent` 的 176/389 个文件，包含补充组。付费模型、IDE 客户端和移动真机另行验收。

## 版本选择

版本由[版本目录](../gradle/libs.versions.toml)、[Wrapper](../gradle/wrapper/gradle-wrapper.properties)和[Node 版本](../.node-version)固定。升级时同时核对 [KMP 兼容表](https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html) 和 [Android KMP 插件说明](https://developer.android.com/kotlin/multiplatform/plugin)。

| 层 | 选型 | 原因 |
|---|---|---|
| 构建 | Kotlin 2.5.0、Gradle 9.8.1、AGP 9.4.1 | 采用当前 Kotlin 行列明的兼容上限，统一 Runtime 工具链 |
| 共享运行时 | coroutines 1.11.0、serialization JSON 1.13.0 | 统一取消、状态、工具参数和消息序列化 |
| 目标 | JVM 17 字节码、Android minSdk 24、iOS arm64 与模拟器 arm64、JS、Wasm JS | 通用行为由 commonMain 定义，各宿主提供 I/O |
| JVM 进程 | [ACP Kotlin SDK](https://github.com/agentclientprotocol/kotlin-sdk) 0.37.0、SLF4J NOP 2.0.20 | ACP 和日志依赖限定在 CLI，不进入 KMP 核心 |
| Node 与测试 | Node 26.15.1、ACP TypeScript SDK 2.16.1 | 固定 JS 运行环境，以另一个协议实现驱动真实 JVM 子进程 |

生产接入需由各端提供目标、存储、凭据及工具权限。旧版 Compose、移动端应用、VS Code 和 IDEA 插件已移除。KMP 平台目标保留，当前可用入口为 CLI、ACP、Node SDK、Gateway 和 Worker。
