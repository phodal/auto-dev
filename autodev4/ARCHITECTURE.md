# AutoDev 4 运行时架构

## 决策

以 Kotlin Multiplatform 重写 Pi 的执行模型。`autodev4/` 有自己的 Gradle Wrapper、版本目录、构建图、测试和 CLI。KMP 模块与 JVM 模块独立构建，不导入旧的 `mpp-core`、Koog、DevIns、界面或测试。旧版产品入口保留。各端可以在新内核通过行为验收后独立切换。实际覆盖范围见[验收记录](CONFORMANCE.md)。

对照版本为 [Pi 1.12.0 · 295ba95](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008)。上游的模块名、事件名和调用顺序是协议依据。不同语言间用相同输入、事件和副作用验证兼容性，保留 [Pi 许可证](NOTICE.md)。

```mermaid
flowchart TD
  IDE["IDE / 编辑器"] -. ACP stdio .-> ACP["JVM ACP 适配器"]
  ACP --> Host
  CLI["JVM CLI"] --> Host
  UI["Compose / Web / Mobile"] -. 后续接入 .-> Host
  SDK["coding-agent · AgentSession"]
  SDK --> Agent["agent · Agent / AgentLoop / runToolCall"]
  Agent --> AI["ai · Model / Transcript / Stream"]
  Agent --> Schema["schema · 参数校验和类型转换"]
  SDK --> Ops["Workspace / Process / SessionStore"]
  Host["host · 授权 / 位置 / 操作回执"] --> SDK
  Host --> Ops
  Sources["JVM ServiceLoader / JS ESM / 内置插件"] --> Registry["host · 插件装载和授权"]
  Registry --> Host
  Factories["JS SDK · 显式扩展工厂"] --> SDK
  Provider["模型适配器"] --> AI
  Bridge["Kotlin/JS 导出"] --> Agent
  Bridge --> SDK
  Upstream["Pi 原始测试"] -.-> Bridge
```

实线表示现有调用方向。Host 在组装时注入能力。Agent 循环只接收已解析的模型、消息、工具和回调。工作目录、网络、凭据、审批和执行目标由外部提供。JS 适配 Promise、异步迭代器和对象转换。不同端使用同一份 commonMain，文件、进程与 HTTP 由平台实现或宿主注入。

## 模块与不变量

| 模块 | 承担的责任 | 不变量 |
|---|---|---|
| `schema` | 工具参数的 JSON Schema 子集，校验、转换和错误路径 | 不在原始 transcript 参数上写入默认值或类型转换。未知引用不能放行写入 |
| `ai` | 模型描述、内容块、工具声明、上下文、流式响应和结束原因 | 系统消息重放得到有效提示和工具列表。模型输入从 transcript 派生，私有元数据只在必要的边界投影 |
| `agent` | 无状态循环、工具批次、钩子和有状态 Agent | Agent 持有队列和正在运行的状态。工具执行只认结构化 toolCall，任意文本均不触发工具或结束任务 |
| `coding-agent` | AgentSession、会话树、压缩、项目资源、内置工具、扩展 | 工作区和进程操作通过可替换端口执行。按父节点恢复分支，不从历史重新执行写入 |
| `durable` | 单写者租约、fencing token 和原子提交接口 | 过期或被接管的 writer 不能提交。一次提交中的日志、分支选择和回执要么全部可见，要么全部不可见 |
| `storage-sqlite` | JVM SQLite 实现的 DurableStore | 使用 WAL 与 `BEGIN IMMEDIATE`。驱动不进入 commonMain 或其他平台 |
| `storage-postgres` | JVM PostgreSQL 实现的 DurableStore | 事务 SQL 与 fencing token。无数据库时只跑 schema/contract 测试 |
| `host` | 会话所有权、执行位置、授权、幂等和执行回执 | 模型无权指定身份、放宽权限或切换设备。宿主授权最终的参数和目标。未知结果必须先核对。默认仍使用 `SessionDirectory` 文件后端 |
| `gateway` | Ktor 会话 API 与 `ConversationView.watch()` | 多客户端只读已提交 seq。写入仍受单写者租约约束 |
| `cli` | JVM 应用、终端和 ACP stdio | 只有这里依赖 ACP SDK。协议数据不进入共享模型，标准输出按模式分离 |
| 各端适配 | 本地文件系统、进程、网络、凭据、存储、事件投影 | JVM/Android/iOS/JS/Wasm 共享协议。能力不可用时显式禁用或报错，不返回伪成功 |

### 一个回合如何执行

1. 一次 `prompt` 开始一轮运行。发出 `agent_start`、`turn_start` 和输入消息。续跑只接受可继续的历史尾部。系统消息携带工具增删，用当前可执行集合校正声明。
2. 边界顺序是准备下一轮、取插话、准备本次请求、变换上下文、转换为模型消息、请求模型。准备阶段耗时较长时，需再检查新插话，同时遵守单条或整批消费设置。
3. 先处理完整助手消息。错误和中止直接结束。长度截断产生的调用全部返回错误，禁止执行残缺参数。工具先准备参数，校验后经过前置钩子，再执行并应用后置钩子。嵌套调用共用同一条校验和授权链。
4. 默认并发，任一工具要求串行就串行处理整批。并发完成事件反映实际完成顺序，结果消息按原始调用顺序入历史。每个调用 ID 都需要结果，包含阻止、取消、抛错和找不到工具。
5. `finishTurn` 在工具结果入历史后、`turn_end` 前运行。显式结束不消费待发送消息。工具反馈或插话优先触发自然续轮，正常准备结束时才取排队追问。显式继续最多额外触发一次上下文请求。
6. `agent_end` 结束一次底层循环。会话层仍可能重试、压缩、响应扩展或消费新输入。JS 订阅者使用 `agent_settled`，宿主等待 `prompt` 返回。所有异步订阅者结束后才进入空闲，防止会话尚未保存就开始下一次运行。

### 独立宿主与编辑器

AutoDev 4 在没有 IDEA 的机器上也应完成同一任务。JVM 通过 ACP stdio 提供独立入口，协议类型只在 JVM 适配层出现。编辑器提供提示、展示结果、请求取消和回应单次授权。Host 固定磁盘工作区和执行策略，拒绝切换目录或转交 MCP 服务。IDEA MCP、PSI、Jewel 和 IntelliJ SDK 均不进入构建图。具体取舍见[编辑器解耦设计](IDE-INDEPENDENCE.md)。

### 运行中如何更换会话和插件

- [AgentSessionRuntime](coding-agent/src/commonMain/kotlin/cc/unitmesh/autodev/coding/AgentSessionRuntime.kt) 负责切换和销毁会话。旧会话先结束当前响应，候选会话创建成功后再释放旧实例、绑定新事件。这个顺序与 Pi 有意保留一点差异，候选工厂失败时可以回到原会话。旧引用不能操作新会话。
- [ExecutionHost](host/src/commonMain/kotlin/cc/unitmesh/autodev/host/ExecutionHost.kt) 将不可变执行绑定与每次尝试的 ID 分开。授权在前置钩子修改参数后进行。把模型、工具和文件系统分成三个边界，模型可以请求操作，宿主决定是否授权，平台端口执行文件访问和进程操作。
- [HostPlugin](host/src/commonMain/kotlin/cc/unitmesh/autodev/host/plugins/HostPlugin.kt) 通过服务依赖图和作用域组织受信插件。构建候选时拒绝未授权工具、重复名称、缺失服务和循环依赖。加载失败按逆序清理。活动请求在结束前保留原订阅和工具版本，下次请求才使用新版本。插件没有跨会话的全局注册表。

### 动态能力放在哪一层

所有宿主都能在运行中启停插件、替换工具、发布命令和订阅事件。`commonMain` 决定注册、授权和注销的顺序。平台端决定代码从哪里来。JVM 读取显式选择的 JAR，用独立类加载器和 Java SPI 激活。Node 动态导入 ESM，浏览器也可交给预先批准的模块表。Android、iOS 和 Wasm 从编译进应用的工厂表中按版本选择。实现和可运行示例见[插件指南](PLUGINS.md)。

宿主先检查声明、依赖和授权，再调用导入器。工具调用经过拦截器后再次校验参数，授权和回执使用最终参数。宿主拒绝的操作不能由结果钩子改写为成功。命令通过 `invokeCommand` 显式执行，模型给出的斜杠文本不会触发命令。插件运行在本机进程，类加载器和模块表不提供代码沙箱。

Pi 兼容的 JS SDK 允许应用传入 `resourceLoader` 和工厂，提供 `pi.registerTool`、`pi.on`、`pi.registerCommand` 等接口。此处保留 Pi 的会话命令分派与单个工厂出错后继续加载的行为。宿主需要逐项授权或整组回滚时使用 `ExecutionHost`。两条路径都不自动执行仓库中的脚本。

### 从 AiWorkforce Platform 吸收的约束

以下是 AutoDev 的设计选择。参照 2026-12-27 的 Platform 主线，在此只保留可复用原则。

- **交互意图**。Queue、Steering、Send now 各自有语义。插话在安全的回合边界消费，排队追问等自然停止，立即发送需要用户确认并等待旧运行停止。宿主用 attempt ID 防止旧界面的停止或撤回误伤新运行。
- **插件与宿主**。插件声明资源、工具和策略，业务提示跟随插件版本。宿主校验作用域并显式注册执行器。LLM provider 产生消息，外部 CLI 或 Worker 负责执行，两者生命周期不同。权限和目标不能由提示词决定。
- **执行位置**。允许使用的工作区集合与一次运行实际绑定的目录分别建模。启动后固定主体、会话、执行目标、工具版本。设备离线时显式报告，不能静默切换到另一台机器。
- **写入恢复**。操作 ID 与已授权的参数、主体和目标绑定。同键同参复用回执，异参冲突。网络中断或进程死亡留下未知结果时先 lookup，不能把“没收到回复”当作“没执行”。持久化只能保证有记录的边界，不能对任意 shell 承诺恰好一次。
- **分开验收**。模型停止、工具成功、进程退出、文件交付和用户验收分别记录。一轮模型回复完成不构成远端任务交付证明。

## Durable 演进

Phase 1 抽出 `DurableStore` / `SessionLease`，SQLite 把日志、分支选择和回执放进同一事务。Phase 2 增加稳定操作键、模型请求意图、`requestId` 幂等、Hook memo、文档和崩溃后续跑：历史尾部是带未完成工具调用的 assistant 时，恢复流程补上已存回执或中断结果，而不是停在 `Cannot continue from message role: assistant`。审批 hook 与边界 hook 的第一次决定写入 memo，恢复后复用。Phase 3 增加 Postgres 后端和 Ktor gateway：迟到客户端先拿 snapshot，再按 `afterSeq` 收 delta，submit / steer / followUp 复用 `requestId` 与 `Attempt`。ACP 仍走现有单连接 stdio；多端迟到加入和 steer 使用 gateway 的 SSE snapshot/delta，而不是把 ACP 会话状态搬到 WebSocket。ACP over WebSocket 只作为后续适配层评估，不改变 Durable 控制面。会话恢复只把当前分支工作集载入内存，完整日志留在 store。节点接管会重新获取租约并恢复未完成任务；若新节点已经注册 host，takeover 直接对该 host 调用 `resume()`，并返回这次恢复的 attempt。空闲 watch 只读取会话 revision，不反复加载完整 journal。`requestId` 在提交尚未写入 journal 时重试会重新提交原文，不会把未开始的请求标成完成。Phase 4 用 `ExecutionEnvFactory` 按 `ExecutionBinding.target` 选择本地 JVM 或 `:worker` 远端执行面；离线目标显式失败。后台压缩记为 background task，不阻塞当前 turn；下一次请求只有在上下文放不下时才等待摘要。父任务取消会向下传递且默认不影响 background task。截断的模型请求在恢复后续发，部分回答留在 transcript 中。

## 演进与验收

先以 [agent 测试目录](https://github.com/earendil-works/pi/tree/295ba95efc37a1096fe9aea1f6ee518447968008/packages/agent/test) 为可枚举的第一批。建立原版基线，再将同一组测试的被测入口改为 Kotlin/JS 导出，校验测试文件哈希并阻止回落到上游实现。类型检查单独报告。继续向模型消息、会话树、压缩和文件工具扩展。测试中模拟的 provider 与真实模型、进程或设备分别计数。

多端接入按同一条契约展开。先接 JVM 和 Node 的真实工作区，编辑器通过 ACP 使用磁盘上已保存的文件。Compose 可直接使用 KMP 宿主。Android/iOS 通过宿主授权的文件和进程能力，浏览器/Wasm 由工作区端口提供文件访问。宿主不支持命令执行时不注册 bash。旧版用户数据保持原样，导入与默认入口切换各自独立验收。
