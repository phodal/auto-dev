# 插件

KMP `ExecutionHost` 在进程内加载受信插件。`PluginGrant` 在创建时固定，分别授权工具、观察、拦截、命令和虚拟模型。JVM 另开 Java `ServiceLoader` JAR。JS 另开 ESM 工厂。模型、工作区和仓库文件都不能自行注册。对照版本为 Pi 1.12.0（295ba95）。

只加载你信任的插件。类加载隔离和模块边界只限制发现范围。JS 模块在 Node 中以当前用户权限运行，Java 扩展拥有当前进程权限。CLI 帮助也会提醒这一点。

以下命令均从仓库根目录执行。CLI 发行物在 `cli/build/install/autodev3`，命令名仍是 `autodev3`。模型配置仍用 `AUTODEV3_MODEL`、`AUTODEV3_BASE_URL`、`AUTODEV3_API`、`AUTODEV3_API_KEY`。浏览器通过 [JS SDK](JS-SDK.md) 的 `browser` 条件使用宿主提供的导入器。Node 宿主入口是 [`host/js/index.mjs`](../host/js/index.mjs)。SDK 显式加载器是 [`coding-agent/js/extensions.mjs`](../coding-agent/js/extensions.mjs)。Pi 风格发现入口是 [`coding-agent/js/trusted-extensions.mjs`](../coding-agent/js/trusted-extensions.mjs)。

## 入口

| 入口 | 调度 | 能力 |
|---|---|---|
| `ExecutionHost`、CLI、ACP | 宿主 `invokeCommand` 或 `--command` | 授权后的工具、命令、观察、拦截和虚拟模型 |
| SDK `resourceLoader` | 提示词 `/name args` 立即执行 | Pi 风格工具、命令、flag、provider、虚拟模型和会话事件 |
| `trusted-extensions.mjs` | 由调用方交给 SDK 会话 | 显式路径，或扫描 `cwd/.pi/extensions` 与 `agentDir/extensions` |

宿主命令只作为宿主能力存在。把 `/echo ping` 交给 CLI `prompt` 会进入模型回合，未配置模型时退出码为 2。SDK 会话把同一文本当作扩展命令，返回 `handled`。

`createExtensionResourceLoader`、`loadExtensions` 和 `ExtensionHost` 只使用显式配置。`discoverAndLoadExtensions` 扫描项目与用户的扩展目录。[DefaultResourceLoader](../coding-agent/js/trusted-resources.mjs) 也会自动发现资源，默认扫描 `agentDir/extensions`，信任项目后还会扫描 `cwd/.pi/extensions`。

## 授权、生命周期与停止

`PluginGrant` 的五项权限各自独立。

| 字段 | 作用 |
|---|---|
| `tools` | 允许注册的工具名及其 `read` `write` `process`，须与注册声明完全一致 |
| `observeEvents` | 允许订阅 Agent 事件。观察者拿到独立 JSON 投影 |
| `interceptTools` | 允许拦截列出的工具名。观察授权不能代替拦截授权 |
| `commands` | 允许注册的命令名。工具授权不能代替命令授权 |
| `virtualModels` | 允许注册的 `{provider,id}`。未授权不能注册路由器 |

命令名只接受字母数字，中间可夹 `.` `_` `-`。空白、斜杠和其它标点会被拒绝。同名命令直接失败。Pi 会把重名改写成带序号的调用名。

未授权计划在导入外部代码之前被拒绝。工具效果不能超出宿主本次启用的效果。钩子改写参数后，宿主重新做 schema 校验，再按最终参数授权。写入仍走回执。结果钩子只改展示，执行回执保持原样。JS `ExtensionHost` 未提供 `authorize` 时只放行 `read`。CLI 普通提示词默认允许已启用效果。ACP 写入还须客户端逐次批准。

| 平台 | 可打开的格式 |
|---|---|
| JVM | `BUNDLED` `JVM_SERVICE` |
| JS | `BUNDLED` `JS_MODULE` |
| Wasm、iOS、Android | 仅 `BUNDLED` |

移动端和 Wasm 用 [`BundledPluginCatalog`](../host/src/commonMain/kotlin/cc/unitmesh/autodev/host/plugins/BundledPluginCatalog.kt) 按精确 `id@version` 选择编译进应用的插件。路径、版本范围和策略对象都会被拒绝。`[]` 卸载全部插件。每次激活得到新状态，用 `onDispose` 释放。

会话内切换替换整张插件图。Kotlin 用 `reloadPlugins` `reloadSources`。JS 用 `reload`。进行中的 prompt 或命令继续使用旧工具、旧命令、旧订阅、旧路由和旧版本号，结束后才发布候选。失败或取消时回滚候选并保留上一版。过期句柄的 `dispose()` 返回 false。授权集合不能在会话中途放宽。激活结束后再注册会失败。

`stop(attempt)` 只中止编号匹配的当前尝试。过期编号返回 false。命令与 prompt 互斥。停止会置位该次中止信号。Java 命令和工具检查 `isAborted()`。JS 命令读取冻结上下文里的 `ctx.signal`。JS 宿主和 SDK 会话不安装 SIGINT 处理，由调用方调用 `stop` 或会话取消。

离线 CLI 的 `--list-commands` 与 `--command` 会安装关闭钩子。Unix SIGINT 先启动 JVM 关闭，钩子再停止当前尝试，最多等待 2 秒让 Java 看到 `isAborted()`，然后释放 JAR。普通提示词和 ACP 不走这条离线命令钩子。ACP 用协议取消停止当前回合，关闭会话时释放该会话插件。

观察事件需要 `observeEvents`。Java 用 `api.on("tool_execution_end", ...)`。JS 用 `api.on("agent_end", ...)`。观察失败记入 `lastPluginError`，不中断回合。拦截需要 `interceptTools`。Java 用 `onToolCall` `onToolResult`，不能用 `on("tool_call")`。JS 的 `on("tool_call")` 可原地改 `event.input`。前置钩子失败或阻止则工具不执行。

Java 观察回调按顺序在 IO 线程执行。停止会尝试中断可协作的阻塞等待，忽略中断的第三方代码仍可能拖住进程。JS 的 `onDispose` 必须同步返回。返回 Promise 会记录契约错误，稍后拒绝时会补充错误原因。后续插件已有更新的错误时，旧 Promise 不会覆盖它。句柄的 `dispose()` 结果表明是否移除了对应版本，清理错误另见 `lastPluginError`。

## 动态模型路由

虚拟模型的 `api` 是 `pi-virtual`。请求必须先路由到宿主批准的物理 chat 模型，失败时不会回退到顶层流。会话选择保持虚拟模型，真正发出的请求使用物理模型。

宿主路由与 SDK 路由不是同一份请求。

| 项目 | 宿主 `ExecutionHost` | SDK 会话 |
|---|---|---|
| 注册 | `registerVirtualModel`，且 `virtualModels` 授权、主机已提供目标 | `pi.registerVirtualModel`，受信工厂默认可注册 |
| 批准目标 | Kotlin `modelTargets: List<HostModelTarget>`，JS 构造参数 `modelTargets` | 运行时目录中的物理模型 |
| 路由器看见的内容 | `model` `thinkingLevel` `previous` `targets`，JS 另附 `signal` | Pi 请求包含 `reason` `messages` `previous` `failed` `state` `signal`，并去掉 headers 与凭据 |
| 路由器拿不到的内容 | 消息、端点、headers、凭据、`HostModelTarget` 本身 | 目录里的 headers 与凭据 |
| 选择结果 | `{model:{provider,id}, thinkingLevel?}`，必须落在批准目标内 | 返回物理 `model`，可带 `thinkingLevel` 与 `state` |

`HostModelTarget` 由宿主创建，内含物理模型、流和选项。插件只返回 provider 与 id。每个 JS `modelTargets` 项自带 `model` 与 `streamFn`，可另给 `getApiKey` 和 `modelOptions`。虚拟模型缺少目标时，宿主拒绝创建。路由失败时助手消息为 `Virtual model routing failed`，`lastPluginError` 记为 `virtual model routing failed`，不回显路由器异常文本。

CLI 与 ACP 共用清单里的 `routing`。顶层允许 `plugins` 与 `routing`。`routing` 需要 `provider` `id` `targets`，可选 `thinkingLevel`，默认 `off`。`targets` 只写物理模型 id，必须非空且不重复。物理模型的 provider、协议、地址和已校验选项从调用方模型继承，只替换 id。会话模型换成 `routing` 指定的虚拟模型。`routing` 指向的键必须出现在某条 `virtualModels` 授权中，否则退出码为 2，提示授权与路由不匹配。只写 `virtualModels` 而不写 `routing` 时，CLI 仍使用调用方物理模型。离线 `--command` 不启用虚拟模型，只注册路由器的 JAR 会以 `Virtual models are not enabled` 失败。

## 可复制的离线命令

从仓库根目录执行以下命令。三个 Node 示例都先使用 [.node-version](../.node-version) 指定的版本，并构建 Kotlin/JS 库。Java 示例先安装 CLI 发行物。

```sh
./gradlew jsNodeDevelopmentLibraryDistribution
```

SDK 虚拟模型示例使用内存 faux provider，不访问外部服务。

```sh
node examples/plugins/sdk/run.mjs
```

[`choose-model.mjs`](../examples/plugins/sdk/choose-model.mjs) 注册 `workspace/auto`。`thinkingLevel` 为 `high` 时路由到 `offline/deep`，否则到 `offline/quick`。成功时打印 `low auto -> quick quick` 与 `high auto -> deep deep`。

宿主路由示例只使用内存流。

```sh
node examples/plugins/route-demo.mjs
```

构造参数给出 `pluginGrants[].virtualModels` 与 `modelTargets`。[`model-router.mjs`](../examples/plugins/model-router.mjs) 在批准目标里于 `offline/small` 与 `offline/large` 之间切换。成功时打印 `one -> offline/small` 与 `two -> offline/large`。

Pi 风格发现示例走 `trusted-extensions.mjs`。

```sh
node examples/plugins/standalone/run.mjs
```

它要求显式 `cwd` 与 `agentDir`，并设置 `sdkImport: true`。[`local.mjs`](../examples/plugins/standalone/extensions/local.mjs) 从 `@earendil-works/pi-coding-agent` 读取 `getAgentDir()`。成功时打印 `standalone local.mjs hello` 以及绑定目录。

Java 示例使用 `cli/build/install/autodev3` 中的发行物。编译 Java 命令示例并打成自包含 JAR 之前，先运行 `:cli:installDist` 生成该目录。完整构建说明见[使用说明](usage.md)。

```sh
./gradlew :cli:installDist
```

```sh
mkdir -p build/plugin-demo/classes
javac --release 17 -cp "cli/build/install/autodev3/lib/*" -d build/plugin-demo/classes \
  examples/plugins/java-command/CommandExtension.java
jar --create --file build/plugin-demo/java-command.jar \
  -C build/plugin-demo/classes . -C examples/plugins/java-command META-INF
cp examples/plugins/java-command/plugins.json build/plugin-demo/plugins.json
CLI="$PWD/cli/build/install/autodev3/bin/autodev3"
"$CLI" --plugins build/plugin-demo/plugins.json --workspace "$PWD" --list-commands
"$CLI" --plugins build/plugin-demo/plugins.json --workspace "$PWD" --command echo -- ping
```

[`CommandExtension.java`](../examples/plugins/java-command/CommandExtension.java) 实现 `JavaExtension`，在 `activate` 中 `registerCommand`。空参数时回显工作区路径。[`plugins.json`](../examples/plugins/java-command/plugins.json) 只授予 `echo`。`META-INF/services/cc.unitmesh.autodev.host.jvm.plugins.JavaExtension` 必须恰好列出一个由该 JAR 提供的实现。JAR 不得声明 `Class-Path` 或 `META-INF/INDEX.LIST`。打开时宿主复制快照，因此可以原子替换原文件。`--list-commands` 与 `--command` 必须带 `--plugins`，二者互斥，也不能与 ACP、`--env-file`、`--session`、`--state-dir` 同用。该入口不读模型配置，不写会话文件。清单须为普通文件，不超过 64 KiB。`jar` 相对清单所在目录解析。清单无效时退出码为 2。

Java 路由器按同样步骤编译 [`RouterExtension.java`](../examples/plugins/java-router/RouterExtension.java)，清单改用 [`examples/plugins/java-router/plugins.json`](../examples/plugins/java-router/plugins.json)。该清单授予 `router/auto`，并把 `thinkingLevel` 设为 `high`，路由器选择 `large`。真正发请求的 CLI 或 ACP 还需要已配置的 `AUTODEV3_MODEL` 与 `AUTODEV3_BASE_URL`，会访问所配置的模型地址。

```sh
mkdir -p build/plugin-demo/router-classes
javac --release 17 -cp "cli/build/install/autodev3/lib/*" -d build/plugin-demo/router-classes \
  examples/plugins/java-router/RouterExtension.java
jar --create --file build/plugin-demo/java-router.jar \
  -C build/plugin-demo/router-classes . -C examples/plugins/java-router META-INF
cp examples/plugins/java-router/plugins.json build/plugin-demo/java-router.json
```

ACP 同样接受 `--plugins`。写入工具还须同时满足启动时的 `--allow-write` 与客户端逐次批准。ACP 不提供离线命令入口。

工具 JAR 仍按同样步骤编译 [`WorkspaceExtension.java`](../examples/plugins/java/WorkspaceExtension.java)，清单改用 `examples/plugins/plugins.json`。观察事件时把 `observeEvents` 设为 true。拦截工具时把 `interceptTools` 写成含 `workspace_name` 的数组。Java 工具与钩子都返回 `CompletionStage`。`JavaToolCall.update` 可从任意线程发送进度 JSON。Java 路由器实现 `JavaModelRouter`，请求 JSON 不含消息、端点、headers、凭据和中止信号。

## Node 文件、Pi 别名与权限

`ExtensionHost` 与 SDK `resourceLoader` 的默认导入器只接受本地 `.mjs` `.js` ESM 路径或内联工厂。远程 URL、目录、CommonJS、`.ts`，以及指向不支持格式的符号链接都会被拒绝。`trusted-extensions.mjs` 发现 `.ts` `.js` `.mjs`，再用 Node 原生 `import` 加载。当前 Node 能导入只含可擦除类型的 `.ts`。宿主导入器和 `resourceLoader` 仍拒绝 `.ts`。

`discoverAndLoadExtensions` 与 `loadExtensions` 默认不安装 Pi 包别名。扩展若 `import "@earendil-works/pi-coding-agent"`，必须由宿主传入 `sdkImport: true`。此时入口模块可解析到 [`trusted-sdk.mjs`](../coding-agent/js/trusted-sdk.mjs)，`getAgentDir()` 返回宿主传入的 `agentDir`，不读进程环境。祖先目录里若已有可解析的实体包，实体包优先。`sdkImport` 需要 Node `registerHooks`。发现过程使用 `existsSync` `lstatSync` `statSync` `readdirSync` `readFileSync` `realpathSync`。以 `node --permission` 启动时，必须再用 `--allow-fs-read` 放开 SDK、示例和扩展文件，否则在读取模块时失败。这些开关只约束 Node 文件系统 API，加载完成后的插件代码仍按进程权限运行。

### 显式命令和安装权限

`pi.exec(command, args, options)` 默认拒绝执行。受信宿主可以把 [execCommand](../coding-agent/js/exec.mjs) 传给加载器，也可以传入限制命令和参数的函数。加载器的生命周期和调用方的取消信号都会传给它。授予进程能力前需评估插件本身，进程内模块可以自行导入 Node API。

[DefaultResourceLoader](../coding-agent/js/trusted-resources.mjs) 从显式指定的 `cwd` 和 `agentDir` 加载资源。[DefaultPackageManager](../coding-agent/js/package-manager.mjs) 解析本地路径、npm 与 Git 来源。它核对 npm 包名、版本范围和清单路径。对指定 Git 引用的包，还会在本地核对 `HEAD` 与分支、标签或提交号。支持 `packed-refs` 记录的目标提交，也可在包目录内按对象 ID 校验并展开最多八层带注释的松散标签，每个对象压缩前后均限 64 KiB。自定义文件系统需显式提供 `readLooseGitObject` 才能读取松散对象。如果缓存核验需要一个未记录于 `packed-refs` 的目标提交，而对应标签对象仅存在于 pack 文件中，核验会拒绝该标签。未找到引用、无法在包目录内核对引用或版本不匹配时，都按缺失处理。缺失时，包管理器只有在 `onMissing` 返回 `"install"` 且宿主提供 `installPackage` 时才请求安装。给受信资源加载器注入安装回调本身就授予缺失时安装的权限。安装位置和联网策略由宿主负责。

宿主提供自定义安装目录时，返回绝对路径。包管理器在当前实例内按来源、版本与作用域记录该目录，后续解析先核对它，再检查默认缓存。`getInstalledPath` 与 Pi 一样可以返回已存在的目录，是否能加载其中的扩展以 `resolve` 校验为准。内置 `SettingsManager` 在锁内读取最新的包列表并应用变更，写回失败会抛错。自定义存储如需支持并发编辑，应提供同步的 `editPackages`，仅提供读取和设置方法时由宿主管理并发。

浏览器由构造参数 `importer` 提供打包映射。未授权 id 会在调用 importer 之前被拒绝。

## Kotlin 内置目录

编译进应用的插件使用 `HostPlugin`。`install` 只在激活期间注册。`virtualModel` 与 JS、Java 走同一套授权和批准目标。`ServiceKey` 声明依赖。缺失、循环或伪造同名键会在工厂运行前失败。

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

选择串必须是 JSON 数组。`catalog.reload(host, """["commands@1.0"]""")` 才会激活。Wasm、iOS 和 Android 只能走这条内置目录，但仍可由宿主注入 `modelTargets` 做路由。

## 与 Pi 的差距

| 主题 | Pi | AutoDev 4 |
|---|---|---|
| 发现 | CLI 默认扫描项目与全局 `extensions/`，`agentDir` 可缺省 | `DefaultResourceLoader` 和 `discoverAndLoadExtensions` 可以扫描。`createExtensionResourceLoader`、宿主、CLI、ACP 使用显式配置 |
| 加载 | jiti 加载 `.ts` 与 `.js` | 宿主与 `createExtensionResourceLoader` 只接受 `.mjs` `.js`。`trusted-extensions.mjs` 发现 `.ts` `.js` `.mjs`，用 Node 原生导入，不用 jiti |
| Pi 包名 | 扩展直接导入 `@earendil-works/pi-coding-agent` | 仅 `sdkImport: true` 时为入口模块提供别名 |
| 命令 | `/name` 调度，重名加序号 | 宿主命令只由宿主调用，重名失败。SDK 会话与 Pi 相同 |
| 虚拟模型 | 路由器看到消息、原因、失败请求和可存储状态，目标来自目录 | SDK 会话对齐该请求面。宿主路由器只能在批准目标中选择，看不到消息和凭据 |
| 权限 | 已加载扩展默认可注册 | 宿主的工具、观察、拦截、命令、虚拟模型分别授权 |
| Java | 无 ServiceLoader JAR 入口 | JVM 通过清单打开自包含 JAR |
| 隔离 | 扩展在进程内运行 | 同样不是沙箱 |

Pi 的 `extensions-discovery`、`extensions-runner` 与 `virtual-models` 描述会话扩展和 SDK 路由。宿主钩子见 [`conformance/contracts/extension-hooks.spec.mjs`](../conformance/contracts/extension-hooks.spec.mjs)。命令与离线 CLI 见 [`conformance/extension-commands.test.mjs`](../conformance/extension-commands.test.mjs)、[`conformance/cli-commands.test.mjs`](../conformance/cli-commands.test.mjs)。发现与别名见 [`conformance/sdk-extension-discovery.test.mjs`](../conformance/sdk-extension-discovery.test.mjs)、[`conformance/sdk-import-map.test.mjs`](../conformance/sdk-import-map.test.mjs)。宿主路由见 [`conformance/extension-host-lifetime.test.mjs`](../conformance/extension-host-lifetime.test.mjs)。Java 路由清单见 [`conformance/cli-java-router.test.mjs`](../conformance/cli-java-router.test.mjs)。SIGINT 见 [`conformance/cli-command-shutdown.test.mjs`](../conformance/cli-command-shutdown.test.mjs)。
