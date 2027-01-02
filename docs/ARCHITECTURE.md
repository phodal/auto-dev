# AutoDev 4 运行时架构

## 决策

仓库只维护独立 AutoDev 4 Runtime，以 Kotlin Multiplatform 实现 Pi 的执行模型。仓库根目录直接维护唯一的 Gradle Wrapper、版本目录、构建图、测试和 CLI。旧 IDEA 插件、`mpp-*`、`xiuper-*`、旧应用及其构建和发布入口均已移除。旧源码通过 Git 历史访问，用户机器上的配置与会话保持原样。实际覆盖范围见[验收记录](CONFORMANCE.md)。

对照版本为 [Pi 1.12.0 · 295ba95](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008)。上游的模块名、事件名和调用顺序是协议依据。不同语言间用相同输入、事件和副作用验证兼容性，保留 [Pi 许可证](../NOTICE.md)。核心逻辑由本仓库的 Kotlin 实现。JS 入口按 Pi 的命名组合导出，缺产物时直接失败。

```mermaid
flowchart TD
  IDE["IDE / 编辑器"] -. ACP stdio .-> ACP["JVM ACP 适配器"]
  CLI["JVM CLI"] --> Local["LocalCodingAgent"]
  ACP --> Local
  CLI --> Personal[个人会话服务]
  Browser[桌面和手机浏览器] -. HTTP .-> Personal
  Attach[attach 终端] -. HTTP .-> Personal
  Personal --> Supervisor[SessionSupervisor]
  Supervisor --> Host
  Local --> Host["host · ExecutionHost"]
  NodeHost["JS ExtensionHost"] --> Host
  NodeSDK["JS createAgentSession"] --> Session["coding-agent · AgentSession"]
  Host --> Session
  Session --> Agent["agent · Agent / AgentLoop / runToolCall"]
  Agent --> AI["ai · Model / Transcript / Stream"]
  Agent --> Schema["schema · 参数校验和类型转换"]
  Host --> Ports["Workspace / Process / ReceiptStore"]
  Host --> Context["context-engine · 任务上下文"]
  CLI --> Context
  Session --> Ports
  Transport["注入的 ChatHttpTransport / ModelStream"] --> AI
  Plugins["JVM JAR / JS ESM / 内置工厂"] --> Host
  Factories["JS SDK · 显式扩展工厂"] --> Session
```

实线表示现有调用方向。个人会话服务由 CLI 启动，网页和远程终端通过带设备授权的网关接入，详见[多端接续](REMOTE-SESSIONS.md)。普通 JVM CLI 与 ACP 走 `LocalCodingAgent` 和 `ExecutionHost`。Node 基础 SDK 直接创建 `AgentSession`，由调用方提供工具、流和存储。`ExecutionHost` 在组装时注入能力。Agent 循环只接收已解析的模型、消息、工具和回调。工作目录、网络、凭据、审批和执行目标由外部提供。

## KMP 边界

八个共享模块 `schema`、`ai`、`agent`、`coding-agent`、`codemode`、`context-engine`、`durable`、`host` 均声明 JVM、Android、iOS、JS 和 Wasm。六个 JVM 模块为 `storage-sqlite`、`storage-postgres`、`gateway`、`worker`、`platform`、`cli`，目标字节码为 JVM 17。`expect`/`actual` 用于平台 HTTP、插件格式、对象身份与后台任务等待等少量平台差异。文件、进程、会话目录和插件装载由宿主注入或平台源集实现。能力缺失时显式报错。

| 层 | 共享实现 | 平台实现 | 当前缺口 |
|---|---|---|---|
| `schema` | JSON Schema 子集、校验、转换 | JS 只做类型还原 | 无独立平台 I/O |
| `ai` | 协议适配、transcript、SSE 解码 | JVM 用 JDK HTTP，Android / iOS 用各自 HTTP，JS 与 Wasm 用 Fetch | Codex WebSocket 工厂只在 JVM 与 JS。未注入连接池时只走 SSE |
| `agent` | 无状态循环、工具批次、有状态 Agent | JS 适配 Promise、异步迭代器和默认可选流函数 | 原生宿主必须显式注入 `ModelStream` |
| `coding-agent` | 会话树、压缩、工具端口、系统提示 | JS 提供 Node 文件与进程、会话文件宿主和 Pi 风格扩展 | Wasm / Android / iOS 没有本机工作区实现 |
| `codemode` | 代码执行端口与工具桥接 | JVM 注入 QuickJS WASM sidecar | 其他平台显式报告当前引擎不可用 |
| `context-engine` | 工作区索引、词法检索、预算组装与已批准记忆召回 | JVM 读取本机工作区和 Git 历史 | 其他平台由宿主注入文件、历史和记忆端口 |
| `durable` | 日志、租约、回执、工作流与收件箱契约 | JDBC 后端独立置于 JVM 模块 | 原生和浏览器持久化后端需由宿主实现 |
| `host` | 绑定、授权、回执、插件图 | JVM 提供磁盘工作区、会话锁和 JAR，JS 提供 ESM 装载 | Android / iOS / Wasm 只能装内置插件，也没有本地 CLI |
| `cli` | 无 | JVM 终端与 ACP stdio | 协议类型留在这一层 |

`coding-agent` 的 `FileOperations`、`ProcessOperations`、`SearchOperations` 是端口。JVM 由 `host` 的 `JvmWorkspace` 等实现，Node 由 `coding-agent` 的 JS 源集实现。未注册进程端口时不发布 bash。

Node 内置本地 Shell 在主进程退出后继续读取输出，连续 100 毫秒无输出时释放被后台后代持有的管道。输出回调仍在等待时，主进程关闭不会将工具操作标记为成功。取消、超时或输出回调异常仍会在 POSIX 系统上终止原进程组。正常完成时保留显式启动的后台进程。已脱离原进程组的后代及 Windows 后代进程树不受此保证覆盖。

## 模块与不变量

| 模块 | 承担的责任 | 不变量 |
|---|---|---|
| `schema` | 工具参数的 JSON Schema 子集，校验、转换和错误路径 | 校验结果写到副本。原始 transcript 参数保持不变。无法解析或成环的 `$ref` 记为错误 |
| `ai` | 模型描述、内容块、工具声明、上下文、流式响应和结束原因 | 系统消息重放得到有效提示和工具列表。模型输入从 transcript 派生。凭据由调用方按请求提供 |
| `agent` | 无状态循环、工具批次、钩子和有状态 Agent | Agent 持有队列和正在运行的状态。工具执行只认结构化 toolCall。任意文本不触发工具或结束任务 |
| `coding-agent` | AgentSession、会话树、压缩、项目资源、内置工具端口 | 工作区和进程操作通过可替换端口执行。按父节点恢复分支。从磁盘恢复的历史不重新执行写入 |
| `codemode` | 代码执行契约、工具桥接与 QuickJS WASM 引擎适配 | 代码调用工具仍经过会话与宿主授权，未实现的平台显式失败 |
| `context-engine` | 本地任务上下文：索引、检索、预算组装、意图识别和记忆审核 | 未批准记忆不进入召回。试算不能改变实际召回。返回内容一律标为不可信证据。预算计入完整 JSON |
| `durable` | 单写者租约、fencing token 和原子提交接口 | 过期或被接管的 writer 不能提交。一次提交中的日志、分支选择和回执要么全部可见，要么全部不可见 |
| `storage-sqlite` | JVM SQLite 实现的 DurableStore | 使用 WAL 与 `BEGIN IMMEDIATE`。驱动不进入 commonMain 或其他平台 |
| `storage-postgres` | JVM PostgreSQL 实现的 DurableStore | 事务 SQL 与 fencing token。无数据库时只跑 schema/contract 测试 |
| `host` | 会话所有权、执行位置、授权、幂等和执行回执 | 模型无权指定身份、放宽权限或切换设备。宿主授权最终的参数和目标。未知结果必须先核对。默认仍使用 `SessionDirectory` 文件后端 |
| `gateway` | Ktor 会话 API 与 `ConversationView.watch()` | 多客户端只读已提交 seq。写入仍受单写者租约约束 |
| `worker` | 远端执行面与出站机器守护进程 | 授权和回执保留在 host，远端只执行已批准的请求。守护进程只向外连接 |
| `platform` | 组织、项目、密钥、机器、Agent 配置与事件 API | 控制面状态与会话 DurableStore 分开存放。机器离线时显式失败 |
| `cli` | JVM 应用、终端和 ACP stdio | 只有这里依赖 ACP SDK。协议数据不进入共享模型，标准输出按模式分离 |
| 各端适配 | 本地文件系统、进程、网络、凭据、存储、事件投影 | JVM/Android/iOS/JS/Wasm 共享协议。能力不可用时显式禁用或报错，不返回伪成功 |

## 依赖方向与接入方式

以下为 Gradle 的直接模块依赖。`host` 对 SQLite 的依赖只在 `jvmMain`，其余平台不会解析 JDBC。

```mermaid
flowchart TD
  SDK[js-sdk · JS 发行包] --> Host[host]
  CLI[cli] --> Host
  CLI --> Gateway[gateway]
  Gateway --> Host
  Gateway --> Durable[durable]
  Worker[worker] --> Host
  Worker --> SQLite
  Platform[platform] --> Gateway
  Platform --> Host
  Platform --> Durable
  Platform --> SQLite
  Host --> Coding[coding-agent]
  Host --> Code[codemode]
  Host --> Context[context-engine]
  Host --> Durable
  Host --> SQLite[storage-sqlite · jvmMain]
  SQLite --> Durable
  Postgres[storage-postgres] --> Durable
  Code --> Coding
  Coding --> Agent[agent]
  Agent --> AI[ai]
  Agent --> Schema[schema]
```

`js-sdk` 只负责 JavaScript 发行。它从 `host` 的依赖图一次链接 Kotlin/JS，所有手写入口共享同一份标准库、协程和模型状态。Node 和浏览器共用会话工厂，只有 Node 入口安装文件会话宿主。构建与使用方式见 [JavaScript SDK](JS-SDK.md)。

底层模块不反向依赖 Host、CLI 或传输协议。`worker` 运行时依赖 SQLite 调用日志，但不取得会话租约。`host:installCli` 是发行物复制任务，兼容早期安装路径，不参与运行时依赖。

扩展按以下边界接入。

- 模型供应商实现或注入 `ChatHttpTransport` / `ModelStream`，协议转换留在 `ai`。
- 新平台实现文件、进程、搜索和凭据端口，再由宿主绑定工作区及能力。Android、iOS、Wasm 的 KMP 目标保留，目前没有独立应用界面和完整本机工作区宿主。
- 持久化实现 `DurableStore`，数据库驱动留在平台模块。恢复、租约与副作用回执沿用共享契约。
- 编辑器通过 CLI 的 ACP stdio 接入。多客户端提交和状态订阅通过 Gateway。新 UI 无需继承旧 Renderer 或 DevIns 类型。
- 远程目标通过执行环境工厂选择 Worker。授权、稳定操作键和回执由 Host 管理。
- 工具与插件显式注册。插件和 Code Mode 共用会话工具路径，不能绕过宿主授权。
- 任务上下文通过 `ContextWorkspace`、`GitHistory` 和 `MemoryStore` 注入。JVM 由 `openLocalContext` 绑定本机目录。详见[上下文引擎](CONTEXT-ENGINE.md)。

`conformance/architecture.test.mjs` 校验模块集合、直接依赖图、无环性、平台划分、ACP SDK 位置以及旧产品构建入口已移除。该检查随 CI 运行。Gradle 解析依赖时继续拒绝 IntelliJ、PSI 和 Jewel 相关依赖组。

## 提供方与注入 transport

协议编解码在 `commonMain`。`ChatHttpTransport.post` 只负责发出请求并交付状态码与字节流。`ModelStreams` 按 `model.api` 选择适配器，每次请求再读取当前模型，因此回合中换模型会换协议。`ModelStreams.builtIn()` 默认取当前平台的 `platformChatTransport()`。宿主也可以传入自己的 transport 或整份 `ModelStream`。

内置协议是 `openai-completions`、`openai-responses`、`anthropic-messages`、`mistral-conversations`、`pi-messages`、`openai-codex-responses`、`google-generative`。模型目录由宿主提供静态列表，运行时不做网络发现。CLI 与 ACP 使用 SSE。嵌入式宿主可再注入 `CodexWebSocketSessions`。请求了 WebSocket 但没有连接池时，返回明确的不可用错误。

原生 `LoopConfig` 必须带 `ModelStream`。JS 兼容层保留 Pi 的 `setDefaultStreamFn`。调用方省略 `streamFn` 时使用已安装的默认流，未安装则失败。`LocalCodingAgent` 在物理模型上绑定 `ModelStreams.builtIn().boundTo(model)`，目标的 provider、api、baseUrl 或 headers 变化时拒绝继续用旧绑定。虚拟模型必须同时给出已批准的物理目标和各自的流。

## 一个回合如何执行

顺序与 Pi `agent-loop` 对齐，并由 `AgentSession` 包在会话层之外。

1. 一次 `prompt` 开始一轮运行。发出 `agent_start`、`turn_start` 和输入消息。续跑只接受可继续的历史尾部。系统消息携带工具增删，用当前可执行集合校正声明。
2. 边界顺序是准备下一轮、取插话、准备本次请求、变换上下文、转换为模型消息、请求模型。`prepareNextTurn` 耗时较长时，若先前插话队列为空，需再取一次新插话，同时遵守单条或整批消费设置。`prepareRequest` 之后不再取插话。
3. 先处理完整助手消息。错误和中止直接结束。长度截断产生的调用全部返回错误，残缺参数不会执行。工具先准备参数并校验，再经过前置钩子，然后执行并应用后置钩子。嵌套调用走同一条 `runToolCall`。循环层按 Pi 在前置钩子改参后直接执行，宿主插件拦截改参后会再做 schema 校验。
4. 默认并发。任一工具要求串行，或配置为串行，就串行处理整批。并发完成事件反映实际完成顺序，结果消息按原始调用顺序入历史。每个调用 ID 都需要结果，包含阻止、取消、抛错和找不到工具。全部结果都带 `terminate` 时，本批之后停止工具续轮。
5. `finishTurn` 在工具结果入历史后、`turn_end` 前运行。显式结束不再取排队消息。工具反馈或插话优先触发自然续轮，正常准备结束时才取排队追问。显式继续在没有自然请求时最多再发一次仅含上下文的请求。
6. `agent_end` 结束一次底层循环。`AgentSession` 仍可能重试、压缩，或在 `beforeSettle` 响应扩展和新输入。JS 订阅者等待 `agent_settled`。宿主等待 `prompt` 返回。异步订阅者结束后才进入空闲。完整消息先写入会话日志，再对观察者可见，日志失败时会话从已提交历史重建内存消息。

## 端到端调用

下列入口共用 `AgentSession` 和 Agent 循环，授权模型不同。

**JVM CLI。** 解析工作区、会话目录和效果开关后，`LocalCodingAgent.open` 绑定真实路径、打开带写锁的会话目录，并按 `--allow-write` / `--allow-shell` 注册本地工具。默认授权器全部放行。随后 `runtime.prompt` 进入 `ExecutionHost`，再进入 `AgentSession.prompt`。项目技能和提示模板只在显式资源策略下展开。`--plugins` 在打开后 `reloadSources`，清单或装载失败会关闭已打开的会话。

**离线检查。** `checks run` 复用 SQLite `DurableSession`、Host 授权和 `StoreTaskRunner`，在私有 Git 文件副本中执行显式选定的 Node 测试。`checks show` 与 `evidence show` 通过只读 SQLite 快照加载回执、任务和证据，核对当前工作区及外部报告。三个命令都在模型配置、插件装载和普通 Agent 创建前分流。见[检查协议](CHECKS.md)。

**ACP。** `acp` 子命令用同一 `openAgent` 创建会话，授权器换成客户端逐次批准。读取直接允许。写入和进程必须先出现在启动效果里，再由客户端批准一次。客户端工作目录必须等于启动时绑定的工作区。转发的 MCP、额外根目录和配置覆盖会被拒绝。一次 ACP `prompt` 等到会话真正返回，期间可能跨过多次 `agent_end`。取消只停止当前 attempt。关闭会话时中止运行、等待结束并释放插件与目录锁。编辑器职责划分见[编辑器解耦设计](IDE-INDEPENDENCE.md)。

**JS SDK。** `createAgentSession` 要求调用方给出模型或已有 Agent，默认只注册传入的工具，不经过 `ExecutionHost` 回执。需要 Pi 风格本机工具时显式导入 `trusted-local`。需要宿主授权、attempt ID 和插件图时使用 `ExtensionHost`，它包装同一份 `ExecutionHost`。

**原生工具嵌套调用。** 执行中的 Kotlin 工具通过 [currentNestedToolScope()](../coding-agent/src/commonMain/kotlin/cc/unitmesh/autodev/coding/nested/SessionNestedCalls.kt) 取得当前调用作用域，再用 `executeTool(name, args)` 调用子工具。父子调用共享取消信号。子工具使用当前会话的注册表，独立执行校验、拦截、授权和回执处理。授权和存储回调无法取得工具作用域。工具返回后，持有的旧作用域不再有效。原生链最多嵌套 8 层，子调用编号避开同一批模型生成的编号。

子调用的进度带 `parentToolCallId`。父工具的 `message_start` 和最终消息都能读到 `nestedCalls` 与汇总用量。会话只追加一条父工具结果，恢复会话不会重放子调用。JS SDK 继续通过 `ctx.executeTool` 提供对应入口。

串行父工具在执行期间占用自己的队列位置。它发起的多个串行子调用在独立的子队列中依次执行，孙级调用无需再次等待父级已经持有的锁。并行分支共用最近一级队列。这个约束比当前 Pi 对串行父工具的后代调用更严格。

在 JS 会话中，`tool_call`、工具执行与 `tool_result` 共用本次校验后的参数对象。宿主前置钩子能看见扩展对参数的修改，仍可阻止执行。嵌套调用记录在运行钩子前单独取快照，避免执行中的修改污染历史。记录对象时省略 `undefined`，数组空位及非有限数记为 `null`。安全整数范围内的 `bigint` 记为数值，范围外的记为十进制字符串。

**JS Host。** `ExtensionHost.prompt` 进入 `ExecutionHost.prompt`。命令只通过 `invokeCommand` 执行。停止、插话和追问都核对当前 attempt ID。

`AgentSessionRuntime.replace` 先结束当前响应，再创建候选会话，候选成功后才关闭旧实例并绑定新事件。候选工厂失败时原会话仍可继续。这与 Pi 先拆除再创建的顺序不同。旧引用不能操作新会话。

## 扩展隔离、授权与回执

`PluginGrant` 在创建宿主时固定，分别约束工具效果、观察、拦截、命令和虚拟模型。宿主在导入外部代码之前先核对整份计划，拒绝未授权、重复 ID 和当前平台不支持的格式。JVM 接受内置插件和 `JVM_SERVICE` JAR。JS 接受内置插件和 `JS_MODULE`。Android、iOS 和 Wasm 只接受 `BUNDLED`，由 `BundledPluginCatalog` 按精确 `id@version` 选择。类加载器和模块表只限制发现范围，插件仍拥有当前进程权限。

宿主插件与 SDK `resourceLoader` 是两条入口。宿主命令只由 `invokeCommand` 或 CLI `--command` 触发，提示词里的斜杠文本进入模型回合。SDK 保留 Pi 的 `/name` 分派，以及单个工厂失败后继续加载后续工厂。默认 SDK 加载器和宿主都不扫描工作区。Pi 风格目录发现只存在于显式导入的 trusted SDK。两条默认路径都不自动执行仓库脚本。细节见[插件指南](PLUGINS.md)。

工具先准备参数，处理模型返回的参数解析错误，再执行 Schema 校验和前置钩子。宿主拦截器改参后再校验，`Authorizer` 按最终参数授权。写入或进程操作先领取回执，执行后再调用后置钩子。读取不占用回执。同键同参复用已完成结果，参数或范围变化视为冲突。领取后若尚未执行就被取消，可以释放预留，一旦开始执行，传输失败或进程丢失会留下未知回执，重试前必须 lookup。宿主拒绝记为失败，结果钩子只能补充诊断细节，不能改成成功。进行中的 prompt 继续使用启动时的工具版本和订阅，新插件图在本次尝试结束后再生效。装载失败按注册逆序释放候选，并保留上一版。

## JVM 与 Node 共用项目信任文件

两个宿主共用 `trust.json`。跨进程协调要求各方使用兼容的 `trust.json.lock` 目录锁。Node 通过调用方提供的 `proper-lockfile` 同步接口加锁，JVM 使用同名目录。真实目录锁的获取等待预算约为 1 秒，覆盖另一个 JVM 冷启动的时间。目录锁写入者先在锁目录内独占一个带 UUID 的 `.part` 文件，再读取旧决定。原子重命名到 `trust.json` 即完成提交。此后即使释放锁失败，也不把写入报告为失败。

Node 调用方也可以注入内存锁。内存锁仍按 Pi 的 10 次尝试处理，只在该注入实现内部互斥。它不创建 `trust.json.lock` 目录，暂存文件放在 `trust.json` 旁边。此时 JVM 或其他使用目录锁的写入者仍能取得自己的锁，并发更新可能互相覆盖。

在本地文件系统上，目录锁超过 10 秒未更新时，AutoDev 会复核目录身份和时间，原地接管空目录、仅含一个合法暂存文件的目录，或仅含零字节 `.autodev-trust-claim` 的目录。多个竞争者先通过原子重命名确定谁能收回旧文件。成功者清理旧文件，独占接管标记并将它改名为新的暂存文件。只有重命名前后文件身份一致且长度为零，才开始读取信任决定。若当前写入者已提交，较晚退出的竞争者撤回自己的标记后发现原目录为空，会在同一目录内重新申请，最多尝试八次。清理时核对文件身份，释放目录只重试删除同一个空目录。即使旧进程恰好暂停在最后一次检查与重命名之间，恢复后也无法覆盖较新的决定。多个残留、符号链接和陌生文件都原样保留，读写失败。

原版 Pi 的 `proper-lockfile` 不能自行移除非空的过期锁。AutoDev 写入过程中若异常退出，等锁过期后先用 AutoDev 的 JVM 或 Node 存储读取一次即可接管已知残留。路径式文件系统接口无法阻止其他进程在检查与操作之间替换路径，这个协议用于协作进程。未验证网络文件系统。

## 失败清理

- 会话打开失败时关闭已取得的目录锁。插件重载失败时关闭整个 `LocalCodingAgent`。
- 插件候选在身份不符、缺服务、循环依赖或激活抛错时整图丢弃，已打开的源也要 `release`。
- 持久化失败时，内存 transcript 回到已提交日志，避免未写入消息进入下一轮请求。
- `stop(attempt)` 只中止编号匹配的尝试。`sendNow` 先占住下一槽位再停止旧运行，避免旧界面的停止误伤新运行。
- ACP 传输关闭时逐个关闭会话。离线 `--command` 使用拒绝一切模型请求的流，进程退出时释放宿主。
- 会话替换时若旧会话关闭失败，会作废已创建的候选并回到替换前的所有权。

## 从 AiWorkforce Platform 吸收的约束

以下是 AutoDev 的设计选择。参照 2026-12-27 的 Platform 主线，在此只保留可复用原则。

- **交互意图**。Queue、Steering、Send now 各自有语义。插话在安全的回合边界消费，排队追问等自然停止，立即发送需要用户确认并等待旧运行停止。宿主用 attempt ID 防止旧界面的停止或撤回误伤新运行。
- **插件与宿主**。插件声明资源、工具和策略，业务提示跟随插件版本。宿主校验作用域并显式注册执行器。LLM provider 产生消息，外部 CLI 或 Worker 负责执行，两者生命周期不同。权限和目标不能由提示词决定。
- **执行位置**。允许使用的工作区集合与一次运行实际绑定的目录分别建模。启动后固定主体、会话、执行目标、工具版本。设备离线时显式报告，不能静默切换到另一台机器。
- **写入恢复**。操作 ID 与已授权的参数、主体和目标绑定。同键同参复用回执，异参冲突。网络中断或进程死亡留下未知结果时先 lookup，不能把“没收到回复”当作“没执行”。持久化只能保证有记录的边界，不能对任意 shell 承诺恰好一次。
- **分开验收**。模型停止、工具成功、进程退出、文件交付和用户验收分别记录。一轮模型回复完成不构成远端任务交付证明。

## Durable 演进

Phase 1 抽出 `DurableStore` / `SessionLease`，SQLite 把日志、分支选择和回执放进同一事务。Phase 2 增加稳定操作键、模型请求意图、`requestId` 幂等、Hook memo、文档和崩溃后续跑：历史尾部是带未完成工具调用的 assistant 时，恢复流程补上已存回执或中断结果，而不是停在 `Cannot continue from message role: assistant`。审批 hook 与边界 hook 的第一次决定写入 memo，恢复后复用。Phase 3 增加 Postgres 后端和 Ktor gateway：迟到客户端先拿 snapshot，再按 `afterSeq` 收 delta，submit / steer / followUp 复用 `requestId` 与 `Attempt`。ACP 仍走现有单连接 stdio；多端迟到加入和 steer 使用 gateway 的 SSE snapshot/delta，而不是把 ACP 会话状态搬到 WebSocket。ACP over WebSocket 只作为后续适配层评估，不改变 Durable 控制面。会话恢复只把当前分支工作集载入内存，完整日志留在 store。节点接管会重新获取租约并恢复未完成任务；已注册 Host 的同步 Gateway 用 `resumeIfNeeded()` 核对活动提交和选中分支。已答复的会话可以重复接管，不会仅因孤立模型任务再调用模型。空闲 watch 只读取会话 revision，不反复加载完整 journal。`requestId` 在提交尚未写入 journal 时重试会重新提交原文，不会把未开始的请求标成完成。Phase 4 用 `ExecutionEnvFactory` 按 `ExecutionBinding.target` 选择本地 JVM 或 `:worker` 远端执行面；离线目标显式失败。后台压缩记为 background task，不阻塞当前 turn；下一次请求只有在上下文放不下时才等待摘要。父任务取消会向下传递且默认不影响 background task。截断的模型请求在恢复后续发，部分回答留在 transcript 中。

[云端会话](CLOUD-RUNTIME.md)由独立的 `cloudGateway` 受理。JVM `SessionSupervisor` 根据持久化的 `SessionSpec` 和服务端 `HostFactory` 重建 Host。`durable.workflow` 在共享层实现有版本的顺序步骤、审批及核对。队首唤醒和工作流转移共用事务。受管会话通过该入口执行，含写入和进程操作的工具批次串行处理。纯读取批次和本地宿主保留原执行模式。Gateway 的 PostgreSQL 依赖只用于测试。

## 与 Pi 的差距

Pi 仍提供完整的交互终端、RPC、打印模式、MCP、包管理、OAuth 登录和更多供应商协议。AutoDev 4 重写的是执行内核、会话、已实现的协议适配，以及 JVM / Node 宿主。

| 主题 | Pi | AutoDev 4 |
|---|---|---|
| 默认工具 | SDK 按设置启用内置读写和 bash | 基础 SDK 与 CLI 只注册宿主给出的工具。CLI 默认只读 |
| 扩展发现 | 扫描项目与全局 `extensions/`，并用 jiti 加载 TypeScript | 默认只打开显式工厂、路径或 JAR。trusted SDK 需另行导入才扫描 `.pi/extensions` |
| 命令重名 | 改写成带序号的调用名 | 宿主重名直接失败。SDK 会话命令保持 Pi 分派 |
| 会话替换 | 先拆除当前运行时再创建 | 先创建候选，失败时保留原会话 |
| 前置钩子改参 | 循环层改参后不再次校验 | 循环层同样不再次校验。宿主插件拦截改参后重新校验并授权 |
| 供应商 | Google、Bedrock、Azure、Vertex、图像等 | 共享内核提供原有六种对话协议，以及 `google-generative`。Bedrock Converse 由平台宿主注入 SigV4 流。OAuth 运行时未接入共享内核 |
| 本机执行 | Node 上的本地文件、shell 与 TUI | JVM CLI / ACP 与 Node SDK。Android、iOS、Wasm 需宿主自行注入端口 |
| 对照范围 | 各包完整测试树 | 以 `conformance/suites.mjs` 选入的原测为准，混合夹具单独报告 |

Pi 的 `agent-loop` 测试固定了事件顺序、截断失败、并行完成顺序、`finishTurn` 位置和续跑条件。会话运行时测试固定了替换前先结束当前响应。这些行为由 Kotlin 循环和会话层承担。未选入的 Pi 包、真实模型和真实编辑器客户端不在本文承诺范围内。

## 演进与验收

对照先固定上游测试文件哈希，再把被测入口换成 Kotlin/JS 导出，并阻止回落到上游实现。类型检查单独报告。模拟 provider 与真实模型、进程或设备分别计数。多端共享同一份接入契约。JVM 与 Node 使用真实工作区，编辑器通过 ACP 使用磁盘上已保存的文件。Android、iOS 和 Wasm 在宿主注入文件与进程端口之前，只共享循环、会话和内置插件。旧版用户数据保持原样。旧格式导入仍需独立实现和验收，移除旧产品不表示其数据可直接加载到新 Runtime。
