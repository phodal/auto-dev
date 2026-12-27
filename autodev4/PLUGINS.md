# 插件

KMP `ExecutionHost` 加载进程内可信插件。`PluginGrant` 在创建时固定，分别授权工具、观察、拦截和命令。共享内核用 `HostPlugin` 声明贡献。JVM 另开 Java `ServiceLoader` JAR。JS 另开 ESM 工厂。模型、工作区和仓库文件都不能自行注册。对照版本为 Pi 1.12.0（295ba95）。

另一条入口是 JS 会话的 `resourceLoader`。它接入 Pi 风格扩展，提示词 `/命令` 会立刻调度，并暴露会话上下文。宿主只打开显式工厂、路径或 JAR。SDK 只打开显式工厂或路径。两条入口都不扫描工作区。

以下命令均在 `cd autodev4` 之后执行。CLI 发行物在 `cli/build/install/autodev3`。JS 宿主入口在 [`host/js/index.mjs`](host/js/index.mjs)。SDK 加载器在 [`coding-agent/js/extensions.mjs`](coding-agent/js/extensions.mjs)。

## 两套入口

| 入口 | 调度 | 能力 |
|---|---|---|
| `ExecutionHost` 与 CLI | 只接受宿主 `invokeCommand` 或 `--command` | 授权后的工具、命令、观察和拦截 |
| SDK `resourceLoader` | 提示词 `/name args` 立即执行 | Pi 风格工具、命令、flag、provider 和会话事件 |

宿主命令只作为宿主能力存在。把 `/echo ping` 交给 `prompt` 会进入模型回合。SDK 会话把同一文本当作扩展命令，返回 `handled`。

## 授权、生效与可信边界

`PluginGrant` 的四项权限各自独立。

| 字段 | 作用 |
|---|---|
| `tools` | 允许注册的工具名及其 `read` `write` `process`，须与注册声明完全一致 |
| `observeEvents` | 允许订阅 Agent 事件。观察者拿到独立 JSON 投影 |
| `interceptTools` | 允许拦截列出的工具名。观察授权不能代替拦截授权 |
| `commands` | 允许注册的命令名。工具授权不能代替命令授权 |

命令名只接受字母数字，中间可夹 `.` `_` `-`。空白、斜杠和其它标点会被拒绝。同名命令直接失败。Pi 会把重名改写成带序号的调用名。

未授权计划在导入外部代码之前被拒绝。工具效果不能超出宿主本次启用的效果。钩子改写参数后，宿主重新做 schema 校验，再按最终参数授权。写入仍走回执。结果钩子只改展示，执行回执保持原样。类加载隔离和模块边界只限制发现范围。插件仍拥有当前进程权限。JS 模块在 Node 中以当前用户权限运行。

| 平台 | 可打开的格式 |
|---|---|
| JVM | `BUNDLED` `JVM_SERVICE` |
| JS | `BUNDLED` `JS_MODULE` |
| Wasm、iOS、Android | 仅 `BUNDLED` |

移动端和 Wasm 用 [`BundledPluginCatalog`](host/src/commonMain/kotlin/cc/unitmesh/autodev/host/plugins/BundledPluginCatalog.kt) 按精确 `id@version` 选择编译进应用的插件。路径、版本范围和策略对象都会被拒绝。`[]` 卸载全部插件。每次激活得到新状态，用 `onDispose` 释放。

会话内切换替换整张插件图。Kotlin 用 `reloadPlugins` `reloadSources`。JS 用 `reload`。`BundledPluginCatalog.reload` 同样替换整图。进行中的 prompt 或命令继续使用旧工具、旧命令、旧订阅和旧版本号，结束后才发布候选。失败或取消时回滚候选并保留上一版。过期句柄的 `dispose()` 返回 false。授权集合不能在会话中途放宽。激活结束后再注册会失败。

`stop(attempt)` 只中止编号匹配的当前尝试。过期编号返回 false。命令与 prompt 互斥。命令运行期间不能插话或追问。停止会置位该次 `AbortSignal`。Java 命令应检查 `isAborted()`。JS 命令读取冻结上下文里的 `ctx.signal`。

## 监听与拦截

观察事件需要 `observeEvents`。Java 用 `api.on("tool_execution_end", ...)`。JS 用 `api.on("agent_end", ...)`。观察失败记入 `lastPluginError`，不中断回合。

拦截需要 `interceptTools`。Java 用 `onToolCall` `onToolResult`，不能用 `on("tool_call")`。JS 的 `on("tool_call")` 可原地改 `event.input`，与 Pi 相同。Kotlin 的 `beforeToolCall` 返回改写后的参数。前置钩子失败或阻止则工具不执行。结果钩子失败会继续后续处理器。

## CLI 离线命令

CLI 与 ACP 只加载操作者给出的清单，不扫描工作区。清单须为普通文件，不超过 64 KiB，顶层只能有 `plugins`。每项字段限于 `id` `jar` `tools` `observeEvents` `interceptTools` `commands`。`jar` 相对清单所在目录解析。工具效果必须落在本次 `--allow-write` `--allow-shell` 之内。清单无效时退出码为 2，且不会发起模型请求。

`--list-commands` 与 `--command` 必须带 `--plugins`，二者互斥，也不能与 ACP、`--env-file`、`--session`、`--state-dir` 同用。`--command` 的参数写在 `--` 之后。该入口不读模型配置，不写会话文件，也不需要密钥。普通提示词即使以斜杠开头也不会执行插件命令。

先编译仓库中的 Java 命令示例并打成自包含 JAR。

```sh
LIB="$PWD/cli/build/install/autodev3/lib"
mkdir -p build/plugin-demo/classes
javac --release 17 -cp "$LIB/*" -d build/plugin-demo/classes \
  examples/plugins/java-command/CommandExtension.java
jar --create --file build/plugin-demo/java-command.jar \
  -C build/plugin-demo/classes . -C examples/plugins/java-command META-INF
cp examples/plugins/java-command/plugins.json build/plugin-demo/plugins.json
CLI="$PWD/cli/build/install/autodev3/bin/autodev3"
"$CLI" --plugins build/plugin-demo/plugins.json --workspace "$PWD" --list-commands
"$CLI" --plugins build/plugin-demo/plugins.json --workspace "$PWD" --command echo -- ping
```

[`CommandExtension.java`](examples/plugins/java-command/CommandExtension.java) 实现 `JavaExtension`，在 `activate` 中 `registerCommand`。处理器返回 `CompletionStage`。空参数时回显工作区路径。[`plugins.json`](examples/plugins/java-command/plugins.json) 只授予 `echo`。`META-INF/services/cc.unitmesh.autodev.host.jvm.plugins.JavaExtension` 必须恰好列出一个由该 JAR 提供的实现。JAR 不得声明 `Class-Path` 或 `META-INF/INDEX.LIST`。打开时宿主复制快照，因此可以原子替换原文件。

工具 JAR 仍按同样步骤编译 [`WorkspaceExtension.java`](examples/plugins/java/WorkspaceExtension.java)，清单改用 `examples/plugins/plugins.json`。观察事件时把 `observeEvents` 设为 true。拦截工具时把 `interceptTools` 写成含 `workspace_name` 的数组。Java 工具与钩子都返回 `CompletionStage`。`JavaToolCall.update` 可从任意线程发送进度 JSON。

ACP 同样接受 `--plugins`。写入工具还须同时满足启动时的 `--allow-write` 与客户端逐次批准。关闭 ACP 会话时释放该会话的插件。ACP 不提供离线命令入口。

## Kotlin 与 BundledPluginCatalog

编译进应用的插件使用 `HostPlugin`。`install` 只在激活期间注册。`ServiceKey` 声明依赖。缺失、循环或伪造同名键会在工厂运行前失败。`reloadPlugins` 也可直接安装 `HostPlugin` 列表。JVM 还可用 `jarPluginSource(id, path)` 打开与 CLI 相同的 JAR。

```kotlin
val plugin = HostPlugin("commands", "1.0") {
    command("echo", "Return the command arguments") { call ->
        call.args.ifEmpty { binding.workspace }
    }
}
val grant = PluginGrant("commands", commands = setOf("echo"))
val catalog = BundledPluginCatalog(listOf(plugin))
catalog.sources("""["commands@1.0"]""")
```

选择串必须是 JSON 数组，元素为已登记的精确 `id@version`。`catalog.reload(host, """["commands@1.0"]""")` 才会激活。Wasm、iOS 和 Android 只能走这条内置目录。

## Node 宿主命令与工具

`ExtensionHost` 默认只注册已授权贡献。来源可以是内联工厂，或显式本地 `.mjs` `.js` ESM 路径，二者择一。默认导出必须是工厂函数。Node 导入器只接受本地文件，拒绝远程 URL、目录、CommonJS，以及指向不支持格式的符号链接。同一路径每次重新导入新入口。工厂可以异步，返回的清理函数必须同步。`api.binding` 被冻结。`host.commands` 及其条目也被冻结。

下面用内存工厂列出并执行命令，无需模型服务。

```sh
node --input-type=module <<'JS'
import { ExtensionHost } from "./host/js/index.mjs";
const host = new ExtensionHost({
  principal: "operator", target: "local", cwd: process.cwd(),
  model: { id: "fixture", provider: "local", api: "in-memory" },
  streamFn() { throw new Error("no model"); },
  pluginGrants: [{ id: "commands", commands: ["echo"] }],
});
await host.reload([{ id: "commands", version: "1.0", factory(api) {
  api.registerCommand("echo", { description: "Echo", handler: (args, ctx) => args || ctx.cwd });
}}]);
console.log(host.commands);
console.log(await host.invokeCommand("echo", "ping"));
await host.reload([]);
host.close();
JS
```

[`workspace.mjs`](examples/plugins/workspace.mjs) 注册只读工具。下面用内存 `streamFn` 跑通一轮。

```sh
node --input-type=module <<'JS'
import { pathToFileURL } from "node:url";
import { ExtensionHost } from "./host/js/index.mjs";
const text = value => ({ type: "text", text: value });
const streamFn = (model, context) => {
  const done = context.messages.at(-1).role === "toolResult";
  const message = {
    role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
    stopReason: done ? "stop" : "toolUse",
    content: done ? [text("finished")] : [{ type: "toolCall", id: "c1", name: "workspace_name", arguments: {} }],
  };
  return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; }, result: async () => message };
};
const host = new ExtensionHost({
  principal: "operator", target: "local", cwd: process.cwd(),
  model: { id: "fixture", provider: "local", api: "in-memory" }, streamFn,
  pluginGrants: [{ id: "workspace", tools: { workspace_name: "read" } }],
});
await host.reload([{ id: "workspace", version: "1.0", path: pathToFileURL("examples/plugins/workspace.mjs") }]);
console.log((await host.prompt("name")).messages.find(m => m.role === "toolResult").content[0].text);
await host.reload([]);
host.close();
JS
```

浏览器由构造参数 `importer` 提供打包映射，返回带 `default` 工厂的模块。未授权 id 会在调用 importer 之前被拒绝。`createExtensionImporter` 可单独包装同一函数。

## SDK resourceLoader

`createExtensionResourceLoader` 只加载显式 `factories` 或 `paths`。空选项不会发现工作区里的扩展文件。工厂形状与 Pi 相同，可注册工具、命令、flag、provider 和会话事件。把它交给 [`createAgentSession`](coding-agent/js/index.mjs) 的 `resourceLoader`。`bindExtensions` 之后才发出 `session_start`。`session.reload()` 要求空闲且独占，进行中的回答或另一次 reload 会失败。reload 或替换会话后，旧 `pi` 与 `ctx` 立即失效。加载失败记入 `getExtensions().errors`，同批后续工厂仍可继续。动作方法在加载期间不可用。

```sh
node --input-type=module <<'JS'
import { createAgentSession } from "./coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "./coding-agent/js/extensions.mjs";
const cwd = process.cwd();
const loader = await createExtensionResourceLoader({
  cwd,
  factories: [pi => pi.registerCommand("note", { handler: (args, ctx) => console.log(args, ctx.cwd) })],
});
const { session } = await createAgentSession({
  cwd, model: { id: "fixture", provider: "local", api: "in-memory" }, resourceLoader: loader,
  streamFn() { throw new Error("no model"); },
});
await session.bindExtensions({});
console.log(await session.promptWithResult("/note hello"));
session.dispose();
JS
```

## 与 Pi 的能力和差异

| 主题 | Pi | AutoDev 4 宿主插件 | SDK resourceLoader |
|---|---|---|---|
| 发现 | 扫描项目与全局 `extensions/`，并用 jiti 加载 `.ts` | 只打开宿主给出的工厂、ESM 路径或 JAR | 只打开显式 factories 或 paths |
| 命令 | `registerCommand` 后由 `/name` 调度，重名加序号 | 独立 `commands` 授权，只由宿主调用，重名失败 | 与 Pi 相同，由 `/name` 调度 |
| 事件 | 会话、压缩、输入、provider 等大量事件 | 观察需要 `observeEvents`，拦截需要 `interceptTools` | 保留 Pi 会话事件面 |
| `tool_call` 改参 | 后续处理器看到改写 | 链式改写后重新校验 schema，再授权 | 走会话扩展 runner |
| 失败 | 普通处理器记错并继续，`tool_call` 失败则阻止执行 | 观察失败记入 `lastPluginError`，前置钩子失败则工具不执行 | 与 Pi 相同，`tool_call` 失败阻止执行 |
| 生命周期 | 会话 reload 使旧 ctx 失效 | 整图暂存，失败回滚，进行中的回合钉住旧版本 | reload 须空闲，旧 ctx 立即失效 |
| 权限 | 已加载扩展默认可注册并调用工具 | 工具、观察、拦截、命令分别授权，每次调用仍经宿主 `authorize` | 受信工厂默认可注册，不走 `PluginGrant` |

Pi 的 `extensions-discovery`、`extensions-runner` 与工厂加载测试描述会话扩展面。宿主插件对照工具钩子顺序、阻止、结果补丁和取消，见 [`conformance/contracts/extension-hooks.spec.mjs`](conformance/contracts/extension-hooks.spec.mjs)。命令授权与离线 CLI 见 [`conformance/extension-commands.test.mjs`](conformance/extension-commands.test.mjs) 和 [`conformance/cli-commands.test.mjs`](conformance/cli-commands.test.mjs)。SDK 显式加载见 [`conformance/sdk-extension-loader.test.mjs`](conformance/sdk-extension-loader.test.mjs)。
